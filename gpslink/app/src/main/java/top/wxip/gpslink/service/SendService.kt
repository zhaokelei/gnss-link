package top.wxip.gpslink.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import top.wxip.gpslink.MainActivity
import top.wxip.gpslink.R
import top.wxip.gpslink.core.FrameKeepAlive
import top.wxip.gpslink.core.LinkBus
import top.wxip.gpslink.core.LinkReady
import top.wxip.gpslink.core.LocationFrame
import top.wxip.gpslink.core.NetInfo
import top.wxip.gpslink.core.Nmea
import top.wxip.gpslink.core.NmeaServer
import top.wxip.gpslink.core.Prefs
import top.wxip.gpslink.core.Protocol
import top.wxip.gpslink.core.Role
import top.wxip.gpslink.core.SatInfo
import top.wxip.gpslink.core.SatWire
import top.wxip.gpslink.core.SatelliteMonitor
import top.wxip.gpslink.core.TelemetryLog
import top.wxip.gpslink.mock.ShizukuHelper
import top.wxip.gpslink.mock.ShizukuOps
import top.wxip.gpslink.transport.BleClient
import top.wxip.gpslink.transport.BtSender
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.concurrent.thread
import java.net.SocketTimeoutException

/**
 * 发送端（手机 A）：读取本机 GPS，通过 UDP 发给接收端。
 *
 * 为什么必须是前台服务：Android 8 以后后台进程随时会被冻结，
 * 参考项目把逻辑写在 Activity 里，息屏 1~2 分钟位置就停了。
 */
class SendService : Service(), LocationListener {

    companion object {
        private const val TAG = "SendService"
        private const val CHANNEL_ID = "gpslink_send"
        private const val NOTIF_ID = 1001

        const val ACTION_START = "top.wxip.gpslink.action.START_SEND"
        const val ACTION_STOP = "top.wxip.gpslink.action.STOP_SEND"
        const val ACTION_SET_RATE = "top.wxip.gpslink.action.SET_RATE"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_SID = "sid"
        const val EXTRA_INTERVAL = "interval"
        const val EXTRA_USE_BT = "use_bt"
        const val EXTRA_LINK = "link"
        const val EXTRA_MAC = "mac"

        /** 本机自测：接收端与发送端在同一台手机上，发送端不绑固定发现端口 */
        const val EXTRA_LOCAL_LOOP = "local_loop"

        /**
         * @param localLoop 本机自测模式。为 true 时发送端改用随机端口，
         *        把 7007 让给同机的接收端；默认 false，原有调用处行为不变。
         */
        fun start(
            ctx: Context,
            host: String,
            port: Int,
            sid: String,
            intervalMs: Int,
            link: String,
            btMac: String,
            localLoop: Boolean = false
        ) {
            val i = Intent(ctx, SendService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_HOST, host)
                putExtra(EXTRA_PORT, port)
                putExtra(EXTRA_SID, sid)
                putExtra(EXTRA_INTERVAL, intervalMs)
                putExtra(EXTRA_LINK, link)
                putExtra(EXTRA_USE_BT, link == "rfcomm")
                putExtra(EXTRA_MAC, btMac)
                putExtra(EXTRA_LOCAL_LOOP, localLoop)
            }
            ContextCompat.startForegroundService(ctx, i)
        }

        /** 运行中调整采样频率，不用重启服务（重启会丢掉已配对的接收端） */
        fun setInterval(ctx: Context, intervalMs: Int) {
            val i = Intent(ctx, SendService::class.java).apply {
                action = ACTION_SET_RATE
                putExtra(EXTRA_INTERVAL, intervalMs)
            }
            try {
                ctx.startService(i)
            } catch (_: Throwable) {
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, SendService::class.java))
        }
    }

    private val main = Handler(Looper.getMainLooper())

    private lateinit var lm: LocationManager

    private var sendThread: HandlerThread? = null
    private var sendHandler: Handler? = null
    private var rxThread: Thread? = null

    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    private var running = false

    /** 手动指定的接收端 IP；为空则走局域网广播自动发现 */
    private var manualHost: String = ""

    /** 本机自测模式：接收端就在同一进程/同一台手机上，7007 已被占用 */
    private var localLoop = false

    /**
     * 一旦发现过接收端就记住它，不再因为丢几个包就清空。
     * 之前"收不到 ACK 就清 peer → 重新广播 → 又只发 10 秒"的死循环就是这里造成的。
     */
    @Volatile
    private var peer: InetAddress? = null

    /** 最近一次听到对方（HERE / ACK / BEAT）的时间 */
    @Volatile
    private var peerSeenAt = 0L

    /** 详细诊断日志节流：两秒一条 */
    private var lastVerboseAt = 0L

    private var peerPort: Int = Protocol.DEFAULT_PORT
    private var sid: String = "8888"

    private var seq = 0L
    private var sentInWindow = 0
    private var txCount = 0L
    private var rxCount = 0L
    private var lastLoggedError = ""
    private var warnedNoReply = false
    private var lastGpsFixAt = 0L
    private var lastNotifAt = 0L

    /** 最近一次发出的定位帧原文与时间，心跳触发时用来补发 */
    @Volatile
    private var lastLocPayload: ByteArray? = null

    @Volatile
    private var lastLocSentAt = 0L

    /** 最近一次采集到的真实定位帧与采集时刻（单调时钟）：源停更时做保活重发的基准 */
    @Volatile
    private var lastLocFrame: LocationFrame? = null
    @Volatile
    private var lastLocFrameAtElapsed = 0L

    /** 最近一次收到系统定位回调的单调时刻：用来判断定位源是否停更 */
    @Volatile
    private var lastLocCallbackAt = 0L

    /** 最近一次发出定位帧（真实回调或保活重发）的单调时刻 */
    @Volatile
    private var lastLocSentElapsed = 0L

    /** 上一次定位的采集时刻，用来判断 GPS 是否出了新点 */
    private var lastFixTimeMs = 0L

    /** 采样间隔（毫秒）：1000=1Hz / 500=2Hz / 200=5Hz / 100=10Hz */
    private var sampleIntervalMs = Protocol.DEFAULT_INTERVAL_MS

    /** 传输方式：true=蓝牙 RFCOMM，false=局域网 UDP */
    /** 链路：udp / rfcomm / ble（ble = 主动连 iOS 接收端） */
    private var link = "udp"
    private var useBt = false
    private var btMac = ""
    private var bt: BtSender? = null
    private var ble: BleClient? = null

    /** 本机卫星状态，每 2 秒同步给接收端 */
    private var satMonitor: SatelliteMonitor? = null

    @Volatile
    private var latestSats: List<SatInfo> = emptyList()
    private var lastSatSentAt = 0L

    private var wakeLock: PowerManager.WakeLock? = null

    /** NMEA over TCP 输出，null 表示未开启 */
    private var nmea: NmeaServer? = null
    private var nmeaEnabled = false
    private var nmeaPort = Protocol.DEFAULT_NMEA_PORT

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_SET_RATE) {
            sampleIntervalMs = intent.getIntExtra(EXTRA_INTERVAL, Protocol.DEFAULT_INTERVAL_MS)
                .coerceIn(100, 5000)
            Prefs.saveInterval(this, sampleIntervalMs)
            if (running) {
                reRegisterLocation()
                LinkBus.log("采样频率调整为 ${1000 / sampleIntervalMs} Hz")
            } else {
                stopSelf()
            }
            return START_STICKY
        }

        if (intent != null && intent.action == ACTION_START) {
            manualHost = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
            peerPort = intent.getIntExtra(EXTRA_PORT, Protocol.DEFAULT_PORT)
            sid = intent.getStringExtra(EXTRA_SID) ?: "8888"
            sampleIntervalMs = intent.getIntExtra(EXTRA_INTERVAL, Protocol.DEFAULT_INTERVAL_MS)
                .coerceIn(100, 5000)
            link = intent.getStringExtra(EXTRA_LINK)
                ?: if (intent.getBooleanExtra(EXTRA_USE_BT, false)) "rfcomm" else "udp"
            useBt = link != "udp"
            btMac = intent.getStringExtra(EXTRA_MAC).orEmpty()
            localLoop = intent.getBooleanExtra(EXTRA_LOCAL_LOOP, false)
            Prefs.saveSend(this, manualHost, peerPort, sid, sampleIntervalMs)
        } else {
            // 被系统回收后重启，intent 为 null，从偏好里恢复
            val cfg = Prefs.loadSend(this)
            manualHost = cfg.host
            peerPort = cfg.port
            sid = cfg.sid
            sampleIntervalMs = cfg.intervalMs
            link = Prefs.loadLink(this)
            useBt = link != "udp"
            btMac = Prefs.loadBtMac(this)
        }

        // 缺定位权限时 startForeground(location 类型) 在 Android 14 会直接抛 SecurityException；
        // 这里统一拦截，只记录日志并安静退出，不让服务崩溃
        if (!guardLocation()) return START_NOT_STICKY
        if (!startAsForeground()) return START_NOT_STICKY
        if (!running) start()
        return START_STICKY
    }

    /** 定位权限保护：缺权限时不启动前台服务、不订阅定位 */
    private fun guardLocation(): Boolean {
        val ok = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!ok) {
            LinkBus.log("缺少定位权限，发送端未启动：请先授予定位权限")
            LinkBus.update { it.copy(running = false, role = Role.NONE) }
            stopSelf()
        }
        return ok
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 从最近任务里划掉时，部分 ROM 会顺手把服务也杀掉。这里只记录，不主动停止。
        LinkBus.log("任务被移除，服务继续运行")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 保活

    /**
     * 前台服务只能保证进程不被冻结，挡不住系统进入挂起。
     * 息屏后 CPU 一睡，定位回调和发送线程都会停摆，所以必须自己持一个 partial wake lock。
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gpslink:send").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            LinkBus.log("获取唤醒锁失败：${t.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    // ---------------------------------------------------------------- 生命周期

    private fun startAsForeground(): Boolean {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else 0
        return try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification("正在共享定位"), type
            )
            true
        } catch (t: Throwable) {
            LinkBus.log("前台服务启动失败：${t.message ?: t.javaClass.simpleName}")
            LinkBus.update { it.copy(running = false, role = Role.NONE) }
            try { stopSelf() } catch (_: Throwable) { }
            false
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "定位共享（发送端）", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 GPS 采集与数据发送"
                setShowBadge(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle("GNSS Link · 发送端")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (t: Throwable) {
            Log.w(TAG, "notify failed", t)
        }
    }

    // ---------------------------------------------------------------- 启动/停止

    private fun start() {
        running = true
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        acquireWakeLock()
        applyShizukuBoostOnStart()

        // NMEA over TCP：给车机导航/上位机留一条不依赖模拟位置授权的通路
        nmeaEnabled = Prefs.loadNmeaEnabled(this)
        nmeaPort = Prefs.loadNmeaPort(this)
        if (nmeaEnabled) {
            nmea = NmeaServer(nmeaPort) { LinkBus.log(it) }.also { it.start() }
        }

        // 发送队列统一走后台线程：蓝牙的 write 是阻塞调用，放在主线程会 ANR
        sendThread = HandlerThread("gps-send").also { it.start() }
        sendHandler = Handler(sendThread!!.looper)

        if (link == "ble") {
            // iOS 接收端自己广播、等我们连，所以这里是主动扫描 + 连接
            ble = BleClient(
                context = this,
                onState = { connected, desc ->
                    if (connected) peerSeenAt = System.currentTimeMillis()
                    LinkBus.update { it.copy(peer = desc, online = connected) }
                    LinkBus.log(if (connected) "蓝牙已连接：$desc" else desc)
                },
                onPeerData = { line -> handleIncoming(line) }
            ).also { it.start() }
        } else if (link == "rfcomm") {
            if (btMac.isBlank()) {
                LinkBus.log("还没选蓝牙接收端：请先配对，再在「配对设备」里选一台")
                running = false
                stopSelf()
                return
            }
            bt = BtSender(
                context = this,
                mac = btMac,
                onLine = { line -> handleIncoming(line) },
                onState = { connected, desc ->
                    if (connected) peerSeenAt = System.currentTimeMillis()
                    LinkBus.update { it.copy(peer = desc, online = connected) }
                    LinkBus.log(if (connected) "蓝牙已连接：$desc" else desc)
                }
            ).also { it.start() }
        } else {
            try {
                // 绑定固定发现端口：接收端先启动时靠主动广播 FIND 找人，
                // 随机端口收不到广播，必须有个公认的入口。
                // 被占用（极端情况）就退回随机端口，单向发现仍然可用。
                //
                // 本机自测（localLoop）例外：同一台手机上接收端已经监听了 7007，
                // 这里再去绑就会冲突（后绑的一方失败），所以直接开随机端口——
                // 目标地址固定是 127.0.0.1，不需要靠广播发现。
                val s = if (localLoop) {
                    DatagramSocket()
                } else {
                    try {
                        DatagramSocket(Protocol.DISCOVERY_PORT)
                    } catch (_: Throwable) {
                        DatagramSocket()
                    }
                }
                socket = s.apply {
                    broadcast = true
                    reuseAddress = true
                    soTimeout = 800
                }
            } catch (t: Throwable) {
                LinkBus.log("UDP 初始化失败：${t.message}")
                running = false
                stopSelf()
                return
            }

            rxThread = Thread({ receiveLoop() }, "gps-send-rx").also {
                it.isDaemon = true
                it.start()
            }
        }

        LinkBus.update {
            it.copy(
                running = true,
                role = Role.SENDER,
                peer = "",
                online = false,
                localIp = if (useBt) "" else NetInfo.localIpv4(),
                rxCount = 0,
                txCount = 0
            )
        }
        if (link == "ble") {
            LinkBus.log("发送端启动（蓝牙 BLE）：房间码 $sid，正在搜索接收端")
        } else if (link == "rfcomm") {
            LinkBus.log("发送端启动（蓝牙 RFCOMM）：目标 $btMac，房间码 $sid")
        } else {
            val tail = if (localLoop) "（本机自测：发往 127.0.0.1）" else ""
            LinkBus.log("发送端启动（局域网）：端口 $peerPort，房间码 $sid，本机 ${NetInfo.localIpv4()}$tail")
            LinkBus.log("自动互联：广播 + 网关直探 + 上次接收端单播，等待接收端自动接入…")
        }

        main.post { registerLocation() }
        satMonitor = SatelliteMonitor(this) { list -> latestSats = list }.also { it.start() }
        main.post(ticker)
        if (!useBt) main.postDelayed(discovery, 120)
    }

    /** Shizuku 增强：发送端启动时自动加白名单 / active 分桶 / 关扫描干扰（仅总开关 + 自动增强都开且已授权） */
    private fun applyShizukuBoostOnStart() {
        if (!Prefs.loadShizukuEnabled(this) || !Prefs.loadShizukuBoost(this)) return
        if (!ShizukuHelper.isAvailable() || !ShizukuHelper.hasPermission()) return
        thread {
            try {
                LinkBus.log("Shizuku 自动增强：" + ShizukuOps.applyStartupBoost(this))
            } catch (t: Throwable) {
                LinkBus.log("Shizuku 自动增强异常：${t.message}")
            }
        }
    }

    private fun stopAll() {
        running = false
        releaseWakeLock()
        try {
            if (this::lm.isInitialized) lm.removeUpdates(this)
        } catch (_: Throwable) {
        }
        main.removeCallbacksAndMessages(null)
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
        bt?.stop()
        bt = null
        ble?.stop()
        ble = null
        nmea?.stop()
        nmea = null
        satMonitor?.stop()
        satMonitor = null
        latestSats = emptyList()
        sendThread?.quitSafely()
        sendThread = null
        sendHandler = null
        rxThread = null
        peer = null
        peerSeenAt = 0
        // 清掉坐标，避免停止后界面还挂着上一次的位置，看起来像"还在工作"
        LinkBus.update {
            it.copy(
                running = false, role = Role.NONE, peer = "", online = false,
                rateHz = 0f, rttMs = -1L, lat = 0.0, lon = 0.0, fixCount = 0
            )
        }
        try {
            val scanMsg = ShizukuOps.restoreScans(this)
            if (scanMsg.isNotBlank()) LinkBus.log(scanMsg)
        } catch (_: Throwable) {
        }
        LinkBus.log("发送端已停止")
    }

    @SuppressLint("MissingPermission")
    private fun registerLocation() {
        val providers = buildList {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
        }
        if (providers.isEmpty()) {
            LinkBus.log("系统定位开关未打开，请先开启 GPS")
            return
        }
        for (p in providers) {
            try {
                lm.requestLocationUpdates(p, sampleIntervalMs.toLong(), 0f, this, Looper.getMainLooper())
                LinkBus.log("已订阅定位源：$p @ ${1000 / sampleIntervalMs} Hz")
            } catch (t: Throwable) {
                LinkBus.log("订阅 $p 失败：${t.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun reRegisterLocation() {
        try {
            if (this::lm.isInitialized) lm.removeUpdates(this)
        } catch (_: Throwable) {
        }
        registerLocation()
    }

    // ---------------------------------------------------------------- 定位回调

    override fun onLocationChanged(location: Location) {
        if (!running) return

        // 同时订阅了 gps 和 network，两者各自 1Hz，不去重就会每秒发两帧、
        // 精度来回跳，接收端地图上会看到抖动。GPS 有新鲜数据时直接忽略网络定位。
        val now = System.currentTimeMillis()
        if (location.provider == LocationManager.GPS_PROVIDER) {
            lastGpsFixAt = now
        } else if (now - lastGpsFixAt < 5000) {
            return
        }
        // 走一次有效的定位源回调就打点：源停更保活只看“真的没有回调”，不含被忽略的 network 回调
        lastLocCallbackAt = SystemClock.elapsedRealtime()

        // 定位时刻没变 = 系统重复回调同一旧值：仍按采样周期发送（而不是压到 2 秒一次）。
        // 压到 2 秒会让接收端每 2 秒就闪一次「断链保持」；源是否停更由 srcAgeMs 如实体现，
        // 真正长时间没有回调时再交给保活重发补帧（见 keepAliveResendIfNeeded）。
        val sameFix = location.time > 0 && location.time == lastFixTimeMs
        lastFixTimeMs = location.time
        val minRepeatGap = (sampleIntervalMs * 3L / 4L).coerceAtLeast(400L)
        if (sameFix && System.currentTimeMillis() - lastLocSentAt < minRepeatGap) return

        val frame = LocationFrame.fromLocation(location)
        lastLocFrame = frame
        lastLocFrameAtElapsed = SystemClock.elapsedRealtime()

        // NMEA 输出与 UDP/蓝牙链路相互独立：只要开了就推送，
        // 不要求先配对接收端，车机连上就能拿到语句
        nmea?.publish(Nmea.bytes(frame, latestSats.count { it.usedInFix }))

        LinkBus.update {
            it.copy(
                lat = frame.lat,
                lon = frame.lon,
                accuracy = frame.accuracy,
                altitude = frame.altitude,
                speed = frame.speed,
                bearing = frame.bearing,
                fixAgeMs = frame.srcAgeMs,
                fixCount = it.fixCount + 1
            )
        }

        // 按当前链路类型判断是否已连接：BLE 看 ble?.connected，RFCOMM 看 bt?.connected，UDP 看 peer
        if (!linkReady()) return
        val seqNo = ++seq
        val payload = frame.toJson(sid, seqNo).toString().toByteArray(Charsets.UTF_8)
        lastLocPayload = payload
        lastLocSentAt = System.currentTimeMillis()
        lastLocSentElapsed = SystemClock.elapsedRealtime()
        // 每次定位帧真正发出成功后记一条日志：序号、坐标、精度、速度与去向一目了然
        sendBytes(
            payload,
            okLog = TelemetryLog.sendOk(seqNo, frame.lat, frame.lon, frame.accuracy, frame.speed, currentTargetLabel())
        )
    }

    /**
     * 源定位停更时的保活重发：室内无 GPS（卫星 0/48）只有网络定位或静止时，
     * 系统回调可能数秒才来一次；这里按采样周期重发最近一帧，坐标不变、源点年龄如实累加，
     * 让接收端不会在「运行中 / 断链保持」之间来回闪。正常回调活跃时不会触发。
     */
    private fun keepAliveResendIfNeeded(nowMs: Long) {
        val base = lastLocFrame ?: return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!FrameKeepAlive.shouldResend(nowElapsed, lastLocCallbackAt, lastLocSentElapsed, sampleIntervalMs)) return
        val frame = FrameKeepAlive.rebase(base, nowElapsed - lastLocFrameAtElapsed, nowMs)
        val seqNo = ++seq
        val payload = frame.toJson(sid, seqNo).toString().toByteArray(Charsets.UTF_8)
        lastLocPayload = payload
        lastLocSentAt = nowMs
        lastLocSentElapsed = nowElapsed
        sendBytes(
            payload,
            okLog = TelemetryLog.sendOk(seqNo, frame.lat, frame.lon, frame.accuracy, frame.speed, currentTargetLabel()) + " · 保活重发"
        )
    }

    /** 当前发送链路是否已连接（BLE / RFCOMM / UDP 各自判断，避免 BLE 误用 RFCOMM 的连接状态） */
    private fun linkReady(): Boolean = LinkReady.isReady(
        link = link,
        btConnected = bt?.connected == true,
        bleConnected = ble?.connected == true,
        hasPeer = peer != null
    )

    /** 发送去向的可读标签（用于发送成功日志） */
    private fun currentTargetLabel(): String = when {
        link == "ble" -> "蓝牙 BLE"
        link == "rfcomm" -> "蓝牙 RFCOMM → " + btMac.ifBlank { "已配对设备" }
        else -> "UDP → ${peer?.hostAddress ?: "?"}:$peerPort"
    }

    @Deprecated("Deprecated in API 29, 仍需实现以兼容旧系统")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    override fun onProviderEnabled(provider: String) {
        LinkBus.log("定位源已开启：$provider")
    }

    override fun onProviderDisabled(provider: String) {
        LinkBus.log("定位源已关闭：$provider")
    }

    // ---------------------------------------------------------------- 网络

    /** 收 ACK / HERE / BEAT，用来测 RTT 和探活。UDP 和蓝牙共用。 */
    private fun handleIncoming(text: String, from: InetAddress? = null, fromPort: Int = 0) {
        val o = try {
            JSONObject(text)
        } catch (t: Throwable) {
            return
        }

        when (o.optString("t")) {
            Protocol.T_ACK, Protocol.T_BEAT -> {
                rxCount++
                // 接收端会主动报"心跳到了但定位帧没到"：把最新一帧原样补发一次。
                // 只补发、不重新采样，避免把陈旧坐标伪装成刚采到的定位。
                if (o.optString("t") == Protocol.T_BEAT) resendLastLocIfStale()
                // 回执的源端口就是接收端真正在用的端口。以它为准，
                // 免得两端端口填得不一致时，发的包全打在空气里。
                if (from != null && fromPort > 0) peerPort = fromPort
                if (from != null) adoptPeer(from, peerPort, "")
                else peerSeenAt = System.currentTimeMillis()
                val echo = o.optLong("echo", 0L)
                val rtt = if (echo > 0) {
                    (System.currentTimeMillis() - echo).coerceIn(0, 9999)
                } else -1L
                LinkBus.update {
                    it.copy(
                        peer = from?.hostAddress ?: it.peer,
                        online = true,
                        rxCount = rxCount,
                        rttMs = if (rtt >= 0) rtt else it.rttMs
                    )
                }
            }

            Protocol.T_HERE -> {
                rxCount++
                peerSeenAt = System.currentTimeMillis()
                val addr = from ?: return
                adoptPeer(addr, o.optInt("port", fromPort), o.optString("name"))
            }

            // 接收端主动广播找人：它可能先于发送端启动，或者刚换了端口。
            // 这里直接认下对端并回一条 SEND，让接收端立刻知道往哪发心跳。
            Protocol.T_FIND -> {
                // 接收端房间码与发送端不同时不再静默丢弃：仍回送本机 T_SEND（带发送端房间码），
                // 接收端收到后自动对齐为本端房间码，两端无需手工改码就能自动连上。
                val rxSid = o.optString("sid")
                if (rxSid != sid) {
                    logOnce("接收端房间码不一致（对方 $rxSid / 本机 $sid），已回送本机房间码用于自动对齐")
                }
                val addr = from ?: return
                val port = o.optInt("port", peerPort)
                adoptPeer(addr, port, o.optString("name"))
                sendReply(
                    addr, fromPort,
                    JSONObject().apply {
                        put("v", Protocol.VERSION)
                        put("t", Protocol.T_SEND)
                        put("sid", sid)
                        // 回自己的真实 UDP 端口，接收端据此回心跳
                        put("port", socket?.localPort ?: 0)
                        put("name", Build.MODEL ?: "android")
                    }
                )
            }

            Protocol.T_BYE -> {
                LinkBus.log("接收端拒绝：${o.optString("msg")}")
            }
        }
    }

    /**
     * 记住接收端。端口优先用报文里声明的业务端口，
     * 没有就退回报文源端口；两者都没有才沿用当前值。
     */
    private fun adoptPeer(addr: InetAddress, declaredPort: Int, name: String) {
        val port = declaredPort.takeIf { it in 1024..65535 } ?: peerPort
        val changed = peer?.hostAddress != addr.hostAddress || peerPort != port
        peer = addr
        peerPort = port
        // 认下对端就算"听到了"：否则刚通过 FIND 认下的 peer 会因为 peerSeenAt=0
        // 在下一轮发现里被当成失联立刻清掉。
        peerSeenAt = System.currentTimeMillis()
        LinkBus.update {
            it.copy(peer = addr.hostAddress ?: "", online = true, rxCount = rxCount)
        }
        if (changed) {
            val who = name.ifBlank { "接收端" }
            LinkBus.log("已发现接收端：${addr.hostAddress}:$port（$who）")
            updateNotification("已连接 ${addr.hostAddress}:$port")
        }
        // 记住最近握手的接收端，下次启动优先单播给它；路由器重新分配 IP 时靠广播兜底找回
        (addr.hostAddress ?: "").takeIf { it.isNotBlank() }?.let { rememberReceiver(it) }
        // 刚连上就把当前卫星快照补发一次，接收端卫星页无需等下一个 1 秒周期
        if (!useBt) sendHandler?.post { sendSatsNow() }
    }

    /** 记住最近一次握手成功的接收端 IP，只在变化时落盘 */
    private fun rememberReceiver(host: String) {
        if (host.isBlank()) return
        if (host != Prefs.loadLastReceiver(this)) {
            Prefs.saveLastReceiver(this, host)
            LinkBus.log("已记住接收端地址：$host（下次发送自动重连）")
        }
        Prefs.addRecentHost(this, host)
    }

    /** 发现阶段的单包直回，不走 sendHandler，避免被主发送队列顺序拖住 */
    private fun sendReply(addr: InetAddress, port: Int, body: JSONObject) {
        if (port !in 1024..65535) return
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        try {
            socket?.send(DatagramPacket(bytes, bytes.size, addr, port))
        } catch (_: Throwable) {
        }
    }

    private fun receiveLoop() {
        val s = socket ?: return
        val buf = ByteArray(Protocol.MAX_PACKET)
        while (running) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                handleIncoming(
                    String(pkt.data, 0, pkt.length, Charsets.UTF_8),
                    pkt.address,
                    pkt.port
                )
            } catch (e: SocketTimeoutException) {
                // 正常，用来定期检查循环条件
            } catch (t: Throwable) {
                if (running) {
                    logOnce("接收线程异常：${t.message}")
                    Thread.sleep(200)
                }
            }
        }
    }

    /** 接收端说"定位帧断了"时补发最新一帧；3 秒内刚发过就不重复 */
    private fun resendLastLocIfStale() {
        val payload = lastLocPayload ?: return
        if (System.currentTimeMillis() - lastLocSentAt < 3000) return
        lastLocSentAt = System.currentTimeMillis()
        sendBytes(payload, countRate = false, okLog = "补发成功 OK · 接收端未收到定位帧，已重发最近一帧")
        logOnce("接收端未收到定位帧，已补发最新一帧")
    }

    /**
     * 统一出口：蓝牙走 RFCOMM 写流，局域网走 UDP 单播。两种都放到后台线程。
     * [okLog] 非空时，仅在该包真正发送成功后写入运行日志（供逐帧「发送成功 OK」提示用）。
     */
    private fun sendBytes(payload: ByteArray, countRate: Boolean = true, okLog: String? = null) {
        val h = sendHandler ?: return
        h.post {
            if (link == "ble") {
                if (ble?.write(payload) == true) {
                    if (countRate) sentInWindow++
                    txCount++
                    if (okLog != null) LinkBus.log(okLog)
                }
                return@post
            }
            if (link == "rfcomm") {
                if (bt?.send(payload) == true) {
                    if (countRate) sentInWindow++
                    txCount++
                    if (okLog != null) LinkBus.log(okLog)
                    if (lastLoggedError.startsWith("蓝牙发送失败")) lastLoggedError = ""
                } else {
                    // 旧实现在这里静默失败：界面仍显示已连接、接收端却收不到帧（表现就是发一会就断）
                    logOnce("蓝牙发送失败：链路可能已断开，正在自动重连…")
                }
                return@post
            }

            val target = peer ?: return@post
            try {
                socket?.send(DatagramPacket(payload, payload.size, target, peerPort))
                if (countRate) sentInWindow++
                txCount++
                if (okLog != null) LinkBus.log(okLog)
            } catch (t: Throwable) {
                logOnce("发送失败：${t.message}")
            }
        }
    }

    /** 立即把当前卫星快照发给接收端，供连接建立与每秒同步调用 */
    private fun sendSatsNow() {
        val sats = latestSats
        if (sats.isEmpty()) return
        lastSatSentAt = System.currentTimeMillis()
        sendBytes(
            SatWire.encode(sid, sats).toString().toByteArray(Charsets.UTF_8),
            countRate = false
        )
    }

    /** 每秒统计速率、更新在线状态。注意：这里不再清空 peer。 */
    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val rate = sentInWindow.toFloat()
            sentInWindow = 0

            val online = if (link == "udp") {
                peer != null && System.currentTimeMillis() - peerSeenAt < 6000
            } else {
                linkReady()
            }

            // 卫星快照每 2 秒发一次，不跟定位帧同频 —— 它变化慢，没必要每帧都发
            val nowMs = System.currentTimeMillis()
            val linked = linkReady()
            // 源定位停更保活：已连接时检查是否需要重发最近一帧，避免接收端误判为断链
            if (linked) keepAliveResendIfNeeded(nowMs)
            // 卫星快照每秒同步一次（原来 2 秒，接收端看起来明显滞后）；连上对端瞬间也会立即补发。
            // BLE 带宽有限（每帧要拆多片），优先保证定位帧实时，不做周期卫星同步。
            if (linked && link != "ble" && latestSats.isNotEmpty() && nowMs - lastSatSentAt >= 1000) {
                sendSatsNow()
            }

            if (txCount >= 20 && rxCount == 0L && !warnedNoReply) {
                warnedNoReply = true
                LinkBus.log("已发出 $txCount 个包，但一个回执都没收到")
                if (useBt) {
                    LinkBus.log("→ 接收端可能没有启动，或两端房间码不一致")
                } else {
                    LinkBus.log("→ 检查两台设备是否连同一个 Wi-Fi；路由器是否开了 AP 隔离；端口 $peerPort 是否被占用")
                }
            }

            LinkBus.update {
                it.copy(
                    rateHz = rate,
                    peer = if (useBt) it.peer else (peer?.hostAddress ?: ""),
                    online = online,
                    txCount = txCount,
                    nmeaPort = if (nmeaEnabled) nmea?.actualPort ?: nmeaPort else 0,
                    nmeaClients = nmea?.clientCount ?: 0,
                    satUsed = latestSats.count { sat -> sat.usedInFix },
                    satTotal = latestSats.size
                )
            }

            // 详细诊断日志（限时开启）：每 2 秒落一条发送侧细节
            if (!useBt && Prefs.isVerbose(this@SendService)) {
                val nowV = System.currentTimeMillis()
                if (nowV - lastVerboseAt >= 2000) {
                    lastVerboseAt = nowV
                    LinkBus.log(
                        "详细：发送 %.0f帧/s · 已发 %d 包 · 回执 %d · 对端 %s · 卫星 %d · RTT %dms"
                            .format(
                                java.util.Locale.US, rate, txCount, rxCount,
                                peer?.hostAddress ?: "—", latestSats.size, LinkBus.status.rttMs
                            )
                    )
                }
            }

            // 通知栏常驻：让用户一眼看到链路是通的，也是前台服务保活的凭证
            if (nowMs - lastNotifAt > 5000) {
                lastNotifAt = nowMs
                val target = if (useBt) LinkBus.status.peer else (peer?.hostAddress ?: "")
                updateNotification(
                    when {
                        !online -> "等待接收端…"
                        useBt -> "蓝牙 $target · ${rate.toInt()} 帧/秒"
                        else -> "$target · ${rate.toInt()} 帧/秒"
                    }
                )
            }

            main.postDelayed(this, 1000)
        }
    }

    /** 还没连上、或者对方掉线时，周期性广播 WHO 重新找 */
    private val discovery = object : Runnable {
        override fun run() {
            if (!running || useBt) return
            val idleMs = System.currentTimeMillis() - peerSeenAt
            // 超时很久没任何回应就丢掉旧 peer：地址可能已被路由器重新分配，
            // 死抱着它会让重新发现永远停在“往一个空地址发包”。
            if (peer != null && idleMs > 10_000) {
                peer = null
                LinkBus.update { it.copy(peer = "", online = false) }
                LinkBus.log("接收端失联超过 10 秒，重新广播查找")
            }
            val online = peer != null && idleMs < 6000
            if (peer == null || !online) {
                sendHandler?.post {
                    // 端口也可能被对方换掉，重新走一遍"业务端口 + 发现端口"双发
                    sendWho()
                }
            }
            // 还没找到人时加快一轮（1.5 秒），找到过但掉线后回到 3 秒，兼顾速度与耗电
            main.postDelayed(this, if (peer == null) 1200L else 3000L)
        }
    }

    private fun sendWho() {
        if (useBt) return
        val payload = JSONObject().apply {
            put("v", Protocol.VERSION)
            put("t", Protocol.T_WHO)
            put("sid", sid)
            // 带上接收端该用的端口：这里发的是给接收端的请求，
            // 声明的是「请往这个端口回」，因此填本机真实 UDP 端口
            put("port", socket?.localPort ?: peerPort)
            put("name", Build.MODEL ?: "android")
        }.toString().toByteArray(Charsets.UTF_8)

        if (manualHost.isNotBlank()) {
            val target = try {
                InetAddress.getByName(manualHost)
            } catch (t: Throwable) {
                logOnce("地址格式不对：$manualHost（应形如 192.168.1.5）")
                null
            }
            if (target != null) {
                // 手填 IP 说明广播多半不通（AP 隔离），单播要覆盖对方可能监听的端口
                sendWhoTo(payload, target, peerPort, manualHost)
                if (peerPort != Protocol.DISCOVERY_PORT) {
                    sendWhoTo(payload, target, Protocol.DISCOVERY_PORT, manualHost)
                }
            }
        } else if (Prefs.loadAutoReconnect(this)) {
            // 没手填 IP 时先单播给上次握手成功的接收端：省掉广播等待，2 秒内即可回连；
            // 这里不强制标 peer，必须真的收到回执才算连上，避免假在线
            val last = Prefs.loadLastReceiver(this)
            if (last.isNotBlank()) {
                val target = try {
                    InetAddress.getByName(last)
                } catch (_: Throwable) {
                    null
                }
                if (target != null) {
                    sendWhoTo(payload, target, Protocol.DISCOVERY_PORT)
                    if (peerPort != Protocol.DISCOVERY_PORT) {
                        sendWhoTo(payload, target, peerPort)
                    }
                }
            }
        }

        // 子网定向广播优先：它由系统按目标网段选网卡，手机同时开着蜂窝时
        // 也不会从移动网络发出去；全网广播只作兜底。
        // 即使手填了 IP / 记住了上次接收端，也继续广播兜底：对方换了 IP 时还能重新找回。
        val targets = localBroadcasts()
        for (addr in targets) {
            // 业务端口和发现端口都发一遍：对方监听哪个都能收到
            sendWhoTo(payload, addr, Protocol.DISCOVERY_PORT)
            if (peerPort != Protocol.DISCOVERY_PORT) sendWhoTo(payload, addr, peerPort)
        }
    }

    private fun sendWhoTo(payload: ByteArray, addr: InetAddress, port: Int, manual: String = "") {
        try {
            socket?.send(DatagramPacket(payload, payload.size, addr, port))
        } catch (t: Throwable) {
            logOnce("广播失败：${t.message}")
            return
        }
        // 手动指定 IP 时，无需等待 HERE 也能直接开始发送
        if (manual.isNotBlank() && peer?.hostAddress != manual) {
            peer = addr
            peerSeenAt = System.currentTimeMillis()
            LinkBus.update { it.copy(peer = addr.hostAddress ?: "") }
            LinkBus.log("使用指定接收端：${addr.hostAddress}:$port")
        }
    }

    /** 255.255.255.255 + 各网卡的子网广播地址，兼容路由器丢弃定向广播的情况 */
    /**
     * 自动发现目标：子网广播 + 网关直探（手机/车机热点主机）+ 全网广播兜底，
     * 由 NetInfo.probeTargets 统一计算，已排除蜂窝网卡。
     */
    private fun localBroadcasts(): List<InetAddress> = NetInfo.probeTargets()

    private fun logOnce(msg: String) {
        if (msg != lastLoggedError) {
            lastLoggedError = msg
            LinkBus.log(msg)
        }
    }
}
