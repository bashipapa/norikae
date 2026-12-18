package norikae.app

import android.content.Context
import norikae.core.AlarmKind
import norikae.core.AlarmPlanner
import norikae.core.AlarmSettings
import norikae.core.AutoStartRule
import norikae.core.Motion
import norikae.core.Origin
import norikae.core.Phase
import norikae.core.Route
import norikae.core.SanyoTrain
import norikae.core.ServiceTime
import norikae.core.StationId
import norikae.core.RoutePlanner
import norikae.core.Transition
import norikae.core.TripAction
import norikae.core.TripEngine
import norikae.core.TripEvent
import norikae.core.TripState
import norikae.core.toService
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * アプリの中心。イベントを TripEngine（core）に渡し、返ってきたアクションを Android の機能で実行する。
 */
object TripController {

    private val settings = AlarmSettings()

    fun planner(ctx: Context) = RoutePlanner(Store.timetable(ctx))

    private fun engine(ctx: Context) = TripEngine(planner(ctx), Store.stations(ctx), settings)

    fun now(): Pair<LocalDate, norikae.core.ServiceTime> = LocalDateTime.now().toService()

    fun isActive(ctx: Context): Boolean = Store.trip(ctx) != null

    /** 経路を選んで開始（画面から） */
    @Synchronized
    fun start(
        ctx: Context,
        route: Route,
        fromForeground: Boolean = true,
        how: String = "一覧から選択",
        planned: Boolean = false,
    ) {
        val (date, _) = now()
        if (Standby.isActive(ctx)) Standby.stop(ctx, "乗車を開始した")
        // どこからでもモードが動いていれば終わらせる（同時には動かさない）
        if (FreeController.isActive(ctx)) {
            TripLog.add(ctx, TripLog.Category.START, "どこからでもモードを終了してから開始")
            FreeController.end(ctx)
        }
        // 前の乗車が残っていれば片付ける
        if (isActive(ctx)) {
            TripLog.add(ctx, TripLog.Category.START, "前の乗車が残っていたので終了してから開始")
            end(ctx)
        }
        TripLog.add(ctx, TripLog.Category.START, "開始（$how）：${describe(route)}")
        val transition = engine(ctx).start(route, date.toString(), planned)
        apply(ctx, transition, before = null)
        // 予定（乗る前）のときは、位置の取得は出発15分前のお知らせから始める（電池のため）
        if (!planned) TripService.start(ctx, fromForeground)
        FitbitHelper.notify(ctx, route, planned)
    }

    private fun describe(route: Route): String = buildString {
        route.sanyo?.let { append("${route.origin.label} ${it.dep}発 ${it.type.label} ${it.dest}行き → ") }
        route.sanyo?.transferAt?.let { append("${it}で乗換 → ") }
        route.shinkaichiArr?.let { append("新開地 ${it}着${if (route.shinkaichiEstimated) "(推定)" else ""} → ") }
        append("神鉄 ${route.shintetsu.dep}発 ${route.shintetsu.dest}行き → ${route.alightStation} ${route.kitaArr}着")
        if (route.taxiFromSuzurandai) append("（タクシー）")
    }

    /** 「今乗った」：実際の乗車時刻から経路を決めて開始 */
    fun startFromBoardingNow(
        ctx: Context,
        origin: Origin = Origin.ARAI,
        filter: (SanyoTrain) -> Boolean = { true },
        fromForeground: Boolean = true,
        /** 乗った時刻を [origin] の駅の時刻に直したもの（伊保で乗ったら +1分）。無ければ今 */
        boardedAt: ServiceTime? = null,
        how: String? = null,
    ): Boolean {
        val (_, time) = now()
        val at = boardedAt ?: time
        val route = planner(ctx).routeFromBoarding(at, origin, filter)
        if (route == null) {
            TripLog.add(ctx, TripLog.Category.START, "${origin.label} ${at}乗車で経路を決められなかった（終電後など）")
            return false
        }
        start(ctx, route, fromForeground, how = how ?: if (fromForeground) "${origin.label}で今乗った" else "自動開始・${origin.label}")
        return true
    }

    @Synchronized
    fun handle(ctx: Context, event: TripEvent) {
        val state = Store.trip(ctx) ?: return
        logEvent(ctx, state, event)
        apply(ctx, engine(ctx).reduce(state, event), before = state)
    }

    private var lastLocationLogAt = 0L

    private fun logEvent(ctx: Context, state: TripState, event: TripEvent) {
        when (event) {
            is TripEvent.MotionChanged -> Unit // onMotion で記録済み
            is TripEvent.AlarmFired -> TripLog.add(ctx, TripLog.Category.ALARM, "${alarmLabel(event.kind)}の時刻（${event.at}）：${Notifier.phaseLabel(state)}")
            is TripEvent.UserFinished -> TripLog.add(ctx, TripLog.Category.USER, "「降りた／終了」を押した")
            is TripEvent.UserTransferring -> TripLog.add(ctx, TripLog.Category.USER, "「新開地で乗り換え中」を押した")
            is TripEvent.UserReturning -> TripLog.add(ctx, TripLog.Category.USER, "「乗り過ごした先で降りた（戻る）」を押した")
            is TripEvent.UserAwake -> Unit // 押した画面・通知の側で記録済み
            is TripEvent.UserChoseVia -> Unit
            is TripEvent.LocationChanged -> {
                // 位置は20秒ごとに届くので、2分に1回だけ記録する
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastLocationLogAt < 120_000) return
                lastLocationLogAt = nowMs
                val nearest = Store.stations(ctx).map.minByOrNull { it.value.distanceTo(event.location) }
                val where = nearest?.let { "${it.key.label}まで約${it.value.distanceTo(event.location).toInt()}m" } ?: ""
                TripLog.add(ctx, TripLog.Category.PLACE, "%.5f, %.5f（%s）".format(event.location.lat, event.location.lon, where))
            }
        }
    }

    private fun alarmLabel(kind: AlarmKind) = when (kind) {
        AlarmKind.DEPART_REMINDER -> "出発15分前のお知らせ"
        AlarmKind.WAKE_REPEAT_SHINKAICHI -> "新開地の起こし直し"
        AlarmKind.WAKE_REPEAT_KITA -> "北鈴蘭台の起こし直し"
        AlarmKind.FREE_TICK -> "どこからでもモードの見直し"
        AlarmKind.SHINKAICHI_FINAL -> "新開地の最終アラーム"
        AlarmKind.KITA_FINAL -> "北鈴蘭台の最終アラーム"
        AlarmKind.SHINKAICHI_PRE -> "新開地の予告"
        AlarmKind.SHINKAICHI_MAIN -> "新開地の本アラーム"
        AlarmKind.SHINKAICHI_CHECK -> "新開地で降りたかの確認"
        AlarmKind.KITA_PRE -> "北鈴蘭台の予告"
        AlarmKind.KITA_MAIN -> "北鈴蘭台の本アラーム"
        AlarmKind.KITA_CHECK -> "北鈴蘭台で降りたかの確認"
    }

    fun ringLabel(k: norikae.core.RingKind) = when (k) {
        norikae.core.RingKind.WAKE -> "起こす"
        norikae.core.RingKind.DEPART -> "帰る時間"
        norikae.core.RingKind.OVERSHOT_SHINKAICHI -> "新開地の乗り過ごし"
        norikae.core.RingKind.OVERSHOT_KITA -> "北鈴蘭台の乗り過ごし"
        norikae.core.RingKind.WRONG_LINE -> "電車違い"
        norikae.core.RingKind.OVERSHOT_TANIGAMI -> "谷上の降りそびれ"
        norikae.core.RingKind.OVERSHOT_SANNOMIYA -> "三宮の降りそびれ"
        norikae.core.RingKind.CHECK -> "降りたかの確認"
    }

    fun motionLabel(m: Motion) = when (m) {
        Motion.IN_VEHICLE -> "乗り物"
        Motion.WALKING -> "歩行"
        Motion.STILL -> "停止"
    }

    /** 乗り物/歩行の判定が届いた。乗車中なら判定へ、そうでなければ自動開始を検討 */
    fun onMotion(ctx: Context, motion: Motion) {
        val (date, time) = now()
        if (FreeController.isActive(ctx)) {
            FreeController.onMotion(ctx, motion)
            return
        }
        if (isActive(ctx)) {
            TripLog.add(ctx, TripLog.Category.MOTION, "${motionLabel(motion)}を検知（乗車中）")
            handle(ctx, TripEvent.MotionChanged(motion, time))
            return
        }
        // 乗車中でないときは、21時以降の「乗り物」だけ記録する（自動開始しなかった理由を残す）
        val test = Store.testIgnoreTime(ctx)
        // テスト中は時間帯の条件を外す（21時より前でも動く）
        val rule = if (test) AutoStartRule(drinking = norikae.core.DrinkingModeRule(startHour = 0)) else AutoStartRule()
        val log = motion == Motion.IN_VEHICLE && rule.drinking.isDrinkingTime(time)
        // 平日専用：土日と「今日は休み」の日は自動開始しない（テスト中は除く）
        if (!test && !Store.isServiceDay(ctx, date)) {
            if (log) TripLog.add(ctx, TripLog.Category.AUTO, "乗り物を検知。自動開始しない：土日または「今日は休み」")
            return
        }
        // 「やめる」「中止」を押した夜は自動開始しない
        if (Store.isAutoStartPaused(ctx, date)) {
            if (log) TripLog.add(ctx, TripLog.Category.AUTO, "乗り物を検知。自動開始しない：今夜はお休み（トップ画面の「再開」で戻せる）")
            return
        }
        // 受信時点では位置がないので、「乗る駅（荒井・伊保・山陽明石・三宮）の範囲を出た時刻」（GeofenceReceiver が保存）で判定する
        val left = Store.leftOrigin(ctx, date)
        if (left == null) {
            if (log) TripLog.add(ctx, TripLog.Category.AUTO, "乗り物を検知。自動開始しない：今日は荒井・伊保・山陽明石・三宮の範囲を出た記録がない（位置情報「常に許可」が必要）")
            return
        }
        val shouldStart = rule.shouldStart(time, motion, nearArai = null, leftAraiAt = left.second)
        if (!shouldStart) {
            if (log) TripLog.add(ctx, TripLog.Category.AUTO, "乗り物を検知。自動開始しない：${left.first.label}を出たのが ${left.second}（${rule.withinMinutesAfterLeavingArai}分以上前）")
            return
        }
        val place = left.first
        val origin = place.origin
        if (origin == null) {
            // 三宮：地下鉄（谷上）か阪神・阪急（新開地）か分からないので、どこからでもモード（位置と時刻で両方起こす）
            FreeController.start(
                ctx, via = null, how = "自動開始・三宮で乗車", fromForeground = false,
                onBoardAt = place.station, departedAt = left.second,
            )
            return
        }
        // 明石は特急・普通どちらに乗ったか分からないので、乗った時刻に一番近い列車にする。伊保は荒井の時刻表を1分ずらす
        if (!startFromBoardingNow(ctx, origin, fromForeground = false, boardedAt = time + place.minutesToOrigin, how = "自動開始・${place.label}で乗車")) {
            Notifier.info(ctx, "飲み会モード：乗車を検知しましたが、経路を決められません（終電後など）")
        }
    }

    /** 「中止」を押したときの振る舞い（区間ごとに違う）。画面の確認ダイアログの文言にも使う */
    enum class CancelKind(val title: String, val text: String, val button: String) {
        PLAN("予定を取り消しますか？", "出発前のお知らせと、新開地・北鈴蘭台のアラームが消えます", "取り消す"),
        SHINKAICHI_ONLY(
            "新開地のアラームを止めますか？",
            "新開地で降りたなら「新開地で降りた」。新開地の警報だけ止めて乗り換え中にします（北鈴蘭台のアラームは残ります）。" +
                "帰るのをやめるときは、乗り換え中の状態でもう一度「中止」を押してください",
            "新開地で降りた（乗り換え中にする）",
        ),
        FULL("乗車を中止しますか？", "北鈴蘭台のアラームも消え、以後は何も鳴りません（神戸電鉄に乗らないとき）", "全部止める"),
        WATCH(
            "北鈴蘭台のアラームを解除しますか？",
            "時刻のアラーム（予告・本アラーム・最終）を解除します。位置による乗り過ごしの見張りは残るので、北鈴蘭台を過ぎたら鳴ります",
            "解除する（見張りは残す）",
        ),
    }

    fun cancelKind(state: TripState): CancelKind = when (state.phase) {
        Phase.PLANNED -> CancelKind.PLAN
        Phase.RIDING_SANYO, Phase.OVERSHOT_SHINKAICHI -> CancelKind.SHINKAICHI_ONLY
        Phase.TRANSFERRING -> CancelKind.FULL
        Phase.RIDING_SHINTETSU, Phase.OVERSHOT_KITA, Phase.DONE -> CancelKind.WATCH
    }

    /**
     * 画面の「中止」。2026-12-09 に新開地で鳴っているのを止めようと「中止」を押し、北鈴蘭台のアラームまで消えて
     * 寝過ごした対策：山陽に乗車中なら新開地の分だけ止めて乗り換え中にする（北鈴蘭台は残す）。
     */
    @Synchronized
    fun cancelByUser(ctx: Context): CancelKind? {
        val state = Store.trip(ctx) ?: return null
        val kind = cancelKind(state)
        TripLog.add(ctx, TripLog.Category.USER, "「中止」を押した（${Notifier.phaseLabel(state)}）→ ${kind.button}")
        when (kind) {
            CancelKind.SHINKAICHI_ONLY -> {
                Ringer.stop(ctx)
                handle(ctx, TripEvent.UserAwake(now().second))
                handle(ctx, TripEvent.UserTransferring(now().second))
                Store.trip(ctx)?.let { Notifier.info(ctx, "新開地のアラームを止めました。北鈴蘭台のアラームは残っています（予告 ${ServiceTime(it.kitaArr - settings.kitaPreMinutes)}）") }
            }
            // 全部止めた夜は、自動開始もお休み（止めたのに勝手に始まるのを防ぐ）
            CancelKind.PLAN, CancelKind.FULL -> { end(ctx); Standby.pauseTonight(ctx, "乗車を中止した") }
            CancelKind.WATCH -> end(ctx, keepWatch = true)
        }
        return kind
    }

    /**
     * 乗車を終える。[keepWatch] が true（画面の「中止」）で乗車中なら、時刻のアラームだけ解除して
     * 乗り過ごしの見張り（どこからでもモード・位置で判定）は残す。2026-12-09 に新開地到着時に寝ぼけて「中止」を押し、
     * そのあと1時間以上乗り続けても何も鳴らなかった対策
     */
    fun end(ctx: Context, keepWatch: Boolean = false) {
        val state = Store.trip(ctx) ?: return
        TripLog.add(ctx, TripLog.Category.USER, "乗車を終了（中止）：${Notifier.phaseLabel(state)}")
        apply(ctx, Transition(state, listOf(TripAction.StopRinging, TripAction.End)), before = state)
        if (!keepWatch || state.phase == Phase.PLANNED || state.phase == Phase.DONE) return
        val onShintetsu = state.phase == Phase.RIDING_SHINTETSU || state.phase == Phase.OVERSHOT_KITA
        FreeController.start(
            ctx,
            via = StationId.SHINKAICHI,
            how = "中止後の見張り",
            onBoardAt = if (onShintetsu) StationId.SHINKAICHI else null,
            intro = "時刻のアラームを解除しました。乗り過ごしの見張り（位置）は続けます：" +
                (if (onShintetsu) "北鈴蘭台を過ぎたら鳴ります" else "新開地を過ぎたら鳴ります") +
                "。完全に止めるには、画面の「どこからでもモード」の中止を押してください",
        )
    }

    private fun apply(ctx: Context, transition: Transition, before: TripState?) {
        val state: TripState = transition.state
        val ended = transition.actions.any { it is TripAction.End }
        val handover = transition.actions.filterIsInstance<TripAction.HandoverToFree>().firstOrNull()
        if (before != null && before.phase != state.phase) {
            TripLog.add(ctx, TripLog.Category.STATE, "${Notifier.phaseLabel(before)} → ${Notifier.phaseLabel(state)}")
        }
        if (before != null && before.shintetsuDep != state.shintetsuDep) {
            TripLog.add(ctx, TripLog.Category.STATE, "神鉄を ${ServiceTime(state.shintetsuDep)}発 ${state.shintetsuDest}行きに変更（${if (state.taxi) "鈴蘭台" else "北鈴蘭台"} ${ServiceTime(state.kitaArr)}着）")
        }
        for (action in transition.actions) {
            when (action) {
                is TripAction.Schedule -> TripLog.add(ctx, TripLog.Category.ALARM, "予約：" + action.alarms.joinToString("、") { "${alarmLabel(it.kind)} ${it.at}" })
                is TripAction.Ring -> TripLog.add(
                    ctx, TripLog.Category.RING,
                    "${ringLabel(action.kind)}（${when { action.level >= 2 -> "サイレン・音量最大"; action.level >= 1 -> "アラーム音・音量最大"; else -> "振動だけ" }}）：${action.message}",
                )
                is TripAction.Notify -> TripLog.add(ctx, TripLog.Category.NOTICE, action.message)
                is TripAction.HandoverToFree -> TripLog.add(ctx, TripLog.Category.STATE, "乗り過ごした先で降りたので、戻りは「どこからでもモード」（位置）で起こす")
                TripAction.End -> TripLog.add(ctx, TripLog.Category.STATE, "乗車終了")
                else -> Unit
            }
        }
        Store.saveTrip(ctx, if (ended) null else state)
        val serviceDate = LocalDate.parse(state.serviceDate)
        for (action in transition.actions) {
            when (action) {
                is TripAction.Schedule -> action.alarms.forEach { AlarmScheduler.schedule(ctx, it, serviceDate) }
                is TripAction.Cancel -> action.kinds.forEach { AlarmScheduler.cancel(ctx, it) }
                is TripAction.Ring -> Ringer.ring(ctx, action.kind, action.message, action.level)
                TripAction.StopRinging -> Ringer.stop(ctx)
                is TripAction.Notify -> Notifier.info(ctx, action.message)
                TripAction.End -> {
                    AlarmKind.entries.forEach { AlarmScheduler.cancel(ctx, it) }
                    // 引き継ぐときは位置の取得を止めない（どこからでもモードがそのまま使う）
                    if (handover == null) TripService.stop(ctx)
                }
                is TripAction.HandoverToFree -> Unit // 下で開始する（End の後）
            }
        }
        if (handover != null) {
            FreeController.start(ctx, handover.via, how = "乗り過ごしからの戻り", startService = false, intro = handover.message)
            return
        }
        Notifier.updateOngoing(ctx, if (ended) null else state)
    }

    /** 再起動後にアラームを入れ直す */
    fun restore(ctx: Context) {
        val state = Store.trip(ctx) ?: return
        TripLog.add(ctx, TripLog.Category.SYSTEM, "再起動・更新のあと、乗車中の状態を復元（${Notifier.phaseLabel(state)}）")
        val serviceDate = LocalDate.parse(state.serviceDate)
        val (today, time) = now()
        // 営業日が変わっていたら古い乗車は捨てる
        if (today != serviceDate || time.minutes > state.kitaArr + 60) {
            Store.saveTrip(ctx, null)
            return
        }
        val p = planner(ctx)
        val train = p.shintetsuFromBoarding(ServiceTime(state.shintetsuDep))
        if (train != null) {
            val shinkaichiArr = state.shinkaichiArr
            val alarms = if ((state.phase == Phase.RIDING_SANYO || state.phase == Phase.PLANNED) && shinkaichiArr != null) {
                val route = Route(null, ServiceTime(shinkaichiArr), true, train, train.kitaSuzurandaiArr ?: ServiceTime(state.kitaArr))
                val reminder = state.sanyoDep?.takeIf { state.phase == Phase.PLANNED }?.let {
                    norikae.core.PlannedAlarm(AlarmKind.DEPART_REMINDER, ServiceTime(it - settings.departReminderMinutes), "")
                }
                AlarmPlanner.plan(route, settings) + listOfNotNull(reminder)
            } else {
                AlarmPlanner.kitaAlarms(train, settings)
            }
            // AlarmScheduler は過ぎた時刻を予約しない
            alarms.forEach { AlarmScheduler.schedule(ctx, it, serviceDate) }
        }
        if (state.phase != Phase.PLANNED) TripService.start(ctx, fromForeground = false)
    }
}
