package norikae.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import norikae.core.AutoStartPlace
import norikae.core.DrinkingModeRule
import norikae.core.LatLon
import norikae.core.Motion
import norikae.core.StationId
import norikae.core.toService
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 待機（自動開始の準備）。平日21時以降に、乗る駅（荒井・伊保・山陽明石・三宮）の近くにいたら、
 * アプリ自身が位置を取り続け、駅から離れて電車の速さで動き出したら「乗った」とみなしてアラームを自動で入れる。
 *
 * 以前の自動開始（駅の範囲を出て15分以内に OS の「乗り物」判定が来たら）は OS の判定が遅れると動かなかった
 * （2026-12-09：明石を出てから「乗り物」が来るまで31分）。待機では位置の動きで判断するので、OS の判定に頼らない。
 *
 * 待機に入るきっかけ：21時の時点で駅の近くにいる（毎日21時の予約）／21時以降に駅の500mに入った（ジオフェンス）／
 * 21時以降にアプリを開いた。終わるのは：乗車を自動開始した／駅から電車以外で離れた／2時間たった／深夜1時半／ユーザーが止めた。
 */
object Standby {
    /** この距離以内なら「駅の近く」（待機に入る） */
    const val NEAR_M = 500.0
    /** 駅からこれだけ離れたら「駅を出た」 */
    const val LEFT_M = 300.0
    /** 駅からこれだけ離れていて、かつ速さが [TRAIN_SPEED_MPS] 以上なら「電車に乗った」 */
    const val BOARDED_M = 600.0
    /** 電車とみなす速さ（m/s）。約30km/h */
    const val TRAIN_SPEED_MPS = 8.0
    /** 駅からこれだけ離れたのに電車の速さが出ない → 歩いて帰ったなど。待機をやめる */
    const val GAVE_UP_M = 1500.0
    /** 待機の最長時間（分） */
    const val MAX_MINUTES = 120
    /** この時刻（営業日基準の分。25:30 = 深夜1時半）を過ぎたら待機しない */
    const val END_MINUTES = 25 * 60 + 30
    const val ACTION_STOP = "norikae.app.STANDBY_STOP"
    const val ACTION_DAILY = "norikae.app.STANDBY_DAILY"
    const val EXTRA_PLACE = "place"
    const val NOTIFICATION_ID = 12

    fun isActive(ctx: Context) = Store.standbyPlace(ctx) != null

    /** 今、待機を始めてよいか（平日・21時以降・深夜1時半前・乗車中でない） */
    fun allowedNow(ctx: Context): Boolean {
        val (date, time) = TripController.now()
        if (Store.isAutoStartPaused(ctx, date)) return false
        if (!Store.testIgnoreTime(ctx)) {
            if (!Store.isServiceDay(ctx, date)) return false
            if (!DrinkingModeRule().isDrinkingTime(time) || time.minutes >= END_MINUTES) return false
        }
        return !TripController.isActive(ctx) && !FreeController.isActive(ctx)
    }

    /** 位置 [here] に一番近い乗る駅（[NEAR_M] 以内）。無ければ null */
    fun placeNear(ctx: Context, here: LatLon): AutoStartPlace? {
        val stations = Store.stations(ctx)
        return AutoStartPlace.entries
            .mapNotNull { p -> stations[p.station]?.let { p to it.distanceTo(here) } }
            .filter { it.second <= NEAR_M }
            .minByOrNull { it.second }?.first
    }

    /**
     * 今の位置を1回取って、駅の近くなら待機を始める。[how] はログ用。
     * 位置の「常に許可」が無いと裏からは取れない（その場合は何もしない）
     */
    @SuppressLint("MissingPermission")
    fun checkAndStart(ctx: Context, how: String) {
        if (!allowedNow(ctx) || isActive(ctx)) return
        if (!Sensing.has(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) return
        val fused = LocationServices.getFusedLocationProviderClient(ctx)
        fused.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, CancellationTokenSource().token)
            .addOnSuccessListener { loc ->
                if (loc == null) {
                    TripLog.add(ctx, TripLog.Category.AUTO, "待機の確認（$how）：位置が取れなかった")
                    return@addOnSuccessListener
                }
                val here = LatLon(loc.latitude, loc.longitude)
                val place = placeNear(ctx, here)
                if (place == null) {
                    TripLog.add(ctx, TripLog.Category.AUTO, "待機の確認（$how）：乗る駅の近く（500m）ではない（%.5f, %.5f）".format(here.lat, here.lon))
                    return@addOnSuccessListener
                }
                start(ctx, place, how)
            }
            .addOnFailureListener { TripLog.add(ctx, TripLog.Category.AUTO, "待機の確認（$how）：位置の取得に失敗 ${it.javaClass.simpleName}") }
    }

    fun start(ctx: Context, place: AutoStartPlace, how: String) {
        if (!allowedNow(ctx)) return
        if (isActive(ctx)) return
        Store.saveStandby(ctx, place, System.currentTimeMillis())
        TripLog.add(ctx, TripLog.Category.AUTO, "待機を開始（$how）：${place.label}駅の近く。電車の速さで離れたら自動でアラームを入れる")
        val intent = Intent(ctx, StandbyService::class.java).putExtra(EXTRA_PLACE, place.name)
        runCatching { ContextCompat.startForegroundService(ctx, intent) }
            .onFailure {
                Store.saveStandby(ctx, null, 0)
                TripLog.add(ctx, TripLog.Category.SYSTEM, "待機の常駐処理を開始できなかった：${it.javaClass.simpleName}")
            }
    }

    fun stop(ctx: Context, reason: String) {
        if (Store.standbyPlace(ctx) != null) TripLog.add(ctx, TripLog.Category.AUTO, "待機を終了：$reason")
        Store.saveStandby(ctx, null, 0)
        ctx.stopService(Intent(ctx, StandbyService::class.java))
    }

    /**
     * ユーザーが「やめる」「中止」を押した：今夜（この営業日）は自動開始（待機・乗り物検知）をしない。
     * 2026-12-18：三宮で「やめる」を押したのに、ジオフェンスで待機が再開し、自動開始が3回続いた対策。
     * トップ画面の「再開」か、営業日が変わると戻る
     */
    fun pauseTonight(ctx: Context, reason: String) {
        val (date, _) = TripController.now()
        if (!Store.isAutoStartPaused(ctx, date)) {
            TripLog.add(ctx, TripLog.Category.AUTO, "今夜の自動開始はお休み（$reason）。トップ画面の「再開」で戻せる")
        }
        Store.setAutoStartPaused(ctx, date, true)
        stop(ctx, reason)
    }

    fun resumeTonight(ctx: Context) {
        val (date, _) = TripController.now()
        Store.setAutoStartPaused(ctx, date, false)
        TripLog.add(ctx, TripLog.Category.AUTO, "今夜の自動開始を再開した")
    }

    /**
     * 位置が使えるか：取ってから [maxAgeMs] 以内で、精度が [maxAccuracyM] 以内。
     * 2026-12-18：三宮の地下で新しい位置が取れず、前日の位置（同じ座標）が届いて誤って鳴らした対策
     */
    fun isUsable(loc: android.location.Location, maxAgeMs: Long = 90_000L, maxAccuracyM: Float = 500f): Boolean {
        val ageMs = (android.os.SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
        if (ageMs > maxAgeMs) return false
        return !(loc.hasAccuracy() && loc.accuracy > maxAccuracyM)
    }

    /** 毎日21時（平日）に「駅の近くにいるか」を確認する予約 */
    fun scheduleDaily(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) return
        var next = LocalDate.now().atTime(21, 0)
        if (!next.isAfter(LocalDateTime.now())) next = next.plusDays(1)
        val at = next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val show = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), dailyIntent(ctx))
    }

    private fun dailyIntent(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 400, Intent(ctx, StandbyReceiver::class.java).setAction(ACTION_DAILY),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun notification(ctx: Context, place: AutoStartPlace, text: String): Notification {
        Notifier.ensureChannel(ctx)
        val stop = PendingIntent.getBroadcast(
            ctx, 401, Intent(ctx, StandbyReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(ctx, Notifier.CHANNEL_INFO)
            .setSmallIcon(R.drawable.ic_stat_norikae)
            .setContentTitle("待機中：${place.label}駅の近く")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(0, "待機をやめる", stop)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }
}

/** 毎日21時の確認と、通知の「待機をやめる」 */
class StandbyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Standby.ACTION_DAILY -> {
                Standby.checkAndStart(context, "21時の確認")
                Standby.scheduleDaily(context)
            }
            Standby.ACTION_STOP -> Standby.pauseTonight(context, "通知の「待機をやめる」を押した")
        }
    }
}

/**
 * 待機中の常駐処理。位置を取り続け、駅から離れて電車の速さで動いたら自動開始する。
 */
class StandbyService : Service() {
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var place: AutoStartPlace? = null
    private var station: LatLon? = null
    private var leftAt: Long? = null
    private var leftDistToShinkaichi: Double? = null
    private var lastFix: Pair<LatLon, Long>? = null
    private var lastLogMs = 0L

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            if (!Standby.isUsable(loc)) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastStaleLogMs >= 120_000) {
                    lastStaleLogMs = nowMs
                    val ageS = (android.os.SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000_000L
                    TripLog.add(this@StandbyService, TripLog.Category.PLACE, "待機中：古い位置（${ageS}秒前・精度${loc.accuracy.toInt()}m）は使わない")
                }
                return
            }
            onFix(LatLon(loc.latitude, loc.longitude), if (loc.hasSpeed()) loc.speed.toDouble() else null, System.currentTimeMillis())
        }
    }
    private var lastStaleLogMs = 0L
    /** 電車の速さが続いた回数（1回だけなら位置の飛びかもしれないので、2回続いたら乗ったとみなす） */
    private var fastCount = 0

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val p = intent?.getStringExtra(Standby.EXTRA_PLACE)?.let { n -> AutoStartPlace.entries.firstOrNull { it.name == n } }
            ?: Store.standbyPlace(this)
        if (p == null) { stopSelf(); return START_NOT_STICKY }
        place = p
        station = Store.stations(this)[p.station]
        val started = runCatching {
            ServiceCompat.startForeground(
                this, Standby.NOTIFICATION_ID,
                Standby.notification(this, p, "電車に乗ったら自動でアラームを入れます（位置を見ています）"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
        }
        if (started.isFailure) {
            TripLog.add(this, TripLog.Category.SYSTEM, "待機の位置取得を開始できなかった：${started.exceptionOrNull()?.javaClass?.simpleName}")
            Store.saveStandby(this, null, 0)
            stopSelf()
            return START_NOT_STICKY
        }
        if (Sensing.has(this, Manifest.permission.ACCESS_FINE_LOCATION)) {
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 20_000L)
                .setMinUpdateIntervalMillis(10_000L)
                .build()
            fused.removeLocationUpdates(callback)
            fused.requestLocationUpdates(request, callback, Looper.getMainLooper())
        }
        return START_STICKY
    }

    /** OS の「乗り物」判定が来た（MotionReceiver から）。駅を出ていれば乗ったとみなす */
    fun onMotion(motion: Motion) {
        if (motion != Motion.IN_VEHICLE) return
        val fix = lastFix ?: return
        val st = station ?: return
        if (fix.first.distanceTo(st) >= Standby.LEFT_M) board("乗り物の判定＋駅から${fix.first.distanceTo(st).toInt()}m")
    }

    private fun onFix(here: LatLon, speedFromOs: Double?, nowMs: Long) {
        val p = place ?: return
        val st = station ?: return
        // 待機の期限
        val startedAt = Store.standbyStartedAt(this)
        val (_, time) = TripController.now()
        if (nowMs - startedAt > Standby.MAX_MINUTES * 60_000L || time.minutes >= Standby.END_MINUTES) {
            Standby.stop(this, "時間切れ（${Standby.MAX_MINUTES}分または深夜1時半）")
            return
        }
        val d = here.distanceTo(st)
        val prev = lastFix
        val speed = speedFromOs ?: prev?.let { (pl, pt) -> if (nowMs > pt) here.distanceTo(pl) / ((nowMs - pt) / 1000.0) else null }
        lastFix = here to nowMs
        if (nowMs - lastLogMs >= 120_000) {
            lastLogMs = nowMs
            TripLog.add(this, TripLog.Category.PLACE, "待機中：${p.label}駅まで約${d.toInt()}m" + (speed?.let { "、速さ %.0fkm/h".format(it * 3.6) } ?: ""))
        }
        if (d < Standby.LEFT_M) {
            // まだ駅の中。出た記録を消す（ホームで待っているうちに出入りしても構わない）
            leftAt = null
            leftDistToShinkaichi = null
            return
        }
        if (leftAt == null) {
            leftAt = nowMs
            leftDistToShinkaichi = Store.stations(this)[StationId.SHINKAICHI]?.distanceTo(here)
        }
        // 電車の速さで駅から離れた → 乗った（位置の飛びを避けるため、2回続いたとき。2026-12-18 に 113km/h の飛びで誤判定）
        val fast = d >= Standby.BOARDED_M && speed != null && speed >= Standby.TRAIN_SPEED_MPS
        fastCount = if (fast) fastCount + 1 else 0
        if (fast && fastCount >= 2) {
            // 荒井・伊保・明石は新開地へ向かう向き（東）か確かめる。逆向き（姫路方面）や横（タクシー）なら始めない
            if (p.origin != null) {
                val shin = Store.stations(this)[StationId.SHINKAICHI]
                val before = leftDistToShinkaichi
                if (shin != null && before != null) {
                    val now = here.distanceTo(shin)
                    if (before - now < d * 0.5) {
                        Standby.stop(this, "電車の速さだが新開地に近づいていない（反対方向か電車以外）。自動開始しない")
                        return
                    }
                }
            }
            board("駅から${d.toInt()}m・速さ%.0fkm/h が2回続いた".format(speed!! * 3.6))
            return
        }
        if (d >= Standby.GAVE_UP_M) {
            Standby.stop(this, "駅から${d.toInt()}m 離れたが電車の速さが出ない（歩き・タクシーなど）")
        }
    }

    private fun board(why: String) {
        val p = place ?: return
        val (date, time) = TripController.now()
        // 駅を出た時刻＝乗った時刻（分）。分からなければ今
        val boardedAt = leftAt?.let { ms ->
            java.time.Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDateTime().toService().second
        } ?: time
        TripLog.add(this, TripLog.Category.AUTO, "待機：${p.label}駅で電車に乗ったとみなす（$why、乗った時刻 $boardedAt）")
        Store.saveStandby(this, null, 0)
        val origin = p.origin
        if (origin == null) {
            FreeController.start(
                this, via = null, how = "自動開始・三宮で乗車（待機）", fromForeground = false,
                onBoardAt = p.station, departedAt = boardedAt,
            )
        } else {
            Store.saveLeftOrigin(this, date, p, boardedAt)
            val ok = TripController.startFromBoardingNow(
                this, origin, fromForeground = false,
                boardedAt = boardedAt + p.minutesToOrigin, how = "自動開始・${p.label}で乗車（待機）",
            )
            if (!ok) Notifier.info(this, "電車に乗ったようですが、経路を決められません（終電後など）")
        }
        stopSelf()
    }

    override fun onDestroy() {
        fused.removeLocationUpdates(callback)
        instance = null
        super.onDestroy()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        @Volatile var instance: StandbyService? = null
            private set
    }
}
