package norikae.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 種別。普通以外は「速い代わりに乗り過ごすと遠くまで行く」可能性がある */
enum class TrainType(val label: String, val isLocal: Boolean) {
    LOCAL("普通", true),
    SEMI_EXPRESS("準急", false),
    EXPRESS("急行", false),
    SPECIAL_RAPID("特快速", false),
    S_LIMITED("S特急", false),
    LIMITED("特急", false),
    DIRECT_LIMITED("直通特急", false),
    OTHER("その他", false);

    /** 特急系（直通特急・特急・S特急）。画面では赤字 */
    val isLimited: Boolean get() = this == DIRECT_LIMITED || this == LIMITED || this == S_LIMITED

    companion object {
        fun fromLabel(label: String): TrainType =
            entries.firstOrNull { it.label == label.replace("Ｓ", "S") } ?: OTHER
    }
}

/** 山陽電車で乗る駅 */
enum class Origin(val label: String, val station: StationId) {
    ARAI("荒井", StationId.ARAI),
    AKASHI("山陽明石", StationId.AKASHI),
}

/**
 * 自動開始の対象駅。21時以降（平日）に、この駅の範囲（半径300m）を出て15分以内に「乗り物」を検知したら開始する。
 * [origin] がある駅は時刻表の乗車（荒井・明石の時刻表）、無い駅（三宮）は「どこからでもモード」で始める。
 * [minutesToOrigin] は、この駅から [origin] の駅まで電車で何分か（伊保→荒井 1分。Yahoo!路線情報 2026-12-09 確認）
 */
enum class AutoStartPlace(val label: String, val station: StationId, val origin: Origin?, val minutesToOrigin: Int = 0) {
    ARAI("荒井", StationId.ARAI, Origin.ARAI),
    IHO("伊保", StationId.IHO, Origin.ARAI, minutesToOrigin = 1),
    AKASHI("山陽明石", StationId.AKASHI, Origin.AKASHI),
    /** 三宮からは地下鉄（谷上）か阪神・阪急（新開地）か分からないので、どこからでもモード（位置と時刻で両方起こす） */
    SANNOMIYA("三宮", StationId.SANNOMIYA, null),
}

/** 山陽電車（荒井発・山陽明石発）の1本 */
data class SanyoTrain(
    val dep: ServiceTime,
    val type: TrainType,
    val dest: String,
    /** 新開地着。途中で乗り換えが必要な列車は、乗り換え後の新開地着 */
    val shinkaichiArr: ServiceTime?,
    /** 途中で乗り換える駅（例: 山陽明石）。直通なら null */
    val transferAt: String?,
    /** 乗り換え駅の着・発時刻 */
    val transferArr: ServiceTime? = null,
    val transferDep: ServiceTime? = null,
    /** 乗り換え先の列車の種別・行先（乗り換えがあるとき） */
    val transferTrainType: TrainType? = null,
    val transferTrainDest: String? = null,
    /** 乗り換えの説明（例: 東二見 22:48着 → 22:53発 直通特急 大阪梅田行きに乗り換え） */
    val transferNote: String? = null,
    /**
     * 荒井発の普通を東二見で直通特急などに乗り換える経路（元の普通は新開地まで行くが、乗り換えた方が早い）。
     * 荒井には夕方しか直通特急が止まらないので、それ以外は普通で東二見まで行って乗り換えるのが早い。
     * 元の普通とは別の1本として一覧に入れる（タブ「荒井（東二見乗換）」）
     */
    val viaFutami: Boolean = false,
) {
    /** 新開地に着く列車（乗り換えがあれば乗り換え後の列車）の種別 */
    val arrivingType: TrainType get() = transferTrainType ?: type

    /** 新開地に着く列車の行先 */
    val arrivingDest: String get() = transferTrainDest ?: dest

    /** 乗り過ごすと梅田（阪神）まで行ってしまうか */
    val goesToUmeda: Boolean
        get() = arrivingType == TrainType.DIRECT_LIMITED || arrivingDest.contains("梅田")

    /** 普通だけで新開地まで行けるか */
    val isLocalOnly: Boolean get() = type.isLocal && (transferTrainType?.isLocal ?: true)
}

/** 神戸電鉄（新開地発）の1本 */
data class ShintetsuTrain(
    val dep: ServiceTime,
    val type: TrainType,
    val dest: String,
    /** 北鈴蘭台着。北鈴蘭台に行かない列車（粟生線・鈴蘭台止まり）は null */
    val kitaSuzurandaiArr: ServiceTime?,
    /** 鈴蘭台で三田行きに乗り換えが必要か */
    val transferAtSuzurandai: Boolean,
    val note: String?,
    /** 鈴蘭台着（鈴蘭台止まりの列車だけ入れている） */
    val suzurandaiArr: ServiceTime? = null,
) {
    val reachesKitaSuzurandai: Boolean get() = kitaSuzurandaiArr != null

    /** 鈴蘭台止まり（終電後の最終手段。鈴蘭台からタクシー） */
    val endsAtSuzurandai: Boolean get() = kitaSuzurandaiArr == null && suzurandaiArr != null

    /** 最後に降りる駅への到着（北鈴蘭台、鈴蘭台止まりなら鈴蘭台） */
    val finalArr: ServiceTime? get() = kitaSuzurandaiArr ?: suzurandaiArr
}

data class UpTrain(val dep: ServiceTime, val dest: String)

/** 平日の帰り道の時刻表（21時以降〜終電） */
data class Timetable(
    val transferMinutesAtShinkaichi: Int,
    /** 山陽の時刻表が空のときに使う、荒井→新開地の所要分 */
    val sanyoDefaultRunMinutes: Int?,
    /** 荒井発 */
    val sanyo: List<SanyoTrain>,
    val shintetsu: List<ShintetsuTrain>,
    val kitaSuzurandaiUp: List<UpTrain>,
    val shintetsuRevision: String?,
    /** 駅の位置の初期値（アプリで「今いる場所を登録」すると上書きされる） */
    val stations: Map<StationId, LatLon> = emptyMap(),
    /** 山陽明石発 */
    val sanyoAkashi: List<SanyoTrain> = emptyList(),
    /** 時刻表を取得した日（"2026-11-09"）。新しい時刻表かどうかの比較に使う */
    val retrievedAt: String? = null,
) {
    fun sanyoFrom(origin: Origin): List<SanyoTrain> = when (origin) {
        Origin.ARAI -> sanyo
        Origin.AKASHI -> sanyoAkashi
    }

    /**
     * 駅の位置を [other] で補う（この時刻表に無い駅は [other] のものを使う）。
     * ダウンロードした時刻表が古く、あとから追加した駅（三宮・谷上など）を持っていなくても判定できるようにする。
     * 2026-11-19 に「どこからでもモード」が鳴らなかった原因：週1回ダウンロードした時刻表に三宮の位置が無く、
     * 同梱の時刻表より優先されていた
     */
    fun withStationsFrom(other: Timetable): Timetable = copy(stations = other.stations + stations)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): Timetable = json.decodeFromString<TimetableJson>(text).toModel()
    }
}

// ---- JSON の形（data/timetable.json）----

@Serializable
private data class TimetableJson(
    val meta: MetaJson? = null,
    val transferMinutesAtShinkaichi: Int = 3,
    val sanyoDefaultRunMinutes: Int? = null,
    val stations: Map<String, StationJson> = emptyMap(),
    val sanyo: WeekdayOnly<SanyoJson> = WeekdayOnly(),
    val sanyoAkashi: WeekdayOnly<SanyoJson> = WeekdayOnly(),
    val shintetsu: WeekdayOnly<ShintetsuJson> = WeekdayOnly(),
    val kitaSuzurandaiUp: WeekdayOnly<UpJson> = WeekdayOnly(),
) {
    fun toModel() = Timetable(
        transferMinutesAtShinkaichi = transferMinutesAtShinkaichi,
        sanyoDefaultRunMinutes = sanyoDefaultRunMinutes,
        // 東二見で乗り換える版は、元の普通の次に並べる（同じ発車時刻）
        sanyo = (sanyo.weekday.map { it.toModel() } + sanyo.weekday.mapNotNull { it.toFutamiModel() }).sortedBy { it.dep },
        sanyoAkashi = sanyoAkashi.weekday.map { it.toModel() }.sortedBy { it.dep },
        shintetsu = shintetsu.weekday.map { it.toModel() }.sortedBy { it.dep },
        kitaSuzurandaiUp = kitaSuzurandaiUp.weekday.map { UpTrain(ServiceTime.parse(it.dep), it.dest) }.sortedBy { it.dep },
        shintetsuRevision = meta?.shintetsuRevision,
        retrievedAt = listOfNotNull(meta?.sanyoRetrievedAt, meta?.shintetsuRetrievedAt).maxOrNull(),
        stations = stations.mapNotNull { (key, v) ->
            StationId.entries.firstOrNull { it.name == key }?.let { it to LatLon(v.lat, v.lon) }
        }.toMap(),
    )
}

@Serializable
private data class StationJson(val name: String? = null, val lat: Double, val lon: Double)

@Serializable
private data class MetaJson(
    val shintetsuRevision: String? = null,
    val sanyoRetrievedAt: String? = null,
    val shintetsuRetrievedAt: String? = null,
)

/** JSON では "weekday" の下に並べる（平日専用） */
@Serializable
private data class WeekdayOnly<T>(val weekday: List<T> = emptyList())

@Serializable
private data class SanyoJson(
    val dep: String,
    val type: String,
    val dest: String,
    val shinkaichi: String? = null,
    val transferAt: String? = null,
    val transferArr: String? = null,
    val transferDep: String? = null,
    val transferTrainType: String? = null,
    val transferTrainDest: String? = null,
    val transferNote: String? = null,
    // 東二見で特急系に乗り換えると早く着くとき（tools/update_timetable.py の add_futami_transfer）
    val futamiArr: String? = null,
    val futamiDep: String? = null,
    val futamiTrainType: String? = null,
    val futamiTrainDest: String? = null,
    val futamiShinkaichi: String? = null,
) {
    /** 東二見で乗り換える版の1本（無ければ null） */
    fun toFutamiModel(): SanyoTrain? {
        val arr = futamiArr ?: return null
        val depAt = futamiDep ?: return null
        val sk = futamiShinkaichi ?: return null
        val t2 = futamiTrainType ?: return null
        val d2 = futamiTrainDest ?: return null
        return SanyoTrain(
            dep = ServiceTime.parse(dep),
            type = TrainType.fromLabel(type),
            dest = dest,
            shinkaichiArr = ServiceTime.parse(sk),
            transferAt = "東二見",
            transferArr = ServiceTime.parse(arr),
            transferDep = ServiceTime.parse(depAt),
            transferTrainType = TrainType.fromLabel(t2),
            transferTrainDest = d2,
            transferNote = "東二見 ${arr}着 → ${depAt}発 $t2 ${d2}行きに乗り換え",
            viaFutami = true,
        )
    }

    fun toModel() = SanyoTrain(
        dep = ServiceTime.parse(dep),
        type = TrainType.fromLabel(type),
        dest = dest,
        shinkaichiArr = shinkaichi?.let(ServiceTime::parse),
        transferAt = transferAt,
        transferArr = transferArr?.let(ServiceTime::parse),
        transferDep = transferDep?.let(ServiceTime::parse),
        transferTrainType = transferTrainType?.let(TrainType::fromLabel),
        transferTrainDest = transferTrainDest,
        transferNote = transferNote,
    )
}

@Serializable
private data class ShintetsuJson(
    val dep: String,
    val type: String,
    val dest: String,
    @SerialName("kitaSuzurandai") val kitaSuzurandai: String? = null,
    val transferAtSuzurandai: Boolean = false,
    val note: String? = null,
    val suzurandai: String? = null,
) {
    fun toModel() = ShintetsuTrain(
        dep = ServiceTime.parse(dep),
        type = TrainType.fromLabel(type),
        dest = dest,
        kitaSuzurandaiArr = kitaSuzurandai?.let(ServiceTime::parse),
        transferAtSuzurandai = transferAtSuzurandai,
        note = note,
        suzurandaiArr = suzurandai?.let(ServiceTime::parse),
    )
}

@Serializable
private data class UpJson(val dep: String, val dest: String)
