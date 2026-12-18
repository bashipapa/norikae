package norikae.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.delay
import norikae.core.DrinkingModeRule
import norikae.core.FreePhase
import norikae.core.LatLon
import norikae.core.RingKind
import norikae.core.Origin
import norikae.core.Phase
import norikae.core.Route
import norikae.core.SanyoTrain
import norikae.core.ServiceTime
import norikae.core.StationId
import norikae.core.TrainType
import norikae.core.TripEvent
import norikae.core.formatMinutes
import norikae.core.isWeekday

class MainActivity : ComponentActivity() {

    /** 設定画面から戻ったときに権限の表示を更新するため */
    private var resumeTick by mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        resumeTick++
        // 21時以降に開いたら、駅の近くなら待機を始める（乗ったら自動でアラーム）
        Standby.checkAndStart(this, "アプリを開いた")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ringer.ensureChannel(this)
        Notifier.ensureChannel(this)
        Sensing.registerAll(this)
        Standby.scheduleDaily(this)
        TimetableUpdater.schedule(this)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    var screen by rememberSaveable { mutableStateOf("main") }
                    when (screen) {
                        "settings" -> SettingsScreen(onBack = { screen = "main" }, onOpenLog = { screen = "log" })
                        "log" -> LogScreen(onBack = { screen = "settings" })
                        else -> MainScreen(onOpenSettings = { screen = "settings" })
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun MainScreen(onOpenSettings: () -> Unit) {
        // 30秒ごと、または操作のたびに作り直す
        var tick by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { while (true) { delay(30_000); tick++ } }
        val refresh: () -> Unit = { tick++ }

        val ctx = this
        val (date, now) = remember(tick) { TripController.now() }
        val serviceDay = Store.isServiceDay(ctx, date)
        val weekday = isWeekday(date)
        val timetable = Store.timetable(ctx)
        val planner = TripController.planner(ctx)
        var tabIndex by remember { mutableIntStateOf(Store.lastTab(ctx).coerceIn(0, StartTab.entries.size - 1)) }
        val tab = StartTab.entries[tabIndex]
        val routes = planner.plan(now, tab.origin, tab.filter)
        val recommended = planner.recommend(routes, Store.localTolerance(ctx))
        val shortestRoute = planner.shortest(routes)
        val trip = Store.trip(ctx)
        val sanyoMissing = timetable.sanyoFrom(tab.origin).isEmpty()
        var confirmRoute by remember { mutableStateOf<Route?>(null) }
        var confirmEnd by remember { mutableStateOf(false) }

        // 「中止」はアラームをすべて消すので確認する（鳴っているのを止めるだけなら「起きた」）
        if (confirmEnd && trip != null) {
            // 「中止」の意味は区間ごとに違う（山陽に乗車中なら新開地の分だけ止めて、北鈴蘭台は残す）。
            // 酔っていても間違えないよう、大きい縦並びのボタンにする：上＝音を止める（安全）、真ん中＝区間の操作、下＝やめる
            val kind = TripController.cancelKind(trip)
            val action = when (kind) {
                TripController.CancelKind.PLAN -> BigChoice("予定を取り消す", "出発前のお知らせと全部のアラームが消える", ChoiceKind.DANGER)
                // 乗車中の欄の「新開地で乗り換え中」と同じ動き。同じ名前にして迷わないようにする
                TripController.CancelKind.SHINKAICHI_ONLY -> BigChoice("新開地で降りた（乗り換え中にする）", "新開地の警報だけ止める。北鈴蘭台のアラームは残る", ChoiceKind.WARN)
                TripController.CancelKind.FULL -> BigChoice("全部止める", "北鈴蘭台のアラームも消える。もう鳴らない", ChoiceKind.DANGER)
                TripController.CancelKind.WATCH -> BigChoice("北鈴蘭台の時刻アラームを解除", "位置の見張りは残る。過ぎたら鳴る", ChoiceKind.WARN)
            }
            BigChoiceDialog(
                title = kind.title,
                onDismiss = { confirmEnd = false },
                stopRinging = {
                    TripLog.add(ctx, TripLog.Category.USER, "中止の確認で「音を止める（起きた）」を押した")
                    TripController.handle(ctx, TripEvent.UserAwake(TripController.now().second)); Ringer.stop(ctx); confirmEnd = false; refresh()
                },
                action = action,
                onAction = { TripController.cancelByUser(ctx); confirmEnd = false; refresh() },
            )
        }

        confirmRoute?.let { r ->
            // 出発まで15分以上あれば「予定」として入れ、15分前に知らせる
            val reminderAt = r.sanyo?.dep?.let { it - 15 }
            val planned = reminderAt != null && now < reminderAt
            AlertDialog(
                onDismissRequest = { confirmRoute = null },
                title = { Text(if (planned) "この電車で帰る予定を入れますか？" else "この電車でアラームを設定しますか？") },
                text = {
                    Text(
                        (r.sanyo?.let { "${r.origin.label} ${it.dep}発 ${it.type.label} → " } ?: "") +
                            (r.sanyo?.transferAt?.let { "${shortName(it)}で乗換 → " } ?: "") +
                            (r.shinkaichiArr?.let { "新開地 ${it}着 → " } ?: "") +
                            "神鉄 ${r.shintetsu.dep}発 → ${r.alightStation} ${r.kitaArr}着" +
                            (r.totalMinutes?.let { "\n\n所要 ${formatMinutes(it)}" } ?: "") +
                            (r.waitAtShinkaichi?.let { "（新開地の乗り換え ${it}分${if (r.tightTransfer) "・走ってください" else ""}）" } ?: "") +
                            (if (r.taxiFromSuzurandai) "\n\n終電後のため鈴蘭台止まりです。鈴蘭台からタクシーで帰ります" else "") +
                            if (planned) "\n\n出発の15分前（$reminderAt）に「帰る時間です」とアラームでお知らせします。新開地・北鈴蘭台のアラームも入ります" else "",
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        TripController.start(ctx, r, how = if (planned) "予定" else "一覧から選択", planned = planned)
                        toast(if (planned) "予定を入れました（$reminderAt にお知らせ）" else "アラームを設定しました")
                        confirmRoute = null
                        refresh()
                    }) { Text(if (planned) "予定に入れる" else "設定する") }
                },
                dismissButton = { TextButton(onClick = { confirmRoute = null }) { Text("やめる") } },
            )
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("おりるよ", fontWeight = FontWeight.Bold) },
                    actions = {
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Filled.Settings, contentDescription = "設定")
                        }
                    },
                )
            },
        ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column {
                    val drinking = DrinkingModeRule().isDrinkingTime(now)
                    Text(
                        "現在 $now｜" + if (drinking) "飲み会モードの時間帯（21時以降）" else "飲み会モードは21時から",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                    )
                    if (!serviceDay) {
                        Text(
                            if (!weekday) "今日は土日なので自動開始しません" else "「今日は休み」なので自動開始しません（右上の設定で変更）",
                            color = RED,
                            fontSize = 13.sp,
                        )
                    }
                    if (Store.testIgnoreTime(ctx)) {
                        Text("テスト中：時間帯・曜日の条件を無視しています（設定で戻せます）", color = AMBER, fontSize = 13.sp)
                    }
                    if (Store.isAutoStartPaused(ctx, date)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("今夜の自動開始はお休み中（「やめる」「中止」を押したため）。電車に乗るときは一覧から選ぶか「今乗った」を押してください", color = AMBER, fontSize = 13.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = { Standby.resumeTonight(ctx); refresh() }) { Text("再開", fontSize = 12.sp) }
                        }
                    }
                    Store.standbyPlace(ctx)?.let { place ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("待機中：${place.label}駅の近く。電車に乗ったら自動でアラームを入れます", color = GREEN, fontSize = 13.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = { Standby.pauseTonight(ctx, "画面の「やめる」"); refresh() }) { Text("今夜はやめる", fontSize = 12.sp) }
                        }
                    }
                }
            }

            // 鳴っている間は一番上に赤い帯：押すと鳴動画面（大きい「起きた（止める）」）が開く。帯の中の「止める」でも止まる
            if (Ringer.ringing) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = RED),
                        modifier = Modifier.fillMaxWidth().clickable {
                            startActivity(
                                Intent(ctx, RingingActivity::class.java)
                                    .putExtra(RingingActivity.EXTRA_TITLE, "起きて！")
                                    .putExtra(RingingActivity.EXTRA_MESSAGE, "アラームが鳴っています")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                            )
                        },
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("アラームが鳴っています", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                Text("タップで鳴動画面を開く", color = Color.White, fontSize = 12.sp)
                            }
                            Button(
                                onClick = {
                                    TripLog.add(ctx, TripLog.Category.USER, "トップ画面の帯の「止める」を押した")
                                    TripController.handle(ctx, TripEvent.UserAwake(TripController.now().second))
                                    FreeController.handle(ctx, TripEvent.UserAwake(TripController.now().second))
                                    Ringer.stop(ctx)
                                    refresh()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = RED),
                            ) { Text("止める", fontWeight = FontWeight.Bold) }
                        }
                    }
                }
            }
            item { PermissionCard(showOptional = false) }

            if (trip != null) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                (if (trip.phase == Phase.PLANNED) "" else "乗車中：") + Notifier.phaseLabel(trip),
                                fontWeight = FontWeight.Bold,
                                fontSize = 18.sp,
                            )
                            // 鳴っている間は、止めるボタンを一番上に大きく出す（「中止」を押さなくて済むように）
                            if (Ringer.ringing) {
                                Button(
                                    onClick = {
                                        TripLog.add(ctx, TripLog.Category.USER, "トップ画面の「止める（起きた）」を押した")
                                        TripController.handle(ctx, TripEvent.UserAwake(TripController.now().second))
                                        Ringer.stop(ctx)
                                        refresh()
                                    },
                                    modifier = Modifier.fillMaxWidth().height(64.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = RED),
                                ) { Text("鳴っているアラームを止める（起きた）", fontSize = 18.sp) }
                            }
                            if (trip.phase == Phase.PLANNED) {
                                trip.sanyoDep?.let { dep ->
                                    Text("出発の15分前（${ServiceTime(dep - 15)}）に「帰る時間です」とお知らせします", fontSize = 13.sp)
                                }
                                trip.plan?.let { Text(it, fontSize = 13.sp) }
                            }
                            trip.shinkaichiArr?.let { Text("新開地 ${ServiceTime(it)}着") }
                            Text(
                                "神戸電鉄 ${ServiceTime(trip.shintetsuDep)} ${trip.shintetsuDest}行き → " +
                                    (if (trip.taxi) "鈴蘭台" else "北鈴蘭台") + " ${ServiceTime(trip.kitaArr)}着" +
                                    if (trip.taxi) "（鈴蘭台からタクシー）" else "",
                            )
                            if (Store.fitbitHelperEnabled(ctx)) {
                                Text(
                                    "Fitbit Air：${FitbitHelper.describe(FitbitHelper.times(trip))}",
                                    fontSize = 13.sp,
                                )
                                TextButton(onClick = { startActivity(FitbitHelper.openGoogleHealth(ctx)) }) {
                                    Text("Google Health を開いて Fitbit Air にアラームを入れる")
                                }
                            }
                            if (trip.phase == Phase.RIDING_SANYO || trip.phase == Phase.OVERSHOT_SHINKAICHI) {
                                OutlinedButton(onClick = {
                                    TripController.handle(ctx, TripEvent.UserTransferring(TripController.now().second)); refresh()
                                }) { Text("新開地で乗り換え中") }
                            }
                            if (trip.phase == Phase.OVERSHOT_SHINKAICHI) {
                                OutlinedButton(onClick = {
                                    TripController.handle(ctx, TripEvent.UserReturning(TripController.now().second)); refresh()
                                }) { Text("乗り過ごした先で降りた（戻りは位置で起こす）") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (trip.phase != Phase.PLANNED) {
                                    Button(onClick = {
                                        TripController.handle(ctx, TripEvent.UserFinished(TripController.now().second)); refresh()
                                    }) { Text(if (trip.taxi) "鈴蘭台で降りた" else "北鈴蘭台で降りた") }
                                }
                                OutlinedButton(onClick = { confirmEnd = true }) { Text("中止") }
                            }
                        }
                    }
                }
            }

            // どこからでもモード（大阪などから。三宮・新開地で乗り換え）
            if (trip == null) item { FreeModeCard(refresh) }

            // 乗る駅のタブ：荒井（普通）/ 荒井（特急）/ 明石（普通）/ 明石（特急）
            item {
                ScrollableTabRow(selectedTabIndex = tabIndex, edgePadding = 0.dp) {
                    StartTab.entries.forEachIndexed { i, t ->
                        Tab(
                            selected = i == tabIndex,
                            onClick = { tabIndex = i; Store.saveLastTab(ctx, i) },
                            text = { Text(t.label, fontSize = 12.sp, maxLines = 1, color = if (t.redLabel) RED else Color.Unspecified) },
                        )
                    }
                }
            }

            item {
                Button(
                    onClick = {
                        val kind = tab.kind
                        if (TripController.startFromBoardingNow(ctx, tab.origin, tab.boardingFilter)) {
                            toast("乗車時刻からアラームを設定しました")
                        } else if (!sanyoMissing && TripController.startFromBoardingNow(ctx, tab.origin)) {
                            // このタブの種別がもう無い（荒井の特急は 20:24 が最終）→ 種別を問わず乗車時刻に合わせる
                            toast("${tab.origin.label}発の${kind}はもうないので、乗車時刻に一番近い電車で設定しました")
                        } else if (sanyoMissing) {
                            toast("経路を決められません。右上の設定で「荒井→新開地の所要分」を設定してください")
                        } else {
                            toast("この時刻の電車では帰れません（終電後）")
                        }
                        refresh()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("今、${tab.label}で乗った（この時刻でアラーム設定）") }
            }

            item {
                Column {
                    Text(
                        if (sanyoMissing) "新開地発 北鈴蘭台行きの候補（山陽の時刻表は未入力）" else "帰り道の候補（タップでアラーム設定）",
                        fontWeight = FontWeight.Bold,
                    )
                    planner.lastDepartureRoute(tab.origin, tab.filter)?.let {
                        Text("北鈴蘭台まで電車で帰れる最終：${tab.origin.label} ${it.sanyo!!.dep}発（北鈴蘭台 ${it.kitaArr}着）", fontSize = 13.sp)
                    }
                    planner.lastTaxiRoute(tab.origin, tab.filter)?.let {
                        Text(
                            "鈴蘭台止まり（タクシー）に間に合う最終：${tab.origin.label} ${it.sanyo!!.dep}発（鈴蘭台 ${it.kitaArr}着）",
                            fontSize = 13.sp,
                            color = AMBER,
                        )
                    }
                }
            }

            // このタブの種別（特急／普通）がもう無いときは、同じ駅のほかの電車を出す（特急の最終 20:24 のあとに何も出なくなるのを防ぐ）
            val fallback = if (routes.isEmpty() && !sanyoMissing) planner.plan(now, tab.origin) else emptyList()
            if (routes.isEmpty()) {
                val kind = tab.kind
                val lastOfKind = timetable.sanyoFrom(tab.origin).filter(tab.filter).maxByOrNull { it.dep }?.dep
                item {
                    Text(
                        if (fallback.isEmpty()) "この時刻以降に帰れる電車はありません"
                        else "この時刻以降、${tab.origin.label}発の${kind}はありません" +
                            (lastOfKind?.let { "（${kind}の最終 ${it}発）" } ?: "") + "。ほかの電車：",
                        color = if (fallback.isEmpty()) Color.Unspecified else AMBER,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            val shown = if (routes.isEmpty()) fallback else routes
            val shownRecommended = if (routes.isEmpty()) planner.recommend(fallback, Store.localTolerance(ctx)) else recommended
            val shownShortest = if (routes.isEmpty()) planner.shortest(fallback) else shortestRoute
            if (shown.isNotEmpty()) item { RouteHeader(tab.origin) }
            items(shown) { route ->
                RouteCard(route, recommended = route == shownRecommended, shortest = route == shownShortest) { confirmRoute = route }
            }

            item { Spacer(Modifier.padding(bottom = 24.dp)) }
        }
        }
    }

    /**
     * どこからでもモード：時刻表を使わず、位置で 三宮/新開地 → 谷上 → 北鈴蘭台 を起こす。
     * 動いていないときは開始ボタン、動いているときは今の状態と操作を出す。
     */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun FreeModeCard(refresh: () -> Unit) {
        val ctx = this
        val free = Store.freeTrip(ctx)
        var confirmEndFree by remember { mutableStateOf(false) }
        if (confirmEndFree) {
            BigChoiceDialog(
                title = "どこからでもモードを止めますか？",
                onDismiss = { confirmEndFree = false },
                stopRinging = {
                    TripLog.add(ctx, TripLog.Category.USER, "中止の確認で「音を止める（起きた）」を押した")
                    FreeController.handle(ctx, TripEvent.UserAwake(TripController.now().second)); Ringer.stop(ctx); confirmEndFree = false; refresh()
                },
                action = BigChoice("見張りも止める", "以後は何も鳴らない。電車を降りてから", ChoiceKind.DANGER),
                onAction = { FreeController.end(ctx); confirmEndFree = false; refresh() },
            )
        }
        Card(
            colors = if (free != null) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            else CardDefaults.cardColors(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (free == null) {
                    Text("どこからでもモード（大阪などから）", fontWeight = FontWeight.Bold)
                    Text(
                        "時刻表を使わず、位置で起こします。三宮・新開地に近づいたら起こし、" +
                            "その先は 三宮→谷上→北鈴蘭台 / 新開地→北鈴蘭台 で起こします。電車に乗ったら押してください",
                        fontSize = 13.sp,
                    )
                    Text(
                        "地下やトンネルで位置が取れない間は、最後の位置からの到着見込みの時刻で起こします。着いたはずなのに降りた動きが無ければ、降りたと確認できるまで毎分鳴らします（「○○で降りた」を押すと止まります）",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { FreeController.start(ctx, StationId.TANIGAMI); toast("三宮経由で開始しました"); refresh() }) {
                            Text("三宮→谷上 経由")
                        }
                        Button(onClick = { FreeController.start(ctx, StationId.SHINKAICHI); toast("新開地経由で開始しました"); refresh() }) {
                            Text("新開地 経由")
                        }
                        OutlinedButton(onClick = { FreeController.start(ctx, null); toast("近づいた方で起こします"); refresh() }) {
                            Text("おまかせ（近づいた方）")
                        }
                    }
                } else {
                    Text("どこからでもモード：${FreeController.describe(ctx, free)}", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text(
                        when (free.via) {
                            StationId.TANIGAMI -> "三宮で地下鉄に乗り換え → 谷上 → 北鈴蘭台"
                            StationId.SHINKAICHI -> "新開地で神戸電鉄に乗り換え → 北鈴蘭台"
                            else -> "三宮か新開地（近づいた方）→ 北鈴蘭台"
                        },
                        fontSize = 13.sp,
                    )
                    if (FreeController.canChooseVia(free)) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FreeController.viaButtonLabels(free).forEach { (via, label) ->
                                if (free.via != via) OutlinedButton(onClick = {
                                    FreeController.handle(ctx, TripEvent.UserChoseVia(via, TripController.now().second)); refresh()
                                }) { Text(if (free.phase == FreePhase.FROM_SANNOMIYA_UNKNOWN) label else "$label に変更") }
                            }
                        }
                    }
                    FreeController.offButtonLabel(ctx, free)?.let { label ->
                        Button(onClick = {
                            FreeController.handle(ctx, TripEvent.UserTransferring(TripController.now().second)); refresh()
                        }) { Text(label) }
                    }
                    OutlinedButton(onClick = { confirmEndFree = true }) { Text("中止") }
                }
            }
        }
    }

    private enum class ChoiceKind { WARN, DANGER }
    private data class BigChoice(val label: String, val sub: String, val kind: ChoiceKind)

    /**
     * 「中止」の確認。酔っていても間違えないよう、ボタンは大きく縦に3つ：
     *  1. 音を止める（起きた）：鳴っているときだけ。緑。アラームの予定はそのまま
     *  2. 区間の操作：橙（一部を止める）か赤（全部止める）
     *  3. やめる（何もしない）：枠だけ
     */
    @Composable
    private fun BigChoiceDialog(title: String, onDismiss: () -> Unit, stopRinging: () -> Unit, action: BigChoice, onAction: () -> Unit) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (Ringer.ringing) {
                        BigButton("音を止める（起きた）", "アラームの予定はそのまま", GREEN, Color.White, onClick = stopRinging)
                    }
                    BigButton(
                        action.label, action.sub,
                        if (action.kind == ChoiceKind.DANGER) RED else AMBER, Color.White, onClick = onAction,
                    )
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(60.dp)) {
                        Text("やめる（何もしない）", fontSize = 18.sp)
                    }
                }
            },
            confirmButton = {},
        )
    }

    @Composable
    private fun BigButton(label: String, sub: String, color: Color, onColor: Color, onClick: () -> Unit) {
        Button(
            onClick = onClick,
            modifier = Modifier.fillMaxWidth().height(76.dp),
            colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = onColor),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(label, fontSize = 19.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Text(sub, fontSize = 12.sp, textAlign = TextAlign.Center)
            }
        }
    }

    /** 設定画面（右上の歯車から開く） */
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun SettingsScreen(onBack: () -> Unit, onOpenLog: () -> Unit) {
        BackHandler(onBack = onBack)
        var tick by remember { mutableIntStateOf(0) }
        val refresh: () -> Unit = { tick++ }
        val ctx = this
        val (date, _) = remember(tick) { TripController.now() }
        val serviceDay = Store.isServiceDay(ctx, date)
        val weekday = isWeekday(date)
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("設定", fontWeight = FontWeight.Bold) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "戻る")
                        }
                    },
                )
            },
        ) { padding ->
            LazyColumn(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 平日・休みの設定
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("平日・休みの設定", fontWeight = FontWeight.Bold)
                            Text(
                                when {
                                    !weekday -> "今日は土日なので自動開始しません（平日専用。時刻表も平日ダイヤです）"
                                    !serviceDay -> "「今日は休み」にしているので自動開始しません"
                                    else -> "平日：21時以降に荒井・山陽明石から乗ると自動でアラームを設定します"
                                },
                                fontSize = 13.sp,
                            )
                            if (weekday) {
                                FilterChip(
                                    selected = !serviceDay,
                                    onClick = { Store.setDayOff(ctx, date, serviceDay); refresh() },
                                    label = { Text("今日は休み（祝日など）") },
                                )
                                Text("祝日は自動で判定しないので、休みの日はここで止めてください（その日だけ有効）", fontSize = 12.sp)
                            }
                        }
                    }
                }
                // 乗車ログ
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("乗車ログ", fontWeight = FontWeight.Bold)
                            val latest = remember(tick) { TripLog.read(ctx).firstOrNull() }
                            Text(
                                "いつ開始し、何時に何が鳴り、乗り物/歩行をいつ検知したかの記録です" +
                                    (latest?.let { "（最新：${it.time}）" } ?: "（まだ記録はありません）"),
                                fontSize = 12.sp,
                            )
                            Button(onClick = onOpenLog) { Text("乗車ログを見る") }
                        }
                    }
                }
                item { PermissionCard(showOptional = true) }
                // 時刻表の自動更新
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("時刻表", fontWeight = FontWeight.Bold)
                            Text(
                                "取得日：${Store.timetable(ctx).retrievedAt ?: "不明"}" +
                                    "｜最後に確認：${Store.checkedAt(ctx) ?: "まだ"}",
                                fontSize = 13.sp,
                            )
                            Text("週1回、自動で最新の時刻表（GitHub で毎週 Yahoo!路線情報から更新）をダウンロードします", fontSize = 12.sp)
                            TextButton(onClick = {
                                TimetableUpdater.updateNow(ctx)
                                toast("時刻表を確認しています。変わっていれば通知でお知らせします")
                            }) { Text("今すぐ確認する") }
                        }
                    }
                }
                // Fitbit Air の補助
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Fitbit Air", fontWeight = FontWeight.Bold)
                            Text(
                                "Fitbit Air はスマホの通知を受け取れないため、アラームを設定したときに" +
                                    "「Google Health で入れる時刻」を通知でお知らせします（入れるのは手動）",
                                fontSize = 12.sp,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                FilterChip(
                                    selected = Store.fitbitHelperEnabled(ctx),
                                    onClick = { Store.setFitbitHelperEnabled(ctx, !Store.fitbitHelperEnabled(ctx)); refresh() },
                                    label = { Text(if (Store.fitbitHelperEnabled(ctx)) "お知らせする" else "お知らせしない") },
                                )
                                TextButton(onClick = { startActivity(FitbitHelper.openGoogleHealth(ctx)) }) { Text("Google Health を開く") }
                            }
                        }
                    }
                }
                item { AlarmTestCard() }
                item { TestModeCard(onChanged = refresh) }
                item { SettingsCard(onChanged = refresh) }
                item { Spacer(Modifier.padding(bottom = 24.dp)) }
            }
        }
    }

    /** 乗車ログ画面（設定 → 乗車ログを見る） */
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun LogScreen(onBack: () -> Unit) {
        BackHandler(onBack = onBack)
        val ctx = this
        var tick by remember { mutableIntStateOf(0) }
        val entries = remember(tick) { TripLog.read(ctx) }
        var confirmClear by remember { mutableStateOf(false) }
        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("乗車ログを消しますか？") },
                text = { Text("すべての記録を消します。元に戻せません") },
                confirmButton = {
                    TextButton(onClick = { TripLog.clear(ctx); confirmClear = false; tick++ }) { Text("消す") }
                },
                dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("やめる") } },
            )
        }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("乗車ログ", fontWeight = FontWeight.Bold) },
                    navigationIcon = {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "戻る") }
                    },
                    actions = {
                        IconButton(onClick = {
                            // 本文は新しい方から約300行（送り先で末尾が切れても最新が残る）。全文はファイルで添付
                            val file = TripLog.shareFile(ctx, days = 7)
                            val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
                            val send = Intent(Intent.ACTION_SEND)
                                .setType("text/plain")
                                .putExtra(Intent.EXTRA_SUBJECT, "おりるよ 乗車ログ")
                                .putExtra(Intent.EXTRA_TEXT, TripLog.shareText(ctx, days = 7, maxLines = 300))
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            startActivity(Intent.createChooser(send, "乗車ログを送る（直近7日）"))
                        }) { Icon(Icons.Filled.Share, contentDescription = "共有") }
                        IconButton(onClick = { confirmClear = true }) { Icon(Icons.Filled.Delete, contentDescription = "消す") }
                    },
                )
            },
        ) { padding ->
            LazyColumn(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (entries.isEmpty()) {
                    item { Text("まだ記録はありません。次に乗ったときから記録されます", modifier = Modifier.padding(top = 16.dp)) }
                }
                item {
                    Text(
                        "新しい順。右上の共有ボタンで直近7日分を送れます（本文は新しい方から約300行、全文はファイルで添付）",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                entries.forEachIndexed { i, e ->
                    if (i == 0 || entries[i - 1].date != e.date) {
                        item(key = "h$i") {
                            Text(e.date, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp, bottom = 2.dp))
                        }
                    }
                    item(key = "e$i") {
                        Row(Modifier.fillMaxWidth()) {
                            Text(e.clock, fontSize = 12.sp, modifier = Modifier.width(62.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                e.category,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.width(64.dp),
                                color = when (e.category) {
                                    TripLog.Category.RING.label -> RED
                                    TripLog.Category.AUTO.label -> AMBER
                                    TripLog.Category.START.label, TripLog.Category.STATE.label -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            Text(e.message, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        }
                    }
                }
                item { Spacer(Modifier.padding(bottom = 24.dp)) }
            }
        }
    }

    /** 一覧の列見出し（荒井発／明石発 → 乗り換え → 新開地着 → 北鈴蘭台着） */
    @Composable
    private fun RouteHeader(origin: Origin) {
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        val from = if (origin == Origin.AKASHI) "明石発" else "荒井発"
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            listOf(from, "乗り換え", "新開地着", "北鈴蘭台着").forEachIndexed { i, label ->
                if (i > 0) Spacer(Modifier.width(ARROW_W))
                Text(label, modifier = Modifier.weight(1f), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = muted)
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun RouteCard(route: Route, recommended: Boolean, shortest: Boolean, onClick: () -> Unit) {
        val s = route.sanyo
        val wait = route.waitAtShinkaichi
        val total = route.totalMinutes
        Card(
            colors = if (recommended) {
                CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
            } else {
                CardDefaults.cardColors()
            },
        ) {
            Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(12.dp)) {
                val badges = buildList {
                    if (shortest && total != null) add("所要時間が最短（${formatMinutes(total)}）" to GREEN)
                    if (recommended) add("おすすめ" to MaterialTheme.colorScheme.primary)
                    if (route.tightTransfer) add("新開地は走れば乗換${wait}分" to AMBER)
                    if (route.umedaRisk) add("乗り過ごすと${shortName(s?.arrivingDest ?: "梅田")}まで行きます" to RED)
                    if (route.shintetsu.transferAtSuzurandai) add("鈴蘭台で三田行きに乗換" to MaterialTheme.colorScheme.onSurfaceVariant)
                    if (route.taxiFromSuzurandai) add("終電後：鈴蘭台止まり → タクシー" to AMBER)
                }
                if (badges.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                        badges.forEach { (t, c) -> Text(t, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = c) }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    // 荒井発／明石発
                    TimeCell(
                        Modifier.weight(1f),
                        main = s?.dep?.toString() ?: "—",
                        sub1 = s?.type?.label,
                        sub2 = s?.dest?.let { shortName(it) + "行" },
                        mainRed = s?.type?.isLimited == true,
                        subRed = s?.type?.isLimited == true,
                    )
                    Arrow()
                    // 乗り換え
                    if (s?.transferAt != null) {
                        val red = s.transferTrainType?.isLimited == true
                        TimeCell(
                            Modifier.weight(1f),
                            main = shortName(s.transferAt!!),
                            sub1 = s.transferDep?.let { "${it}発" } ?: "新開地へ行けない",
                            sub2 = s.transferTrainType?.label,
                            mainSmall = true,
                            subRed = red,
                        )
                    } else {
                        TimeCell(Modifier.weight(1f), main = "なし", sub1 = "そのまま", sub2 = null, mainSmall = true)
                    }
                    Arrow()
                    // 新開地着
                    TimeCell(
                        Modifier.weight(1f),
                        main = route.shinkaichiArr?.toString() ?: "—",
                        sub1 = "神鉄${route.shintetsu.dep}発",
                        sub2 = shortName(route.shintetsu.dest) + "行",
                        mainRed = s?.arrivingType?.isLimited == true,
                        extra = wait?.let { if (route.tightTransfer) "乗換${it}分!" else "乗換${it}分" },
                        extraColor = if (route.tightTransfer) AMBER else null,
                        extraBold = route.tightTransfer,
                    )
                    Arrow()
                    // 北鈴蘭台着（鈴蘭台止まりなら鈴蘭台着 → タクシー）
                    if (route.taxiFromSuzurandai) {
                        TimeCell(
                            Modifier.weight(1f),
                            main = route.kitaArr.toString(),
                            sub1 = "鈴蘭台着",
                            sub2 = "→タクシー",
                            mainAmber = true,
                            subAmber = true,
                            extra = total?.let { "所要${it}分" },
                        )
                    } else {
                        TimeCell(
                            Modifier.weight(1f),
                            main = route.kitaArr.toString(),
                            sub1 = if (route.shinkaichiEstimated && route.shinkaichiArr != null) "新開地着は推定" else null,
                            sub2 = null,
                            extra = total?.let { if (shortest) "最短 ${it}分" else "所要${it}分" },
                            extraColor = if (shortest) GREEN else null,
                            extraBold = shortest,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun TimeCell(
        modifier: Modifier,
        main: String,
        sub1: String?,
        sub2: String?,
        mainRed: Boolean = false,
        subRed: Boolean = false,
        mainSmall: Boolean = false,
        mainAmber: Boolean = false,
        subAmber: Boolean = false,
        extra: String? = null,
        extraColor: Color? = null,
        extraBold: Boolean = false,
    ) {
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        val mainColor = when { mainRed -> RED; mainAmber -> AMBER; else -> Color.Unspecified }
        val subColor = when { subRed -> RED; subAmber -> AMBER; else -> muted }
        Column(modifier) {
            Text(
                main,
                fontSize = if (mainSmall) 15.sp else 20.sp,
                fontWeight = FontWeight.Bold,
                color = mainColor,
                maxLines = 1,
                modifier = if (mainSmall) Modifier.padding(top = 5.dp, bottom = 3.dp) else Modifier,
            )
            sub1?.let { Text(it, fontSize = 11.sp, color = subColor, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            sub2?.let { Text(it, fontSize = 11.sp, color = subColor, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            extra?.let {
                Text(
                    it,
                    fontSize = 11.sp,
                    color = extraColor ?: muted,
                    fontWeight = if (extraBold) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    @Composable
    private fun Arrow() {
        Text(
            "→",
            modifier = Modifier.width(ARROW_W).padding(top = 6.dp),
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    /** 酔っていないときに待機・自動開始を試すための切り替え */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun TestModeCard(onChanged: () -> Unit) {
        val ctx = this
        // 画面側でも状態を持つ（保存だけだと描き直されず、押しても変わって見えない）
        var on by remember { mutableStateOf(Store.testIgnoreTime(ctx)) }
        var standby by remember { mutableStateOf(Store.standbyPlace(ctx)) }
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("テスト（酔っていないときの確認用）", fontWeight = FontWeight.Bold)
                Text("待機と自動開始は本来「平日の21時以降」だけ動きます。試すときはこれをオンにすると、昼間や土日でも動きます。試し終わったら必ずオフに", fontSize = 12.sp)
                FilterChip(
                    selected = on,
                    onClick = {
                        Store.setTestIgnoreTime(ctx, !on)
                        TripLog.add(ctx, TripLog.Category.USER, "テスト用：時間帯・曜日の条件を" + if (!on) "無視する（オン）" else "もとに戻す（オフ）")
                        on = !on; onChanged()
                    },
                    label = { Text(if (on) "時間帯・曜日の条件を無視中（テスト）" else "時間帯・曜日の条件を無視する") },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        if (standby != null) { Standby.pauseTonight(ctx, "設定の「待機をやめる」"); toast("待機をやめました（今夜の自動開始はお休み）") }
                        else { Standby.checkAndStart(ctx, "設定の「今すぐ待機を確認」"); toast("位置を確認しています。駅の500m以内なら待機が始まります（乗車ログに結果が出ます）") }
                        standby = Store.standbyPlace(ctx); onChanged()
                    }) { Text(if (standby != null) "待機をやめる" else "今すぐ待機を確認") }
                    OutlinedButton(onClick = { Sensing.registerAll(ctx); toast("ジオフェンスと動きの判定を登録し直しました") }) { Text("判定を登録し直す") }
                }
                Text(
                    "待機中：" + (standby?.let { "${it.label}駅の近く" } ?: "なし") +
                        "｜位置の許可：" + (if (Sensing.has(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)) "常に" else if (Sensing.has(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) "使用中のみ" else "なし") +
                        "｜身体活動：" + (if (Sensing.has(ctx, Manifest.permission.ACTIVITY_RECOGNITION)) "許可" else "なし"),
                    fontSize = 12.sp,
                )
                TestChecklist(onChanged)
            }
        }
    }

    private data class TestItem(val id: String, val group: String, val title: String, val how: String, val action: Pair<String, () -> Unit>? = null)

    /** テストの確認リスト。確認できた項目にチェックを付ける（端末に保存） */
    @Composable
    private fun TestChecklist(onChanged: () -> Unit) {
        val ctx = this
        var checks by remember { mutableStateOf(Store.testChecks(ctx).toSet()) }
        val items = listOf(
            TestItem("alarm_now", "A. 家で", "音と振動が出る", "「鳴らす」→ 最大音量のアラーム音と強い振動。「起きた（止める）」で止まり、音量が元に戻る",
                "鳴らす" to { Ringer.ring(ctx, RingKind.WAKE, "アラームのテストです。「起きた（止める）」で止まります") }),
            TestItem("siren", "A. 家で", "サイレンが鳴る", "乗り過ごし警報が10回を超えたときの音。最終アラーム（1分前・未応答）もこの音",
                "サイレン" to { Ringer.ring(ctx, RingKind.OVERSHOT_SHINKAICHI, "サイレンのテストです", level = 3) }),
            TestItem("alarm_lock", "A. 家で", "ロック中に鳴動画面が出る", "「1分後」→ 画面を消してロック → 1分後にロック画面の上に赤い鳴動画面が出る",
                "1分後" to { AlarmScheduler.scheduleTest(ctx, 60); toast("1分後に鳴ります。画面を消してください") }),
            TestItem("perms", "A. 家で", "権限がそろっている", "上の表示が「位置の許可：常に」「身体活動：許可」。トップ画面に権限のカードが出ていない"),
            TestItem("trip_card", "A. 家で", "乗車中の欄が出る", "トップの一覧から電車をタップ →「設定する」→ 薄紫の「乗車中」の欄と「アラームON」の通知"),
            TestItem("cancel", "A. 家で", "「中止」の大きいボタン", "乗車中の欄の「中止」→ 大きい3ボタン。黄「新開地で降りた」→ 乗り換え中 → もう一度「中止」→ 赤「全部止める」"),
            TestItem("planned", "A. 家で", "15分前のお知らせ", "出発まで20分くらい先の電車を「予定に入れる」→ 15分前に振動と「帰る時間です」の画面"),
            TestItem("log_share", "A. 家で", "乗車ログの共有", "乗車ログ → 共有 → 本文が新しい方から約300行、全文がファイルで添付"),
            TestItem("standby", "B. 駅の近くで", "待機が始まる", "条件無視をオンにして、荒井・伊保・明石・三宮の500m以内へ。1〜2分で緑の「待機中」と通知。すぐ試すなら「確認」",
                "確認" to { Standby.checkAndStart(ctx, "確認リストの「確認」"); toast("位置を確認しています（結果は乗車ログ）") }),
            TestItem("standby_walk", "B. 駅の近くで", "歩いて離れると待機が終わる", "駅から1.5km以上歩く → 待機が終わる（ログ「電車の速さが出ない」）"),
            TestItem("auto_board", "C. 1〜2駅乗る", "乗ったら自動でアラーム", "待機中に新開地方面（東）の電車に乗る → 1〜2分で「乗車中：山陽に乗車中」と「アラームON」の通知"),
            TestItem("auto_reverse", "C. 1〜2駅乗る", "逆向きは始まらない", "姫路方面の電車に乗る → 自動開始しない（ログ「新開地に近づいていない」）"),
            TestItem("free_shinkaichi", "D. いつでも", "どこからでもモード（新開地）", "三宮か新開地の手前から乗り「新開地 経由」→ 3km手前で振動、1km手前で音、降りて歩くと止まる"),
            TestItem("free_kita", "D. いつでも", "どこからでもモード（北鈴蘭台）", "神戸電鉄で北鈴蘭台へ → 2.5km手前で音、700m手前で音、「起きた」を押さずに着くとサイレン"),
            TestItem("test_off", "最後に", "条件無視をオフに戻した", "上のチップをオフにし、トップ画面の橙の「テスト中」が消えた"),
        )
        Text("確認リスト（${checks.size} / ${items.size}）", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        var lastGroup = ""
        items.forEach { item ->
            if (item.group != lastGroup) {
                lastGroup = item.group
                Text(item.group, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp))
            }
            val done = item.id in checks
            Row(verticalAlignment = Alignment.Top) {
                Checkbox(checked = done, onCheckedChange = {
                    Store.setTestCheck(ctx, item.id, it)
                    TripLog.add(ctx, TripLog.Category.USER, "テスト確認：${item.title} を" + if (it) "確認済みにした" else "未確認に戻した")
                    checks = Store.testChecks(ctx).toSet()
                })
                Column(Modifier.weight(1f).padding(top = 12.dp)) {
                    Text(item.title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(item.how, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    item.action?.let { (label, run) ->
                        OutlinedButton(onClick = { run(); onChanged() }) { Text(label, fontSize = 12.sp) }
                    }
                }
            }
        }
        TextButton(onClick = { Store.clearTestChecks(ctx); checks = emptySet() }) { Text("チェックをすべて外す") }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun AlarmTestCard() {
        val ctx = this
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("アラームのテスト", fontWeight = FontWeight.Bold)
                Text("本番と同じ鳴らし方で鳴らします。鳴っている間はアラーム音量を最大にし、強い振動を続けます（止めると音量は元に戻ります）", fontSize = 12.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        TripLog.add(ctx, TripLog.Category.RING, "アラームのテスト（今すぐ）を鳴らした")
                        Ringer.ring(ctx, RingKind.WAKE, "アラームのテストです。「起きた（止める）」で止まります")
                    }) { Text("今すぐ鳴らす") }
                    OutlinedButton(onClick = {
                        TripLog.add(ctx, TripLog.Category.RING, "アラームのテスト（サイレン）を鳴らした")
                        Ringer.ring(ctx, RingKind.OVERSHOT_SHINKAICHI, "サイレンのテストです。乗り過ごし警報が10回を超えても止まらないときは、この音で鳴ります", level = 3)
                    }) { Text("サイレン") }
                    Button(onClick = {
                        AlarmScheduler.scheduleTest(ctx, 60)
                        TripLog.add(ctx, TripLog.Category.USER, "アラームのテスト（1分後）を予約した")
                        toast("1分後に鳴ります。画面を消して待ってください")
                    }) { Text("1分後に鳴らす") }
                }
                Text("「1分後」は予約から鳴るまで本番と同じ流れです。画面を消して、ロック中に鳴るか確かめてください", fontSize = 12.sp)
            }
        }
    }

    @Composable
    private fun SettingsCard(onChanged: () -> Unit) {
        val ctx = this
        var runText by remember { mutableStateOf(Store.sanyoRunMinutes(ctx)?.toString() ?: "") }
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("設定", fontWeight = FontWeight.Bold)
                Row {
                    OutlinedTextField(
                        value = runText,
                        onValueChange = { runText = it.filter(Char::isDigit).take(3) },
                        label = { Text("荒井→新開地の所要分") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.width(220.dp),
                    )
                    TextButton(onClick = {
                        Store.saveSanyoRunMinutes(ctx, runText.toIntOrNull())
                        toast("保存しました"); onChanged()
                    }) { Text("保存") }
                }
                Text("山陽の時刻表が未入力の間は、乗車時刻＋この分数で新開地着を推定します", fontSize = 12.sp)

                Text("駅の位置", fontWeight = FontWeight.Bold)
                Text(
                    "初期値として各駅の位置（Yahoo!路線情報）が入っているので、登録しなくても判定に使います。" +
                        "ホームの位置などで判定がずれるときだけ、その駅にいるときに上書きしてください",
                    fontSize = 12.sp,
                )
                val saved = Store.savedStations(ctx)
                StationId.entries.forEach { id ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${id.label}：" + if (saved[id] != null) "自分で登録" else "初期値",
                            modifier = Modifier.width(150.dp),
                            fontSize = 13.sp,
                        )
                        TextButton(onClick = { registerHere(id, onChanged) }) { Text("今いる場所で上書き", fontSize = 12.sp) }
                        if (saved[id] != null) {
                            TextButton(onClick = {
                                Store.clearStation(ctx, id)
                                if (id == StationId.ARAI || id == StationId.AKASHI) Sensing.registerOriginGeofences(ctx)
                                onChanged()
                            }) { Text("戻す", fontSize = 12.sp) }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PermissionCard(showOptional: Boolean) {
        val ctx = this
        var tick by remember { mutableIntStateOf(0) }
        val basic = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            Sensing.registerAll(ctx); tick++
        }
        val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            Sensing.registerAll(ctx); tick++
        }
        val basicPermissions = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACTIVITY_RECOGNITION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missingBasic = remember(tick, resumeTick) { basicPermissions.filterNot { Sensing.has(ctx, it) } }
        val missingBackground = remember(tick, resumeTick) { !Sensing.has(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
        val nm = getSystemService(NotificationManager::class.java)
        val missingFullScreen = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !nm.canUseFullScreenIntent()
        val am = getSystemService(AlarmManager::class.java)
        val missingExact = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()

        val requiredOk = missingBasic.isEmpty() && !missingFullScreen && !missingExact
        if (requiredOk && (!missingBackground || !showOptional)) return
        if (requiredOk) {
            // 必須はそろっている。「常に許可」は自動開始を使うときだけ必要
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("位置情報は「使用中のみ許可」です", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        "画面から「この電車でアラーム設定」「今乗った」を押せば、アプリを閉じても画面を消しても動きます。" +
                            "荒井を出たら自動で始める機能を使うときだけ「常に許可」が必要です。",
                        fontSize = 12.sp,
                    )
                    TextButton(onClick = { background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }) {
                        Text("自動開始を使う（「常に許可」にする）")
                    }
                }
            }
            return
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("権限の設定が必要です", fontWeight = FontWeight.Bold)
                if (missingBasic.isNotEmpty()) {
                    OutlinedButton(onClick = { basic.launch(missingBasic.toTypedArray()) }) {
                        Text("位置情報（使用中のみで可）・身体活動・通知を許可")
                    }
                }
                if (missingFullScreen) {
                    OutlinedButton(onClick = {
                        startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
                    }) { Text("ロック画面にアラームを全画面表示する許可") }
                }
                if (missingExact) {
                    OutlinedButton(onClick = {
                        startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                    }) { Text("正確なアラームを許可") }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerHere(id: StationId, onChanged: () -> Unit) {
        if (!Sensing.has(this, Manifest.permission.ACCESS_FINE_LOCATION)) {
            toast("先に位置情報を許可してください"); return
        }
        LocationServices.getFusedLocationProviderClient(this)
            .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { loc ->
                if (loc == null) { toast("位置を取得できませんでした。屋外で再度お試しください"); return@addOnSuccessListener }
                Store.saveStation(this, id, LatLon(loc.latitude, loc.longitude))
                if (id == StationId.ARAI || id == StationId.AKASHI) Sensing.registerOriginGeofences(this)
                toast("${id.label}を登録しました（誤差 約${loc.accuracy.toInt()}m）")
                onChanged()
            }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}

/**
 * 乗る駅のタブ。
 * [filter] は一覧に出す列車、[boardingFilter] は「今乗った」で乗車時刻に合わせる列車（時間帯で絞らない）。
 */
private enum class StartTab(
    val label: String,
    val origin: Origin,
    val filter: (SanyoTrain) -> Boolean,
    val redLabel: Boolean = false,
    val boardingFilter: (SanyoTrain) -> Boolean = filter,
    /** 「この時刻以降、○○はありません」の○○ */
    val kind: String = "普通",
) {
    // 荒井の普通は、一覧には21時以降だけ出す（夕方は特急タブを使う）。東二見で乗り換える版は別タブ
    ARAI_LOCAL(
        "荒井（普通）", Origin.ARAI,
        filter = { it.type == TrainType.LOCAL && !it.viaFutami && it.dep >= ServiceTime(21 * 60) },
        boardingFilter = { it.type == TrainType.LOCAL && !it.viaFutami },
    ),
    // 荒井から普通に乗り、東二見で直通特急などに乗り換える（夕方以外はこれが一番早い）
    ARAI_FUTAMI("荒井（東二見乗換）", Origin.ARAI, { it.viaFutami }, kind = "東二見で乗り換える普通"),
    ARAI_LIMITED("荒井（特急）", Origin.ARAI, { it.type.isLimited }, redLabel = true, kind = "特急"),
    AKASHI_LOCAL("明石（普通）", Origin.AKASHI, { it.type == TrainType.LOCAL }),
    AKASHI_LIMITED("明石（特急）", Origin.AKASHI, { it.type.isLimited }, redLabel = true, kind = "特急"),
}

/** 駅名・行先の括弧書きを省く（神戸三宮(阪神) → 神戸三宮） */
private fun shortName(name: String) = name.replace(Regex("[(（].*?[)）]"), "")

private val RED = Color(0xFFC00000)
private val AMBER = Color(0xFFB36B00)
private val GREEN = Color(0xFF00703C)
private val ARROW_W = 16.dp
