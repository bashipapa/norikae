package norikae.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** data/timetable.json の実データ（平日）で、経路が想定どおり組めるか */
class RealDataTest {
    private val tt = loadRealTimetable()
    private val planner = RoutePlanner(tt)

    @Test
    fun sanyoLoaded() {
        // 荒井発は16時台から（夕方の直通特急 16:57発〜を含む）
        assertEquals("16:03", tt.sanyo.first().dep.toString())
        assertEquals("24:14", tt.sanyo.last().dep.toString())
        // 乗り換えなしの本数（東二見で乗り換える版は同じ発車時刻の別の1本として入る）
        assertEquals(13, tt.sanyo.count { it.dep >= t("21:00") && !it.viaFutami })
    }

    @Test
    fun routesFrom21() {
        // 乗り換えなしの経路だけ（東二見乗換の版は別タブ）
        val routes = planner.plan(t("21:00")) { !it.viaFutami }
        assertEquals(
            listOf("21:00", "21:15", "21:32", "21:47", "22:04", "22:19", "22:33", "22:47"),
            routes.map { it.sanyo!!.dep.toString() },
        )
        assertEquals(
            listOf("23:00", "22:45", "23:15", "23:35", "24:08", "24:08", "23:50", "24:17"),
            routes.map { it.kitaArr.toString() },
        )
        // 最後の 22:47 だけが鈴蘭台止まり（タクシー）
        assertEquals(listOf(false, false, false, false, false, false, false, true), routes.map { it.taxiFromSuzurandai })
    }

    @Test
    fun lastDepartureFromArai() {
        val last = assertNotNull(planner.lastDepartureRoute())
        assertEquals("22:33", last.sanyo!!.dep.toString())
        assertEquals("23:30", last.shintetsu.dep.toString())
        assertEquals("23:50", last.kitaArr.toString())
        assertTrue(last.umedaRisk, "東二見で直通特急に乗り換えるので梅田注意")
    }

    @Test
    fun after2247OnlyTaxiFromSuzurandai() {
        // 22:47 は新開地 24:00着 → 北鈴蘭台行きはもう無いが、24:03 鈴蘭台止まりに乗れる（鈴蘭台 24:17着 → タクシー）
        val routes = planner.plan(t("22:40")) { !it.viaFutami }
        assertEquals(1, routes.size)
        val r = routes.single()
        assertTrue(r.taxiFromSuzurandai)
        assertEquals("鈴蘭台", r.alightStation)
        assertEquals("24:03", r.shintetsu.dep.toString())
        assertEquals("24:17", r.kitaArr.toString())
        assertEquals("24:03", planner.routeFromBoarding(t("22:48"))!!.shintetsu.dep.toString())
        // 東二見乗換の版も入れると、23:03 普通 → 東二見 23:25 直通特急 → 新開地 23:55 → 24:03 鈴蘭台止まり が加わる
        assertEquals(listOf("22:47", "23:03"), planner.plan(t("22:40")).map { it.sanyo!!.dep.toString() })
        // 23:03 以降、乗り換えなしでは新開地に行けない。東二見乗換の版なら 23:03 が最後（鈴蘭台止まり → タクシー）
        assertTrue(planner.plan(t("23:00")) { !it.viaFutami }.isEmpty())
        assertEquals(listOf("23:03"), planner.plan(t("23:00")).map { it.sanyo!!.dep.toString() })
        assertEquals("22:47", planner.lastTaxiRoute { !it.viaFutami }!!.sanyo!!.dep.toString())
        assertEquals("23:03", planner.lastTaxiRoute()!!.sanyo!!.dep.toString())
        // 電車で北鈴蘭台まで帰れる荒井発の最終は 22:33 のまま
        assertEquals("22:33", planner.lastDepartureRoute()!!.sanyo!!.dep.toString())
    }

    @Test
    fun taxiRouteIsNotRecommendedWhenTrainRouteExists() {
        val routes = planner.plan(t("22:30")) { !it.viaFutami }
        assertEquals(listOf("22:33", "22:47"), routes.map { it.sanyo!!.dep.toString() })
        assertEquals("22:33", planner.recommend(routes)!!.sanyo!!.dep.toString())
        // タクシー経路しか無ければそれを出す
        assertEquals("22:47", planner.recommend(planner.plan(t("22:40")) { !it.viaFutami })!!.sanyo!!.dep.toString())
    }

    @Test
    fun directLimitedTransferIsNotLocal() {
        val t2115 = tt.sanyo.first { it.dep == t("21:15") }
        assertEquals(TrainType.DIRECT_LIMITED, t2115.transferTrainType)
        assertFalse(t2115.isLocalOnly)
        assertTrue(t2115.goesToUmeda)
        val t2100 = tt.sanyo.first { it.dep == t("21:00") }
        assertTrue(t2100.isLocalOnly)
        assertFalse(t2100.goesToUmeda)
    }

    @Test
    fun recommendationPrefersLocal() {
        // 21:00 から探すと、最速は 21:15（直特乗換、22:45着）。21:00 普通は 23:00着で差15分 → 普通を選ぶ
        val routes = planner.plan(t("21:00"))
        assertEquals("21:00", planner.recommend(routes, 15)!!.sanyo!!.dep.toString())
    }
}

class StationDataTest {
    private val tt = loadRealTimetable()

    @Test
    fun allStationsHaveDefaultLocations() {
        assertEquals(StationId.entries.toSet(), tt.stations.keys)
    }

    @Test
    fun neighbouringStationRadiiDoNotOverlap() {
        val kita = tt.stations.getValue(StationId.KITA_SUZURANDAI)
        val yama = tt.stations.getValue(StationId.YAMANOMACHI)
        val suzu = tt.stations.getValue(StationId.SUZURANDAI)
        val nishi = tt.stations.getValue(StationId.SUZURANDAI_NISHIGUCHI)
        // 北鈴蘭台の半径400m と 山の街の半径300m が重ならない
        assertTrue(kita.distanceTo(yama) > 700, "北鈴蘭台〜山の街 ${kita.distanceTo(yama)}m")
        // 鈴蘭台（正しい路線）にいるときに 鈴蘭台西口の半径300m に入らない
        assertTrue(suzu.distanceTo(nishi) > 300, "鈴蘭台〜鈴蘭台西口 ${suzu.distanceTo(nishi)}m")
    }

    @Test
    fun transferTimesParsed() {
        val t2233 = tt.sanyo.first { it.dep == t("22:33") }
        assertEquals("東二見", t2233.transferAt)
        assertEquals("22:48", t2233.transferArr.toString())
        assertEquals("22:53", t2233.transferDep.toString())
    }
}

/** 山陽明石発（明石（特急）・明石（普通）タブ） */
class AkashiDataTest {
    private val tt = loadRealTimetable()
    private val planner = RoutePlanner(tt)
    private val limited: (SanyoTrain) -> Boolean = { it.type.isLimited }
    private val local: (SanyoTrain) -> Boolean = { it.type == TrainType.LOCAL }

    @Test
    fun akashiLoaded() {
        assertTrue(tt.sanyoAkashi.isNotEmpty())
        assertTrue(tt.sanyoAkashi.any { it.type == TrainType.DIRECT_LIMITED })
        assertTrue(tt.sanyoAkashi.any { it.type == TrainType.LOCAL })
        assertTrue(StationId.AKASHI in tt.stations)
    }

    @Test
    fun limitedTabRoutes() {
        val routes = planner.plan(t("21:00"), Origin.AKASHI, limited)
        assertTrue(routes.all { it.sanyo!!.type.isLimited && it.origin == Origin.AKASHI })
        assertEquals("21:13", routes.first().sanyo!!.dep.toString())
        // 北鈴蘭台まで電車で帰れる最終は 23:01（新開地 23:24 → 23:30 → 北鈴蘭台 23:50）
        val last = planner.lastDepartureRoute(Origin.AKASHI, limited)!!
        assertEquals("23:01", last.sanyo!!.dep.toString())
        assertEquals("23:50", last.kitaArr.toString())
        // 23:33 直通特急（御影行き）は鈴蘭台止まり → タクシー
        assertEquals("23:33", planner.lastTaxiRoute(Origin.AKASHI, limited)!!.sanyo!!.dep.toString())
    }

    @Test
    fun localTabRoutes() {
        val routes = planner.plan(t("21:00"), Origin.AKASHI, local)
        assertTrue(routes.all { it.sanyo!!.type == TrainType.LOCAL })
        val last = planner.lastDepartureRoute(Origin.AKASHI, local)!!
        assertEquals("23:04", last.sanyo!!.dep.toString())
        assertEquals("24:08", last.kitaArr.toString())
        assertEquals("23:22", planner.lastTaxiRoute(Origin.AKASHI, local)!!.sanyo!!.dep.toString())
    }

    @Test
    fun boardingAtAkashiPicksByTab() {
        // 21:14 に明石で乗車：特急タブなら 21:13 直通特急、普通タブなら 21:00 普通（21:15 はまだ発車前）
        assertEquals("21:13", planner.routeFromBoarding(t("21:14"), Origin.AKASHI, limited)!!.sanyo!!.dep.toString())
        assertEquals("21:15", planner.routeFromBoarding(t("21:16"), Origin.AKASHI, local)!!.sanyo!!.dep.toString())
    }
}

/** 荒井（特急）・荒井（普通）タブ（夕方） */
class AraiEveningTest {
    private val tt = loadRealTimetable()
    private val planner = RoutePlanner(tt)
    private val limited: (SanyoTrain) -> Boolean = { it.type.isLimited }
    private val local: (SanyoTrain) -> Boolean = { it.type == TrainType.LOCAL }

    @Test
    fun limitedTrainsStopAtAraiInEvening() {
        val lim = tt.sanyo.filter { it.type.isLimited }
        assertEquals("16:57", lim.first().dep.toString())
        assertEquals("20:24", lim.last().dep.toString())
        assertTrue(lim.any { it.type == TrainType.S_LIMITED })
    }

    @Test
    fun limitedTabRoutes() {
        val routes = planner.plan(t("17:00"), Origin.ARAI, limited)
        assertTrue(routes.isNotEmpty() && routes.all { it.sanyo!!.type.isLimited })
        assertEquals("17:04", routes.first().sanyo!!.dep.toString())
        // 特急で北鈴蘭台まで帰れる最終：20:24 直通特急 → 新開地 21:08 → 21:11 三田行き → 北鈴蘭台 21:29
        val last = planner.lastDepartureRoute(Origin.ARAI, limited)!!
        assertEquals("20:24", last.sanyo!!.dep.toString())
        assertEquals("21:11", last.shintetsu.dep.toString())
        assertEquals("21:29", last.kitaArr.toString())
        // 21時より前に出る電車は乗り過ごし警告を出さない
        assertFalse(last.umedaRisk)
    }

    @Test
    fun localTabIncludesEveningAndNight() {
        val routes = planner.plan(t("16:00"), Origin.ARAI) { local(it) && !it.viaFutami }
        assertTrue(routes.all { it.sanyo!!.type == TrainType.LOCAL })
        assertEquals("16:03", routes.first().sanyo!!.dep.toString())
        assertEquals("22:47", routes.last().sanyo!!.dep.toString()) // 乗り換えなしの最後は鈴蘭台止まり（タクシー）
    }

    @Test
    fun boardingLimitedAtAraiInEvening() {
        // 18:28 に荒井で特急に乗った → 18:27 直通特急
        val r = planner.routeFromBoarding(t("18:28"), Origin.ARAI, limited)!!
        assertEquals("18:27", r.sanyo!!.dep.toString())
        assertEquals("19:10", r.shinkaichiArr.toString())
    }
}

/** 合計の所要時間と、走れば乗れる乗り換え */
class TotalTimeAndTransferTest {
    private val tt = loadRealTimetable()
    private val planner = RoutePlanner(tt)

    @Test
    fun transferIsOneMinute() {
        assertEquals(1, tt.transferMinutesAtShinkaichi)
    }

    @Test
    fun totalMinutesAndShortest() {
        val routes = planner.plan(t("21:00"))
        val r2115 = routes.first { it.sanyo!!.dep == t("21:15") }
        // 21:15 → 北鈴蘭台 22:45着 = 90分
        assertEquals(90, r2115.totalMinutes)
        assertEquals("1時間30分", formatMinutes(90))
        assertEquals("44分", formatMinutes(44))
        // 一番短いのはタクシーを除いた中で所要時間が最小のもの
        val shortest = planner.shortest(routes)!!
        assertEquals(routes.filter { !it.taxiFromSuzurandai }.minOf { it.totalMinutes!! }, shortest.totalMinutes)
    }

    @Test
    fun tightTransferIsFlagged() {
        // 22:33 発は新開地 23:24着 → 23:30発（6分）なので走らなくてよい
        val r2233 = planner.plan(t("22:30")).first { it.sanyo!!.dep == t("22:33") }
        assertEquals(6, r2233.waitAtShinkaichi)
        assertTrue(!r2233.tightTransfer)
        // 2分以内の乗り換えは「走る」扱いで、新開地の本アラームでも知らせる
        val tight = planner.plan(t("16:00")).firstOrNull { it.tightTransfer }
        if (tight != null) {
            assertTrue(tight.waitAtShinkaichi!! in 1..2)
            val main = AlarmPlanner.plan(tight).first { it.kind == AlarmKind.SHINKAICHI_MAIN }
            assertTrue(main.message.contains("走って"), main.message)
        }
    }
}

class RecommendTieBreakTest {
    private val planner = RoutePlanner(loadRealTimetable())

    @Test
    fun sameArrivalPrefersLaterDeparture() {
        // 17:04 S特急 と 17:14 直通特急 はどちらも北鈴蘭台 18:22着 → 遅く出る 17:14（所要が短い）を選ぶ
        val routes = planner.plan(t("17:00"), Origin.ARAI) { it.type.isLimited }
        val r = planner.recommend(routes)!!
        assertEquals("17:14", r.sanyo!!.dep.toString())
        assertEquals("18:22", r.kitaArr.toString())
    }
}

class NoOvershootWarningBefore21Test {
    private val planner = RoutePlanner(loadRealTimetable())

    @Test
    fun eveningLimitedHasNoWarningAndNormalPreAlarm() {
        // 17:14 直通特急（大阪梅田行き）：21時より前なので警告なし、新開地の予告は3分前
        val r = planner.plan(t("17:00"), Origin.ARAI) { it.type.isLimited }.first { it.sanyo!!.dep == t("17:14") }
        assertTrue(r.sanyo!!.goesToUmeda)
        assertFalse(r.umedaRisk)
        val pre = AlarmPlanner.plan(r).first { it.kind == AlarmKind.SHINKAICHI_PRE }
        assertEquals(r.shinkaichiArr!! - 3, pre.at)
        assertFalse(pre.message.contains("梅田"))
    }

    @Test
    fun after21StillWarns() {
        // 明石 21:13 直通特急は21時以降なので警告あり。予告は（梅田行きでも）3分前
        val r = planner.plan(t("21:00"), Origin.AKASHI) { it.type.isLimited }.first()
        assertTrue(r.umedaRisk)
        val pre = AlarmPlanner.plan(r).first { it.kind == AlarmKind.SHINKAICHI_PRE }
        assertEquals(r.shinkaichiArr!! - 3, pre.at)
    }
}


/** 古いダウンロード時刻表（三宮などの駅が無い）でも、同梱の駅の位置で補える（2026-11-19 に鳴らなかった原因の再発防止） */
class StationFallbackTest {
    @Test
    fun missingStationsAreFilledFromBundled() {
        val bundled = loadRealTimetable()
        val oldJson = """{"stations": {"SHINKAICHI": {"lat": 34.676527, "lon": 135.169552}}, "shintetsu": {"weekday": [{"dep": "22:00", "type": "普通", "dest": "三田", "kitaSuzurandai": "22:18"}]}}"""
        val old = Timetable.parse(oldJson)
        assertEquals(null, old.stations[StationId.SANNOMIYA])
        val merged = old.withStationsFrom(bundled)
        assertEquals(bundled.stations[StationId.SANNOMIYA], merged.stations[StationId.SANNOMIYA])
        assertEquals(bundled.stations[StationId.TANIGAMI], merged.stations[StationId.TANIGAMI])
        // 自分の方にある駅はそのまま
        assertEquals(LatLon(34.676527, 135.169552), merged.stations[StationId.SHINKAICHI])
    }
}

/** 荒井（東二見乗換）：普通で東二見まで行き、直通特急などに乗り換える版（2026-12-15 取得の実データ） */
class FutamiTransferTest {
    private val tt = loadRealTimetable()
    private val planner = RoutePlanner(tt)

    @Test
    fun futamiVersionsArriveEarlierThanStayingOnTheLocal() {
        val via = tt.sanyo.filter { it.viaFutami }
        assertTrue(via.size >= 15, "東二見乗換の本数 ${via.size}")
        for (v in via) {
            assertEquals("東二見", v.transferAt)
            assertTrue(v.transferTrainType!!.isLimited, "${v.dep} の乗り換え先が特急系でない")
            val orig = tt.sanyo.first { it.dep == v.dep && !it.viaFutami }
            orig.shinkaichiArr?.let { assertTrue(v.shinkaichiArr!! < it, "${v.dep}：乗り換えても早くない") }
        }
    }

    @Test
    fun arai2132ViaFutami() {
        // 荒井 21:32 普通（神戸三宮行き）→ 東二見 21:47着 → 21:51 直通特急 → 新開地 22:22（乗り通すと 22:43）
        val v = tt.sanyo.first { it.dep == t("21:32") && it.viaFutami }
        assertEquals("21:47", v.transferArr.toString())
        assertEquals("21:51", v.transferDep.toString())
        assertEquals("22:22", v.shinkaichiArr.toString())
        assertTrue(v.goesToUmeda)
    }

    @Test
    fun futamiTabListsOnlyTransferVersions() {
        val routes = planner.plan(t("21:10"), Origin.ARAI) { it.viaFutami }
        assertEquals("21:15", routes.first().sanyo!!.dep.toString())
        assertTrue(routes.all { it.sanyo!!.viaFutami })
        // 荒井（普通）タブには乗り換え版を出さない
        val locals = planner.plan(t("21:10"), Origin.ARAI) { it.type == TrainType.LOCAL && !it.viaFutami }
        assertTrue(locals.isNotEmpty() && locals.none { it.sanyo!!.viaFutami })
    }

    @Test
    fun boardingWithoutFilterPrefersEarlierArrival() {
        // 自動開始（種別を問わない）は、同じ発車時刻なら新開地に早く着く東二見乗換の版（早めに鳴る方が安全）
        val r = planner.routeFromBoarding(t("21:32"), Origin.ARAI)!!
        assertTrue(r.sanyo!!.viaFutami)
        assertEquals("22:22", r.shinkaichiArr.toString())
    }

    @Test
    fun lateLocalViaFutamiReachesLastTaxiTrain() {
        // 荒井 23:03 普通は乗り通すと新開地へ行けないが、東二見 23:25 直通特急（御影行き）で新開地 23:55 → 24:03 鈴蘭台止まり
        val v = tt.sanyo.first { it.dep == t("23:03") && it.viaFutami }
        assertEquals("23:55", v.shinkaichiArr.toString())
        val route = planner.plan(t("23:00"), Origin.ARAI) { it.viaFutami }.first { it.sanyo!!.dep == t("23:03") }
        assertTrue(route.taxiFromSuzurandai)
    }
}
