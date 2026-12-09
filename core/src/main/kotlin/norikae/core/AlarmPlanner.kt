package norikae.core

enum class AlarmKind {
    /** 新開地の手前の予告 */
    SHINKAICHI_PRE,
    /** 新開地 到着直前 */
    SHINKAICHI_MAIN,
    /** 新開地で降りたかの確認（鳴らさず判定だけ） */
    SHINKAICHI_CHECK,
    /** 北鈴蘭台の手前の予告 */
    KITA_PRE,
    /** 北鈴蘭台 到着直前 */
    KITA_MAIN,
    /** 北鈴蘭台で降りたかの確認（鳴らさず判定だけ） */
    KITA_CHECK,
    /** 出発の15分前のお知らせ（事前に予定を入れたとき） */
    DEPART_REMINDER,
    /** 新開地の予告のあと「起きた」が押されるまで、1分おきに起こし直す */
    WAKE_REPEAT_SHINKAICHI,
    /** 北鈴蘭台の予告のあと「起きた」が押されるまで、1分おきに起こし直す */
    WAKE_REPEAT_KITA,
    /** どこからでもモード：1分後に見直す（起こし直し・乗り過ごし警報の繰り返し・位置が取れないときの時刻での起こし） */
    FREE_TICK,
    /** 新開地 到着1分前の最終アラーム。本アラームのあと「起きた」が無ければサイレン（2026-12-09 に降りられなかった対策） */
    SHINKAICHI_FINAL,
    /** 北鈴蘭台 到着1分前の最終アラーム（同上） */
    KITA_FINAL;

    val isCheck: Boolean get() = this == SHINKAICHI_CHECK || this == KITA_CHECK
    val isShinkaichi: Boolean get() = this == SHINKAICHI_PRE || this == SHINKAICHI_MAIN || this == SHINKAICHI_CHECK || this == SHINKAICHI_FINAL
}

data class PlannedAlarm(val kind: AlarmKind, val at: ServiceTime, val message: String)

data class AlarmSettings(
    /**
     * 新開地の予告（振動）: 到着の何分前か。
     * 2026-12-01 に「2分前で十分」で 2 にしたが、12-09 に音が鳴ってから起きて動くまで約2分かかり降りられなかったので、
     * 予告3分前（振動）→ 本アラーム2分前（音）→ 最終1分前（起きていなければサイレン）に段階を増やした
     */
    val shinkaichiPreMinutes: Int = 3,
    /** 直通特急など梅田まで行く列車のときの新開地予告（同じ3分前。以前は8分前） */
    val shinkaichiPreMinutesUmedaRisk: Int = 3,
    /** 北鈴蘭台の予告 */
    val kitaPreMinutes: Int = 3,
    /** 本アラーム（音）: 到着の何分前か */
    val mainMinutes: Int = 2,
    /** 最終アラーム: 到着の何分前か。本アラーム以降に「起きた」が無ければサイレン */
    val finalMinutes: Int = 1,
    /** 到着から何分後に「降りたか」を確認するか */
    val checkAfterMinutes: Int = 2,
    /** 乗り過ごし警報を何回まで繰り返すか（1分おき）。既定は上限なし＝電車に乗っている限り鳴らし続ける */
    val maxOvershootRings: Int = Int.MAX_VALUE,
    /** 乗り過ごしのあと、同じ場所（150m以内）にこの分数以上とどまり、乗り物でなければ「降りた」とみなす */
    val offTrainStayMinutes: Int = 5,
    /** 出発の何分前に「帰る時間」を知らせるか */
    val departReminderMinutes: Int = 15,
    /** 普通優先の許容差（分） */
    val localPreferenceToleranceMinutes: Int = 15,
)

object AlarmPlanner {

    fun plan(route: Route, settings: AlarmSettings = AlarmSettings()): List<PlannedAlarm> {
        val alarms = mutableListOf<PlannedAlarm>()
        route.shinkaichiArr?.let { arr ->
            val pre = if (route.umedaRisk) settings.shinkaichiPreMinutesUmedaRisk else settings.shinkaichiPreMinutes
            val warn = if (route.umedaRisk) "（乗り過ごすと梅田まで行きます）" else ""
            alarms += PlannedAlarm(AlarmKind.SHINKAICHI_PRE, arr - pre, "まもなく新開地。起きてください$warn")
            val hurry = if (route.tightTransfer) "乗り換え${route.waitAtShinkaichi}分、走って！" else ""
            alarms += PlannedAlarm(AlarmKind.SHINKAICHI_MAIN, arr - settings.mainMinutes, "次は新開地。${hurry}降りて神戸電鉄 ${route.shintetsu.dep} ${route.shintetsu.dest}行きに乗り換え")
            alarms += PlannedAlarm(AlarmKind.SHINKAICHI_FINAL, arr - settings.finalMinutes, "新開地に着きます！今すぐ降りてください")
            alarms += PlannedAlarm(AlarmKind.SHINKAICHI_CHECK, arr + settings.checkAfterMinutes, "")
        }
        alarms += kitaAlarms(route.shintetsu, settings)
        return alarms.sortedBy { it.at }
    }

    fun kitaAlarms(train: ShintetsuTrain, settings: AlarmSettings = AlarmSettings()): List<PlannedAlarm> {
        val arr = train.finalArr ?: return emptyList()
        if (train.endsAtSuzurandai) {
            // 鈴蘭台止まり（終電後）。終点なので乗り過ごしは無いが、車内で寝続けないよう起こす
            return listOf(
                PlannedAlarm(AlarmKind.KITA_PRE, arr - settings.kitaPreMinutes, "まもなく終点の鈴蘭台。起きてください（鈴蘭台からタクシー）"),
                PlannedAlarm(AlarmKind.KITA_MAIN, arr - settings.mainMinutes, "次は終点の鈴蘭台。降りてください"),
                PlannedAlarm(AlarmKind.KITA_FINAL, arr - settings.finalMinutes, "終点の鈴蘭台に着きます！今すぐ降りてください"),
                PlannedAlarm(AlarmKind.KITA_CHECK, arr + settings.checkAfterMinutes, ""),
            )
        }
        val transfer = if (train.transferAtSuzurandai) "鈴蘭台で三田行きに乗り換え。" else ""
        return listOf(
            PlannedAlarm(AlarmKind.KITA_PRE, arr - settings.kitaPreMinutes, "${transfer}まもなく北鈴蘭台。起きてください"),
            PlannedAlarm(AlarmKind.KITA_MAIN, arr - settings.mainMinutes, "次は北鈴蘭台。降りてください"),
            PlannedAlarm(AlarmKind.KITA_FINAL, arr - settings.finalMinutes, "北鈴蘭台に着きます！今すぐ降りてください"),
            PlannedAlarm(AlarmKind.KITA_CHECK, arr + settings.checkAfterMinutes, ""),
        )
    }
}
