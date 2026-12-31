package top.wxip.gpslink.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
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
import top.wxip.gpslink.core.Geo
import top.wxip.gpslink.core.InjectSource
import top.wxip.gpslink.core.LinkBus
import top.wxip.gpslink.core.LocationFrame
import top.wxip.gpslink.core.NetInfo
import top.wxip.gpslink.core.PredictionEngine
import top.wxip.gpslink.core.Prefs
import top.wxip.gpslink.core.PresetPlace
import top.wxip.gpslink.core.Presets
import top.wxip.gpslink.core.Protocol
import top.wxip.gpslink.core.Role
import top.wxip.gpslink.core.SatMirrorServer
import top.wxip.gpslink.core.SatStats
import top.wxip.gpslink.core.SatWire
import top.wxip.gpslink.core.SelfTestRoute
import top.wxip.gpslink.core.SelfTestSats
import top.wxip.gpslink.core.TelemetryLog
import top.wxip.gpslink.core.TrackRecorder
import top.wxip.gpslink.mock.InjectionProfile
import top.wxip.gpslink.mock.InjectionProfiles
import top.wxip.gpslink.mock.MockLocationEngine
import top.wxip.gpslink.mock.RootHelper
import top.wxip.gpslink.mock.RootOps
import top.wxip.gpslink.mock.ShizukuHelper
import top.wxip.gpslink.mock.ShizukuOps
import top.wxip.gpslink.transport.BleServer
import top.wxip.gpslink.transport.BtReceiver
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/**
 * 接收端（手机 B）：监听 UDP，把收到的坐标注入为模拟位置。
 *
 * 设计要点：
 *  - 跑在前台服务里，息屏 / 切后台都不会断；
 *  - 校验房间码，防止同网段其他设备误注入；
 *  - 同时顶替 gps 与 network 两个 provider，兼容只读 network 的设备；
 *  - 统计丢包与刷新率，方便判断链路质量。
 */
class ReceiveService : Service() {

    companion object {
        private const val TAG = "ReceiveService"
        private const val CHANNEL_ID = "gpslink_recv"
        private const val NOTIF_ID = 1002

        const val ACTION_START = "top.wxip.gpslink.action.START_RECV"
        const val ACTION_SET_INJECT = "top.wxip.gpslink.action.SET_INJECT"
        const val ACTION_SET_PROFILE = "top.wxip.gpslink.action.SET_PROFILE"
        const val ACTION_PLAY = "top.wxip.gpslink.action.PLAY_TRACK"
        const val ACTION_FIXED = "top.wxip.gpslink.action.FIXED_POINT"
        const val ACTION_SELFTEST = "top.wxip.gpslink.action.ROOT_SELFTEST"
        const val ACTION_MOVE = "top.wxip.gpslink.action.SIMULATE_MOVE"
        const val ACTION_CLEAR_FIXED = "top.wxip.gpslink.action.CLEAR_FIXED_POINT"
        const val EXTRA_PORT = "port"
        const val EXTRA_SID = "sid"
        const val EXTRA_INJECT = "inject"
        const val EXTRA_USE_BT = "use_bt"
        const val EXTRA_LINK = "link"
        const val EXTRA_TRACK = "track_path"
        const val EXTRA_FIXED_KEY = "fixed_key"
        const val EXTRA_SELFTEST_MODE = "selftest_mode"
        const val EXTRA_ROUTE_KEY = "route_key"
        const val EXTRA_HOST = "host"
        const val EXTRA_PROFILE = "profile"

        /**
         * 回放一条轨迹：不绑端口、不连蓝牙，只按记录时的节奏把帧重新注入系统。
         * 适合在没有任何发送端的情况下验证注入链路与地图表现。
         */
        fun playTrack(ctx: Context, path: String) {
            val i = Intent(ctx, ReceiveService::class.java).apply {
                action = ACTION_PLAY
                putExtra(EXTRA_TRACK, path)
            }
            ContextCompat.startForegroundService(ctx, i)
        }

        /**
         * 持续注入一个固定坐标。
         *
         * 用途是自检：打开任意导航 App，若蓝点停在这个位置，就说明
         * 「模拟位置授权 → 测试 provider → 系统定位」整条链路是通的。
         * 不依赖发送端，也不需要先连上对端。
         */
        fun injectFixed(ctx: Context, key: String) {
            val i = Intent(ctx, ReceiveService::class.java).apply {
                action = ACTION_FIXED
                putExtra(EXTRA_FIXED_KEY, key)
            }
            ContextCompat.startForegroundService(ctx, i)
        }

        /**
         * Root 注入自检：注入一个标志性城市坐标，不依赖发送端。
         *
         * @param key Presets 地点 key：单 Root 自检用北京的 bj_tiananmen，Root + 模块自检用广州的 gd_canton
         * @param module true = Root + 模块自检（额外屏蔽自带 GPS、模拟 10 颗 GPS 卫星推给模块）；
         *               false = 单 Root 自检（只验证 root 注入通道）
         */
        fun selfTest(ctx: Context, key: String, module: Boolean) {
            val i = Intent(ctx, ReceiveService::class.java).apply {
                action = ACTION_SELFTEST
                putExtra(EXTRA_FIXED_KEY, key)
                putExtra(EXTRA_SELFTEST_MODE, if (module) "module" else "root")
            }
            ContextCompat.startForegroundService(ctx, i)
        }

        /**
         * 自检「模拟移动」：沿真实道路环线（40km/h）持续循环行驶。
         *
         * @param routeKey SelfTestRoute 的路线 key（sh_loop / bj_loop / gz_loop）
         * @param mode null=普通注入自检；"root"=单 Root 自检；"module"=Root + 模块自检（同时推模拟卫星）
         */
        fun simulateMove(ctx: Context, routeKey: String, mode: String?) {
            val i = Intent(ctx, ReceiveService::class.java).apply {
                action = ACTION_MOVE
                putExtra(EXTRA_ROUTE_KEY, routeKey)
                if (mode != null) putExtra(EXTRA_SELFTEST_MODE, mode)
            }
            ContextCompat.startForegroundService(ctx, i)
        }

        /**
         * 取消固定点，回到「只注入发送端坐标」。
         *
         * 只在服务已经运行时才发这条指令：服务本来没起时既没有固定点可撤销，
         * 也没必要为了一次取消把它拉起来。
         */
        fun clearFixed(ctx: Context) {
            val i = Intent(ctx, ReceiveService::class.java).apply { action = ACTION_CLEAR_FIXED }
            try {
                ctx.startService(i)
            } catch (_: Throwable) {
            }
        }

        /**
         * @param link 链路类型：udp / rfcomm / ble。
         *   ble 是给 iPhone 用的（iOS 没有 RFCOMM），与 rfcomm 并存。
         */
        fun start(
            ctx: Context,
            port: Int,
            sid: String,
            injectMs: Int,
            link: String,
            host: String = ""
        ) {
            val i = Intent(ctx, ReceiveService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PORT, port)
                putExtra(EXTRA_SID, sid)
                putExtra(EXTRA_INJECT, injectMs)
                putExtra(EXTRA_LINK, link)
                putExtra(EXTRA_USE_BT, link == "rfcomm")
                putExtra(EXTRA_HOST, host)
            }
            ContextCompat.startForegroundService(ctx, i)
        }

        /** 运行中切换注入频率，不用重启服务 */
        fun setInjectInterval(ctx: Context, injectMs: Int) {
            val i = Intent(ctx, ReceiveService::class.java).apply {
                action = ACTION_SET_INJECT
                putExtra(EXTRA_INJECT, injectMs)
            }
            try {
                ctx.startService(i)
            } catch (_: Throwable) {
            }
        }

        /**
         * 运行中切换注入档案：写入偏好后让服务重新注册 provider。
         * 若服务未运行，只落盘，下次开始接收时生效。
         */
        fun setProfile(ctx: Context, key: String) {
            Prefs.saveInjectProfile(ctx, key)
            val i = Intent(ctx, ReceiveService::class.java).apply {
                action = ACTION_SET_PROFILE
                putExtra(EXTRA_PROFILE, key)
            }
            try {
                ctx.startService(i)
            } catch (_: Throwable) {
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ReceiveService::class.java))
        }
    }

    private var socket: DatagramSocket? = null

    /**
     * 发现端口监听。业务端口被用户改到 7008 之类时，
     * 发送端仍会往 7007 广播 WHO，没有这个 socket 就会整场找不到人。
     */
    private var beaconSocket: DatagramSocket? = null
    private var beaconThread: Thread? = null

    /** 接收端自己的业务端口，随 ACK 一起告诉发送端，避免两端端口配置不一致 */
    private var listenPort = Protocol.DEFAULT_PORT

    /** 是否已学到发送端；没学到就持续主动广播 FIND */
    @Volatile
    private var senderKnowsMe = false
    private var findCount = 0L

    /** 扫码或手填的发送端 IP；AP 隔离下广播不通，只能靠它定向寻呼 */
    private var manualHost = ""

    private var thread: Thread? = null

    /**
     * 出站报文统一从这个后台线程发。
     *
     * 主线程直接调 DatagramSocket.send 会被网络策略拦截
     * （NetworkOnMainThreadException），异常又被 try/catch 吞掉，
     * 看起来就是"心跳/FIND 明明发了，对端一个都没收到"。
     */
    private var outboxThread: HandlerThread? = null
    private var outbox: Handler? = null

    @Volatile
    private var running = false

    private var port = Protocol.DEFAULT_PORT
    private var sid = "8888"

    /** 链路类型：udp / rfcomm / ble */
    private var link = "udp"

    /** 蓝牙（RFCOMM 或 BLE）都为 true：端口、日志等旧逻辑按这个判断 */
    private var useBt = false
    private var bt: BtReceiver? = null
    private var ble: BleServer? = null

    private val isUdp get() = link == "udp"

    private val engine by lazy { MockLocationEngine(this) }

    // 统计量在接收线程写、界面/秒级定时器读，全部标记 volatile，
    // 避免在主线程读到永远停在 1 的旧值。
    @Volatile
    private var expectedSeq = -1L

    @Volatile
    private var received = 0L

    @Volatile
    private var lost = 0L

    @Volatile
    private var windowCount = 0

    @Volatile
    private var lastPeerAt = 0L

    /** 最近一次真正收到定位帧的时间；卫星快照/心跳不刷新它，用来单独识别"定位流断了" */
    @Volatile
    private var lastLocAt = 0L

    private var warnedLocStall = false

    /** 静默提示的节流时间戳，避免同一问题反复刷日志 */
    private var lastStallWarnAt = 0L

    @Volatile
    private var lastPeerAddr: String = ""
    private var lastError = ""
    private var lastNotifAt = 0L

    /** 首帧注入成功只打一条日志，避免 10Hz 刷屏 */
    private var loggedFirstInject = false

    /** 上一次写进日志的注入来源（普通 / Root / Root + 模块），变化时写一条提示 */
    @Volatile
    private var lastInjectSource = ""

    /** 连续注入失败次数：累计 10 次（约 1 秒）就尝试重建 provider */
    private var failStreak = 0

    /** 上一次重建 provider 的时间，避免重建失败后每秒重试 */
    private var lastRebuildAt = 0L

    /** BLE 丢帧日志的限频：上次打印时的计数与时间 */
    private var lastBleDropped = 0L
    private var lastBleDropLogAt = 0L

    /** 发送端地址，收到 WHO / LOC 后记住，用来主动发心跳 */
    @Volatile
    private var senderAddr: InetAddress? = null
    private var senderPort = 0

    @Volatile
    private var whoCount = 0L
    private var startedAt = 0L
    private var warnedWho = false
    private var warnedSilent = false

    /** 最近一帧注入值，用来和系统回读值比对 */
    @Volatile
    private var lastFrame: LocationFrame? = null

    /** 收到该帧时的本机 elapsedRealtime，用来算源点年龄（不依赖两端时钟同步） */
    @Volatile
    private var lastFrameElapsed = 0L

    /** 最近一次真正注入系统的位置（可能是外推出来的，不一定等于 lastFrame） */
    private var lastInjected: LocationFrame? = null

    /** 注入间隔（毫秒）：1000=只按收到的帧注入，200/100=两次帧之间做外推补点 */
    private var injectIntervalMs = Protocol.DEFAULT_INJECT_MS

    /** 发送端同步过来的卫星统计，会挂到注入的 Location.extras 上 */
    @Volatile
    private var satStats: SatStats = SatStats.EMPTY

    /** 换帧时的残差与预测逻辑已整体迁移到 [PredictionEngine] */
    /** 有界预测 + 断链桥接：跳变拒绝、最多 1.5s 线性外推、5s 内保持最后位置、残差平滑都在这里 */
    private var predictor = PredictionEngine()

    /**
     * 断链判定的静默容忍区间：1Hz 发送允许丢 1~2 帧、系统调度抖动 0.5 秒也不会误报断链。
     * 下限 3.5 秒（1Hz 发送容忍 3 秒帧间隔），上限 4.5 秒（仍留在 5 秒桥接窗口内）。
     */
    private val bridgeAfterMinMs = 3500L
    private val bridgeAfterMaxMs = 4500L

    /** 最近帧间隔的指数滑动平均（毫秒），用于让断链判定阈值跟随实际发送节奏自适应 */
    private var frameGapEmaMs = 1000.0

    /**
     * 按偏好构造预测引擎：关闭预测 / 关闭桥接时把对应窗口设为 0（直接按帧注入 / 不保持）。
     * 注意「断链判定阈值」与「外推窗口」分开：外推封顶 1.5 秒后先原地停住，
     * 静默超过 bridgeAfterMs（3.5 秒起）才判为断链保持，避免轻微晚到就闪「断链保持」。
     */
    private fun buildPredictor(): PredictionEngine {
        val predict = Prefs.loadPredictEnabled(this)
        val bridge = Prefs.loadBridgeEnabled(this)
        frameGapEmaMs = 1000.0
        return PredictionEngine(
            maxPredictMs = if (predict) 1500L else 0L,
            bridgeMaxMs = if (bridge) 5000L else 0L
        ).also {
            it.bridgeAfterMs = if (bridge) bridgeAfterMinMs else 0L
        }
    }

    /** 断链状态机：0=正常 1=桥接保持 2=超时保持（用于只在跳变点写日志） */
    private var bridgeState = 0

    /** 跳变帧日志节流：一秒内只记一条 */
    private var lastRejectLogAt = 0L

    /** 详细诊断日志节流：两秒一条 */
    private var lastVerboseAt = 0L

    /**
     * 固定点自检：非空时这一个点会持续注入，期间**暂停接收**发送端的数据。
     *
     * socket / 蓝牙连接本身不断（心跳照发，避免发送端误判离线），
     * 但发送端发来的定位帧与卫星快照一律丢弃：不计帧、不注入、不刷坐标。
     * 取消固定点后立刻恢复按发送端坐标注入，不需要重连。
     */
    private var fixedPlace: PresetPlace? = null
    private var fixedTicker: Runnable? = null

    /** 纯自检（没有接收会话）时用的回读定时器，start() 里的秒级 ticker 此时不跑 */
    private var verifyTicker: Runnable? = null

    /** Root 自检模式：null=普通固定点/接收；"root"=单 Root 自检；"module"=Root + 模块自检（模拟卫星） */
    @Volatile
    private var selfTestMode: String? = null

    /** 主线程定时器：固定点注入与取消都要能跨动作回调，不能每次新建 Handler */
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 运行中热切换注入档案：不需要重启服务，也不要求定位权限
        if (intent?.action == ACTION_SET_PROFILE) {
            val p = InjectionProfile.of(intent.getStringExtra(EXTRA_PROFILE) ?: Prefs.loadInjectProfile(this))
            Prefs.saveInjectProfile(this, p.key)
            if (running) reloadProfile(p) else stopSelf()
            return START_STICKY
        }

        if (intent?.action == ACTION_PLAY) {
            if (!guardLocation()) return START_NOT_STICKY
            if (!startAsForeground()) return START_NOT_STICKY
            startPlayback(intent.getStringExtra(EXTRA_TRACK).orEmpty())
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_FIXED) {
            if (!guardLocation()) return START_NOT_STICKY
            if (!startAsForeground()) return START_NOT_STICKY
            startFixed(intent.getStringExtra(EXTRA_FIXED_KEY).orEmpty())
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_MOVE) {
            if (!guardLocation()) return START_NOT_STICKY
            if (!startAsForeground()) return START_NOT_STICKY
            startMoveSimulation(
                intent.getStringExtra(EXTRA_ROUTE_KEY).orEmpty(),
                intent.getStringExtra(EXTRA_SELFTEST_MODE)
            )
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_SELFTEST) {
            if (!guardLocation()) return START_NOT_STICKY
            if (!startAsForeground()) return START_NOT_STICKY
            startFixed(
                intent.getStringExtra(EXTRA_FIXED_KEY).orEmpty(),
                intent.getStringExtra(EXTRA_SELFTEST_MODE)
            )
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_CLEAR_FIXED) {
            clearFixed()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_SET_INJECT) {
            injectIntervalMs = intent.getIntExtra(EXTRA_INJECT, Protocol.DEFAULT_INJECT_MS)
                .coerceIn(50, 2000)
            Prefs.saveInject(this, injectIntervalMs)
            if (running) {
                LinkBus.log("注入频率调整为 ${1000 / injectIntervalMs} Hz")
            } else {
                stopSelf()
            }
            return START_STICKY
        }

        if (intent != null && intent.action == ACTION_START) {
            port = intent.getIntExtra(EXTRA_PORT, Protocol.DEFAULT_PORT)
            sid = intent.getStringExtra(EXTRA_SID) ?: "8888"
            injectIntervalMs = intent.getIntExtra(EXTRA_INJECT, Protocol.DEFAULT_INJECT_MS)
                .coerceIn(50, 2000)
            link = intent.getStringExtra(EXTRA_LINK)
                ?: if (intent.getBooleanExtra(EXTRA_USE_BT, false)) "rfcomm" else "udp"
            useBt = link != "udp"
            manualHost = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
            Prefs.saveReceive(this, port, sid)
            Prefs.saveInject(this, injectIntervalMs)
        } else {
            val sp = Prefs.loadSend(this)
            port = sp.port
            sid = sp.sid
            manualHost = sp.host
            injectIntervalMs = Prefs.loadInject(this)
            link = Prefs.loadLink(this)
        }

        // 未授权定位时不能启动 location 类型前台服务（Android 14 会直接抛 SecurityException），
        // 这里统一前置拦截：写日志并安静退出，而不是崩溃
        if (!guardLocation()) return START_NOT_STICKY
        if (!startAsForeground()) return START_NOT_STICKY
        // Shizuku 增强：启动时自动防冻结/关扫描/关闭融合定位（仅总开关打开且已授权时生效）
        applyShizukuOnStart()
        applyRootOnStart()

        if (!running) {
            // 先把模拟位置准备好，失败就直接停，不浪费用户时间
            try {
                prepareEngine()
            } catch (t: Throwable) {
                LinkBus.log(t.message ?: "模拟位置初始化失败")
                LinkBus.update { it.copy(running = false, role = Role.NONE) }
                stopSelf()
                return START_NOT_STICKY
            }
            start()
        } else if (socket == null && bt == null) {
            // 正在做固定点自检（running 为真但没有任何传输通道）：
            // 用户此时点「开始接收」，要把真正的接收会话补起来，而不是当作已在运行直接返回。
            try {
                prepareEngine()
            } catch (t: Throwable) {
                LinkBus.log(t.message ?: "模拟位置初始化失败")
                stopSelf()
                return START_NOT_STICKY
            }
            start()
        }
        return START_STICKY
    }

    /** 定位权限保护：缺权限时任何入口都只记录并停止，不抛异常 */
    private fun guardLocation(): Boolean {
        val ok = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!ok) {
            LinkBus.log("缺少定位权限，接收端未启动：请先授予定位权限")
            LinkBus.update { it.copy(running = false, role = Role.NONE) }
            stopSelf()
        }
        return ok
    }

    /** Shizuku 增强：总开关打开且已授权时，启动自动应用防冻结 / 关扫描 / 关闭融合定位 */
    private fun applyShizukuOnStart() {
        if (!Prefs.loadShizukuEnabled(this)) return
        if (!ShizukuHelper.isAvailable() || !ShizukuHelper.hasPermission()) return
        val boost = Prefs.loadShizukuBoost(this)
        val fused = Prefs.loadShizukuFusedOff(this)
        if (!boost && !fused) return
        thread {
            try {
                if (boost) {
                    LinkBus.log("Shizuku 自动增强：" + ShizukuOps.applyStartupBoost(this))
                }
                if (fused && engine.disableFusedLocationViaShizuku() == true) {
                    LinkBus.log("Shizuku：已关闭系统融合定位（location_mode=1，仅 GPS/传感器）")
                }
            } catch (t: Throwable) {
                LinkBus.log("Shizuku 自动增强异常：${t.message}")
            }
        }
    }

    /**
     * 准备注入 provider。
     * Root 注入启用且已授权、但模拟位置授权尚未生效时（如重装、系统重置 AppOps 后），
     * 先用 root 自动写入 AppOps / 系统开关（最多等 3 秒），再走常规 prepare。
     */
    private fun prepareEngine(p: InjectionProfile = InjectionProfiles.load(this)) {
        if (Prefs.loadRootEnabled(this) && RootHelper.isGranted() && !engine.isSelectedAsMockApp()) {
            val ok = RootOps.grantMockLocation(packageName, 3000L)
            LinkBus.log(
                if (ok == true) "Root：已自动授予模拟位置权限"
                else "Root 自动授权模拟位置失败（${RootHelper.lastError ?: "未知原因"}）"
            )
        }
        engine.prepare(p)
    }

    /** Root 注入：总开关打开且已授权时，启动自动授权模拟位置 + 电池白名单；开了「关闭融合定位」则切到仅 GPS */
    private fun applyRootOnStart() {
        if (!Prefs.loadRootEnabled(this)) return
        if (!RootHelper.isGranted()) return
        val fused = Prefs.loadRootFusedOff(this)
        thread {
            try {
                LinkBus.log("Root 自动增强：" + RootOps.applyStartupBoost(this))
                if (fused && engine.disableFusedLocationViaRoot() == true) {
                    LinkBus.log("Root：已关闭系统融合定位（location_mode=1，仅 GPS/传感器）")
                }
            } catch (t: Throwable) {
                LinkBus.log("Root 自动增强异常：${t.message}")
            }
        }
    }

    /** 运行中切换注入档案：清掉旧 provider 后按新档案重新注册 */

    private fun reloadProfile(p: InjectionProfile) {
        try {
            engine.release()
            prepareEngine(p)
            LinkBus.update {
                it.copy(
                    injectProfile = engine.effectiveProfile.label,
                    bridging = false
                )
            }
            LinkBus.log(
                "注入档案已生效：${engine.effectiveProfile.label}（${engine.activeProviders.joinToString("/").ifEmpty { "无" }}）" +
                    if (engine.effectiveProfile != p) "，当前档案不可用已回退到智能适配" else ""
            )
        } catch (t: Throwable) {
            LinkBus.log("切换注入档案失败：${t.message ?: "未知原因"}")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        LinkBus.log("任务被移除，服务继续运行")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 保活

    /**
     * 接收端不申请定位更新，没有 GNSS 引擎帮它顶着唤醒锁；
     * 一旦息屏后 CPU 挂起，10Hz 的注入定时器就会被拖慢甚至停摆。
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gpslink:recv").apply {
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
                this, NOTIF_ID, buildNotification("等待发送端…"), type
            )
            true
        } catch (t: Throwable) {
            // Android 12+ 后台启动限制 / Android 14 缺定位权限都会在这里抛异常，
            // 必须兜住，否则服务启动失败会直接带崩整个进程
            LinkBus.log("前台服务启动失败：${t.message ?: t.javaClass.simpleName}")
            LinkBus.update { it.copy(running = false, role = Role.NONE) }
            try { stopSelf() } catch (_: Throwable) { }
            false
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "定位共享（接收端）", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持模拟位置持续注入"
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
            .setContentTitle("GNSS Link · 接收端")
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

    // ---------------------------------------------------------------- 主流程

    /**
     * 轨迹回放。
     *
     * 按记录时的相对时间偏移调度注入，节奏与真实采集一致；
     * 不绑端口、不起网络线程，因此不依赖发送端，也不需要同网段。
     */
    private fun startPlayback(path: String) {
        val file = File(path)
        val frames = TrackRecorder.read(file)
        if (frames.isEmpty()) {
            LinkBus.log("轨迹为空或无法读取：${file.name}")
            LinkBus.update { it.copy(running = false, role = Role.NONE) }
            stopSelf()
            return
        }
        try {
            prepareEngine()
        } catch (t: Throwable) {
            LinkBus.log(t.message ?: "模拟位置初始化失败")
            LinkBus.update { it.copy(running = false, role = Role.NONE) }
            stopSelf()
            return
        }

        running = true
        acquireWakeLock()
        val totalMs = frames.last().first
        LinkBus.update {
            it.copy(
                running = true, role = Role.RECEIVER, peer = "轨迹回放",
                online = true, localIp = "", rxCount = 0, txCount = 0,
                lossPercent = 0f
            )
        }
        LinkBus.log("轨迹回放：${file.name}，${frames.size} 帧，${totalMs / 1000} 秒")

        val h = Handler(Looper.getMainLooper())
        val began = SystemClock.elapsedRealtime()
        var index = 0

        val step = object : Runnable {
            override fun run() {
                if (!running) return
                val elapsed = SystemClock.elapsedRealtime() - began
                var latest: LocationFrame? = null
                while (index < frames.size && frames[index].first <= elapsed) {
                    latest = frames[index].second
                    index++
                }
                if (latest != null) {
                    lastFrame = latest
                    lastFrameElapsed = SystemClock.elapsedRealtime()
                    injectNow(latest, logOk = true)
                    LinkBus.update {
                        it.copy(
                            lat = latest.lat, lon = latest.lon,
                            accuracy = latest.accuracy, altitude = latest.altitude,
                            speed = latest.speed, bearing = latest.bearing,
                            fixCount = it.fixCount + 1, fixAgeMs = 0L
                        )
                    }
                }
                if (index >= frames.size) {
                    // 留 1.5 秒让最后一帧被系统消化，再撤销 provider
                    h.postDelayed({
                        if (running) {
                            LinkBus.log("轨迹回放结束")
                            stopAll()
                            stopSelf()
                        }
                    }, 1500)
                    return
                }
                h.postDelayed(this, 100)
            }
        }
        h.postDelayed(step, 50)
    }

    /**
     * 持续注入一个固定坐标。
     *
     * 和轨迹回放的区别：只有一个点，无限循环，直到用户手动取消。
     * 接收端已在跑时，注入期间**暂停接收**发送端数据：链路保持（心跳照发），
     * 但 LOC/SAT 一律丢弃，不再计帧、不再刷坐标；取消后立刻恢复接收。
     */
    private fun startFixed(key: String, mode: String? = null) {
        val place = Presets.find(key)
        if (place == null) {
            LinkBus.log("未知的预设地点：$key")
            if (!running) {
                LinkBus.update { it.copy(running = false, role = Role.NONE) }
                stopSelf()
            }
            return
        }
        // 自检模式：root = 单 Root 注入自检（北京）；module = Root + 模块注入自检（广州 + 模拟卫星 + 屏蔽自带 GPS）
        val testMode = if (mode == "root" || mode == "module") mode else null
        try {
            // 自检统一用融合直通优先档案（覆盖 fused/gps/network），保证 GPS Test 与导航都能读到
            prepareEngine(if (testMode != null) InjectionProfile.FUSED_PRIORITY else InjectionProfiles.load(this))
        } catch (t: Throwable) {
            LinkBus.log(t.message ?: "模拟位置初始化失败")
            if (!running) {
                LinkBus.update { it.copy(running = false, role = Role.NONE) }
                stopSelf()
            }
            return
        }

        // 换点时不重启服务，只替换目标，避免接收端被连带断开
        fixedTicker?.let { handler.removeCallbacks(it) }
        fixedPlace = place

        // 自检状态切换：模块自检才推模拟卫星；退出任何自检都清掉残留卫星数据
        val prevMode = selfTestMode
        selfTestMode = testMode
        if (testMode != prevMode) {
            satStats = if (testMode == "module") SelfTestSats.stats() else SatStats.EMPTY
            if (testMode == "module") {
                try {
                    SatMirrorServer.start { pkg ->
                        val who = if (pkg == packageName) "GNSS Link 自身进程" else pkg
                        LinkBus.log("LSPosed 模块已接入：$who（isMock 隐藏与卫星数据同步已生效）")
                    }
                } catch (_: Throwable) {
                }
            } else {
                try {
                    SatMirrorServer.clearSatellites()
                } catch (_: Throwable) {
                }
            }
        }
        if (testMode != null) {
            // 自检：Root 补授权 + 强制屏蔽系统融合定位（自带 GPS 的接收端不让真实定位把蓝点拉回）
            thread {
                try {
                    RootOps.grantMockLocation(packageName, 3000L)
                    when (engine.disableFusedLocationViaRoot()) {
                        true -> LinkBus.log("自检：已屏蔽系统融合定位（location_mode=1，仅 GPS/传感器）")
                        false -> LinkBus.log("自检：关闭系统融合定位被拒绝（${RootHelper.lastError ?: "退出码非 0"}）")
                        null -> LinkBus.log("自检：Root 不可用，未能关闭系统融合定位")
                    }
                } catch (t: Throwable) {
                    LinkBus.log("自检：root 配置异常 ${t.message}")
                }
            }
        }

        if (!running) {
            // 没有接收会话：就是纯自检，不开 socket
            running = true
            startedAt = System.currentTimeMillis()
            acquireWakeLock()
        }
        val paused = socket != null || bt != null
        if (paused) resetReceiveStats()
        // 发送端还开着时，本服务只是替它提供模拟定位，不能把发送会话的角色/对端覆盖成接收端
        val senderActive = LinkBus.status.role == Role.SENDER && LinkBus.status.running
        LinkBus.update {
            if (senderActive) it.copy(
                lat = place.lat, lon = place.lon, accuracy = 5f,
                fixedName = place.name, fixedOverride = false,
                lossPercent = 0f
            ) else it.copy(
                running = true, role = Role.RECEIVER,
                peer = place.name, online = true,
                lat = place.lat, lon = place.lon, accuracy = 5f,
                fixedName = place.name, fixedOverride = paused,
                rateHz = if (paused) 0f else it.rateHz, lossPercent = 0f
            )
        }
        LinkBus.log(
            if (paused)
                "固定点注入：${place.province} · ${place.name}（已暂停接收发送端数据，取消后恢复）"
            else
                "固定位置注入：${place.province} · ${place.name}"
        )
        if (testMode == "root") {
            LinkBus.log("单 Root 注入自检：北京 · ${place.name}（${place.coordText}）— 打开任意地图应蓝点落在此处")
        } else if (testMode == "module") {
            LinkBus.log("Root + 模块注入自检：广州 · ${place.name}（${place.coordText}）— 已屏蔽设备自带 GPS / 融合定位")
            LinkBus.log(
                "自检模拟卫星：${SelfTestSats.COUNT} 颗全为 GPS（ID 1~${SelfTestSats.COUNT}），C/N0 全为 88.0，全部参与定位；" +
                    "在 GPS Test 看到 10 行全是 88.0 且位置为广州塔即读到自检数据"
            )
        }
        updateNotification(
            if (testMode != null) "自检注入中 · ${place.name}" else if (paused) "固定点注入中 · 接收已暂停" else "固定点注入中 · ${place.name}"
        )

        // 没有接收会话时，start() 的秒级 ticker 不存在，验证回读得自己起一个，
        // 否则「系统回读与注入点相差几米」的判定永远不会刷新，界面上永远是「等待回读」。
        if (socket == null && bt == null) startVerifyTicker()

        val step = object : Runnable {
            override fun run() {
                if (!running || fixedPlace !== place) return
                // 每次重新取时间戳：若停在同一个 Location 上太久，
                // 部分系统会判定为过期定位，导航 App 反而不跟了
                val frame = LocationFrame(
                    lat = place.lat,
                    lon = place.lon,
                    altitude = 30.0,
                    accuracy = 5f,
                    // speed 不能给 0：speed=0 + bearing=0 会被导航 App 判定为「完全静止」，
                    // 更容易回落到网络/融合定位。0.3m/s（约 1km/h）视觉上仍是静止，
                    // 但对定位引擎来说是「缓慢移动」。1.5 秒的 extrapolate 上限内位移仅 0.45m，无可见漂移。
                    speed = 0.3f,
                    // 固定点没有真实位移，航向无意义，保持 0
                    bearing = 0f,
                    verticalAccuracy = 5f,
                    speedAccuracy = 0.5f,
                    bearingAccuracy = 90f,
                    timeMs = System.currentTimeMillis(),
                    srcAgeMs = 0L
                )
                lastFrame = frame
                lastFrameElapsed = SystemClock.elapsedRealtime()
                // Root + 模块自检：每拍把「一眼可辨认」的 10 颗模拟卫星推给模块（GPS Test 等实时刷新）
                if (testMode == "module") {
                    try {
                        SatMirrorServer.publish(SelfTestSats.encoded(sid))
                    } catch (_: Throwable) {
                    }
                }
                injectNow(frame)
                LinkBus.update {
                    it.copy(
                        lat = place.lat, lon = place.lon,
                        accuracy = 5f, altitude = 30.0,
                        speed = 0f, bearing = 0f,
                        fixCount = it.fixCount + 1, fixAgeMs = 0L
                    )
                }
                handler.postDelayed(this, injectIntervalMs.toLong())
            }
        }
        fixedTicker = step
        handler.postDelayed(step, 50)
    }

    /**
     * 自检「模拟移动」：沿真实道路环线按 40km/h 循环行驶，用于验证：
     *  - 导航 / 地图软件能看到蓝点沿道路移动并在路口左转、右转（配合正常导航）；
     *  - Root 模式屏蔽设备自带 GPS；Root + 模块模式同时把 10 颗显眼模拟卫星推给模块（GPS Test 可见）。
     */
    private fun startMoveSimulation(routeKey: String, mode: String?) {
        val route = SelfTestRoute.find(routeKey)
        if (route == null) {
            LinkBus.log("未知的模拟移动路线：$routeKey")
            if (!running) {
                LinkBus.update { it.copy(running = false, role = Role.NONE) }
                stopSelf()
            }
            return
        }
        val testMode = if (mode == "root" || mode == "module") mode else null
        try {
            prepareEngine(if (testMode != null) InjectionProfile.FUSED_PRIORITY else InjectionProfiles.load(this))
        } catch (t: Throwable) {
            LinkBus.log(t.message ?: "模拟位置初始化失败")
            if (!running) {
                LinkBus.update { it.copy(running = false, role = Role.NONE) }
                stopSelf()
            }
            return
        }

        // 用一个虚拟固定点承载状态：fixedPlace 非空，stopAll / clearFixed 会正确停止模拟移动
        val uiPlace = PresetPlace(
            route.key, "模拟移动", route.name,
            route.points.first().lat, route.points.first().lon
        )
        fixedTicker?.let { handler.removeCallbacks(it) }
        fixedPlace = uiPlace

        val prevMode = selfTestMode
        selfTestMode = testMode
        if (testMode != prevMode) {
            satStats = if (testMode == "module") SelfTestSats.stats() else SatStats.EMPTY
            if (testMode == "module") {
                try {
                    SatMirrorServer.start { pkg ->
                        val who = if (pkg == packageName) "GNSS Link 自身进程" else pkg
                        LinkBus.log("LSPosed 模块已接入：$who（isMock 隐藏与卫星数据同步已生效）")
                    }
                } catch (_: Throwable) {
                }
            } else {
                try {
                    SatMirrorServer.clearSatellites()
                } catch (_: Throwable) {
                }
            }
        }
        if (testMode != null) {
            // Root 模式：补授权 + 强制屏蔽系统融合定位（自带 GPS 的接收端不让真实定位把蓝点拉回）
            thread {
                try {
                    RootOps.grantMockLocation(packageName, 3000L)
                    when (engine.disableFusedLocationViaRoot()) {
                        true -> LinkBus.log("自检：已屏蔽系统融合定位（location_mode=1，仅 GPS/传感器）")
                        false -> LinkBus.log("自检：关闭系统融合定位被拒绝（${RootHelper.lastError ?: "退出码非 0"}）")
                        null -> LinkBus.log("自检：Root 不可用，未能关闭系统融合定位")
                    }
                } catch (t: Throwable) {
                    LinkBus.log("自检：root 配置异常 ${t.message}")
                }
            }
        }

        if (!running) {
            running = true
            startedAt = System.currentTimeMillis()
            acquireWakeLock()
        }
        val paused = socket != null || bt != null
        if (paused) resetReceiveStats()
        val senderActive = LinkBus.status.role == Role.SENDER && LinkBus.status.running
        val loc = java.util.Locale.US
        val first = route.points.first()
        LinkBus.update {
            if (senderActive) it.copy(
                lat = first.lat, lon = first.lon, accuracy = 5f,
                fixedName = route.name, fixedOverride = false, lossPercent = 0f
            ) else it.copy(
                running = true, role = Role.RECEIVER,
                peer = route.name, online = true,
                lat = first.lat, lon = first.lon, accuracy = 5f,
                fixedName = route.name, fixedOverride = paused,
                lossPercent = 0f
            )
        }
        val modeLabel = when (testMode) {
            "root" -> "单 Root 注入"
            "module" -> "Root + 模块注入"
            else -> "普通注入"
        }
        LinkBus.log(
            "模拟移动自检（$modeLabel）：${route.name} · 全程 %.0f 米 · %.1f km/h · 一圈约 %.0f 秒".format(
                loc, route.totalMeters, route.speedMps * 3.6, route.totalMeters / route.speedMps
            )
        )
        LinkBus.log("路线说明：${route.desc}；打开地图 / 导航可看到蓝点沿道路持续行驶（直行、左转、右转）")
        if (testMode == "module") {
            LinkBus.log(
                "自检模拟卫星：${SelfTestSats.COUNT} 颗全为 GPS（ID 1~${SelfTestSats.COUNT}），C/N0 全为 88.0，全部参与定位；GPS Test 可见"
            )
        }
        updateNotification("模拟移动自检中 · ${route.name}")
        if (socket == null && bt == null) startVerifyTicker()

        val startedElapsed = SystemClock.elapsedRealtime()
        val stepIntervalMs = injectIntervalMs.coerceIn(100, 1000).toLong()
        val step = object : Runnable {
            override fun run() {
                if (!running || fixedPlace !== uiPlace) return
                val elapsedSec = (SystemClock.elapsedRealtime() - startedElapsed) / 1000.0
                val fix = SelfTestRoute.sample(route, elapsedSec * route.speedMps)
                val frame = LocationFrame(
                    lat = fix.lat,
                    lon = fix.lon,
                    altitude = 30.0,
                    accuracy = 5f,
                    speed = route.speedMps.toFloat(),
                    bearing = fix.bearing.toFloat(),
                    verticalAccuracy = 5f,
                    speedAccuracy = 0.8f,
                    bearingAccuracy = 10f,
                    timeMs = System.currentTimeMillis(),
                    srcAgeMs = 0L
                )
                lastFrame = frame
                lastFrameElapsed = SystemClock.elapsedRealtime()
                if (testMode == "module") {
                    try {
                        SatMirrorServer.publish(SelfTestSats.encoded(sid))
                    } catch (_: Throwable) {
                    }
                }
                injectNow(frame)
                LinkBus.update {
                    it.copy(
                        lat = fix.lat, lon = fix.lon,
                        accuracy = 5f, altitude = 30.0,
                        speed = route.speedMps.toFloat(), bearing = fix.bearing.toFloat(),
                        fixCount = it.fixCount + 1, fixAgeMs = 0L
                    )
                }
                handler.postDelayed(this, stepIntervalMs)
            }
        }
        fixedTicker = step
        handler.postDelayed(step, 50)
    }

    /**
     * 纯自检模式下的回读刷新。
     *
     * 和接收会话里的 ticker 读的是同一组字段，但没有网络统计与源点年龄。
     * 只做一件事：把系统里真实的定位回读出来和注入点比对，供界面判定注入是否生效。
     */
    private fun startVerifyTicker() {
        verifyTicker?.let { handler.removeCallbacks(it) }
        val step = object : Runnable {
            override fun run() {
                if (!running || fixedPlace == null) return
                val rb = engine.readBack()
                val inj = lastInjected
                val delta = if (rb != null && inj != null) {
                    Geo.distanceMeters(inj.lat, inj.lon, rb.lat, rb.lon)
                } else -1.0
                LinkBus.update {
                    it.copy(
                        verifyAvailable = rb != null && inj != null,
                        verifyMock = rb?.isMock ?: false,
                        verifyProvider = rb?.provider ?: "",
                        verifyLat = rb?.lat ?: 0.0,
                        verifyLon = rb?.lon ?: 0.0,
                        verifyDeltaM = delta
                    )
                }
                handler.postDelayed(this, 1000)
            }
        }
        verifyTicker = step
        handler.postDelayed(step, 1000)
    }

    private fun stopVerifyTicker() {
        verifyTicker?.let { handler.removeCallbacks(it) }
        verifyTicker = null
    }

    /** 取消固定点注入；接收端若还在跑就恢复接收发送端坐标，否则整体停下 */
    private fun clearFixed() {
        fixedTicker?.let { handler.removeCallbacks(it) }
        fixedTicker = null
        val was = fixedPlace ?: return
        fixedPlace = null
        lastFrame = null
        lastFrameElapsed = 0
        predictor.reset()
        bridgeState = 0
        if (selfTestMode != null) {
            selfTestMode = null
            satStats = SatStats.EMPTY
            try {
                SatMirrorServer.clearSatellites()
            } catch (_: Throwable) {
            }
        }

        if (socket != null || bt != null) {
            // 恢复接收前清掉暂停期间的统计口子，速率从下一帧重新计
            resetReceiveStats()
            stopVerifyTicker()
            LinkBus.update {
                it.copy(
                    fixedName = "", fixedOverride = false, fixCount = 0, fixAgeMs = 0L,
                    verifyAvailable = false, verifyMock = false, verifyDeltaM = -1.0
                )
            }
            LinkBus.log("已取消固定点（${was.name}），恢复接收发送端坐标")
            updateNotification("等待发送端…")
        } else {
            stopVerifyTicker()
            LinkBus.log("已取消固定点（${was.name}）")
            stopAll()
            stopSelf()
        }
    }

    /** 暂停/恢复接收时把丢包与速率的口子清零，避免把暂停期间的"丢帧"算进去 */
    private fun resetReceiveStats() {
        expectedSeq = -1L
        windowCount = 0
        lost = 0L
        lastFrame = null
        lastFrameElapsed = 0L
        predictor.reset()
        bridgeState = 0
        // 恢复后重新给发送端 5 秒窗口，否则第一条超时会立刻判成"发送端已断开"
        lastPeerAt = System.currentTimeMillis()
        lastLocAt = 0L
        warnedLocStall = false
    }

    private fun start() {
        running = true
        // 新一轮接收：按当前高级参数重建预测引擎
        predictor = buildPredictor()
        // 新一轮接收：首帧注入日志与失败计数重新开始
        loggedFirstInject = false
        failStreak = 0
        startedAt = System.currentTimeMillis()
        acquireWakeLock()
        // 接收会话自带秒级 ticker（含回读校验），自检用的那个就不需要了，避免双份 LinkBus 更新
        stopVerifyTicker()

        // 自适应：设备不支持 BLE 外设模式时直接回退到 RFCOMM，
        // 而不是让界面停在"等待连接"让人以为坏了
        if (link == "ble") {
            val why = BleServer.availability(this)
            if (why != null) {
                LinkBus.log("蓝牙 BLE 不可用（$why），已自动改用安卓蓝牙")
                link = "rfcomm"
                Prefs.saveLink(this, "rfcomm")
            }
        }

        if (link == "ble") {
            ble = BleServer(
                context = this,
                onLine = { line, _ -> handleBleLine(line) },
                onState = { connected, desc ->
                    LinkBus.update { it.copy(peer = desc, online = connected) }
                    LinkBus.log(desc)
                }
            ).also { it.start() }
        } else if (link == "rfcomm") {
            bt = BtReceiver(
                context = this,
                onLine = { line, _ -> handleBtLine(line) },
                onState = { connected, desc ->
                    LinkBus.update { it.copy(peer = desc, online = connected) }
                    LinkBus.log(desc)
                }
            ).also { it.start() }
        } else {
            try {
                socket = DatagramSocket(port).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1000
                }
            } catch (t: Throwable) {
                LinkBus.log("端口 $port 绑定失败：${t.message}")
                running = false
                stopSelf()
                return
            }
            listenPort = port
            startBeacon()
        }

        // 本地卫星镜像：把发送端同步来的真实卫星快照转发给 LSPosed 模块，
        // GPS Test / 导航软件才能看到真实卫星数量与信号；模块接入也会通过它回报
        try {
            SatMirrorServer.start { pkg ->
                LinkBus.log("LSPosed 模块已接入：$pkg（isMock 隐藏与卫星数据同步已生效）")
            }
        } catch (t: Throwable) {
            LinkBus.log("卫星镜像启动失败：${t.message}")
        }

        val ip = if (useBt) "" else NetInfo.localIpv4()
        if (fixedPlace != null) resetReceiveStats()
        // 自动重连上次发送端：只在用户没有手动填 IP 时生效，优先单播给上次握手的地址；
        // 每两轮还会补发一次广播兜底，所以对方换了 IP 也能重新找回
        if (manualHost.isBlank() && Prefs.loadAutoReconnect(this)) {
            val last = Prefs.loadLastSender(this)
            if (last.isNotBlank()) {
                manualHost = last
                LinkBus.log("自动重连上次发送端：$last（找不到时会自动广播搜索）")
            }
        }
        val profile = engine.effectiveProfile
        LinkBus.update {
            it.copy(
                running = true, role = Role.RECEIVER, peer = fixedPlace?.name.orEmpty(),
                online = fixedPlace != null,
                localIp = ip, rxCount = 0, txCount = 0,
                // 自检中点「开始接收」：固定点仍在注入，接收通道虽已建好但暂不处理数据
                fixedOverride = fixedPlace != null,
                bridging = false,
                rejectedFrames = 0L,
                injectProfile = profile.label
            )
        }
        if (fixedPlace == null) {
            val src = currentInjectSource()
            lastInjectSource = src
            LinkBus.log(
                "注入档案：${profile.label} · 提供者 ${engine.activeProviders.joinToString("/").ifEmpty { "无" }}" +
                    " · 来源 ${src.ifBlank { InjectSource.PLAIN }}"
            )
        }
        if (link == "ble") {
            LinkBus.log("接收端启动（蓝牙 BLE）：房间码 $sid，等待 iPhone 连接")
        } else if (link == "rfcomm") {
            LinkBus.log("接收端启动（蓝牙 RFCOMM）：房间码 $sid，等待发送端连接")
        } else {
            LinkBus.log("接收端启动（局域网）：监听 0.0.0.0:$port，房间码 $sid，本机 $ip")
            LinkBus.log("自动互联：广播 + 网关直探 + 上次发送端单播，正在自动搜索发送端…")
        }
        if (fixedPlace != null) LinkBus.log("固定点仍在注入，暂停接收发送端数据；取消固定点后自动恢复")

        if (isUdp) {
            thread = Thread({ loop() }, "gps-recv").also {
                it.isDaemon = true
                it.start()
            }
        }

        val h = Handler(Looper.getMainLooper())
        outbox?.looper?.quitSafely()
        outboxThread = HandlerThread("gps-recv-send").also { it.start() }
        val out = Handler(outboxThread!!.looper)
        outbox = out
        socket?.let { findLoop(it, out) }
        val ticker = object : Runnable {
            override fun run() {
                if (!running) return
                val rate = windowCount.toFloat()
                windowCount = 0
                val total = received + lost
                val loss = if (total > 0) lost * 100f / total else 0f
                // 暂停接收期间不按帧判在线：链路心跳还在，发送端并未断开
                val online = fixedPlace != null ||
                    (lastPeerAt > 0 && System.currentTimeMillis() - lastPeerAt < 6000)

                // 定位流看门狗：心跳/卫星还在（对端没断），但定位帧停了。
                // 用一次心跳把发送端的最新一帧叫回来，避免帧数永远停在收到的那一帧。
                val locSilentMs =
                    if (lastLocAt > 0) System.currentTimeMillis() - lastLocAt else 0L
                if (fixedPlace == null && lastLocAt > 0 && locSilentMs > 4000) {
                    if (!warnedLocStall) {
                        warnedLocStall = true
                        // 同一个问题两分钟内只提一次，避免刷屏
                        val nowWarn = System.currentTimeMillis()
                        if (nowWarn - lastStallWarnAt > 120_000) {
                            lastStallWarnAt = nowWarn
                            LinkBus.log(stallReason(locSilentMs))
                        }
                    }
                    out.post {
                        sendToPeer(JSONObject().apply {
                            put("v", Protocol.VERSION)
                            put("t", Protocol.T_BEAT)
                            put("sid", sid)
                        })
                    }
                } else if (warnedLocStall) {
                    warnedLocStall = false
                }

                // 断链状态机：1.5s 内线性外推 → 5s 内停在终点保持（bridge）→ 超时原地保持（stale）
                val snapNow = if (fixedPlace == null) predictor.snapshot(SystemClock.elapsedRealtime()) else null
                val newBridge = when {
                    snapNow == null -> 0
                    snapNow.stale -> 2
                    snapNow.bridging -> 1
                    else -> 0
                }
                if (newBridge != bridgeState) {
                    val silentSec = if (lastFrameElapsed > 0)
                        (SystemClock.elapsedRealtime() - lastFrameElapsed) / 1000.0 else 0.0
                    when (newBridge) {
                        1 -> LinkBus.log(
                            "定位帧中断 ${"%.1f".format(silentSec)} 秒，进入断链保持：停在最后位置，5 秒内等待恢复"
                        )
                        2 -> LinkBus.log("超过 5 秒未收到新定位帧：保持最后位置不再移动，等待发送端恢复")
                        else -> if (bridgeState != 0) LinkBus.log("定位帧已恢复，退出断链保持")
                    }
                    bridgeState = newBridge
                }

                // 从系统读回当前定位，和刚注入的值比对 —— 证明注入真的生效了
                val rb = engine.readBack()
                val inj = lastInjected
                val delta = if (rb != null && inj != null) {
                    Geo.distanceMeters(inj.lat, inj.lon, rb.lat, rb.lon)
                } else -1.0

                // 源点年龄 = 发送端生成该帧时它已经老的时长 + 从收到到现在过去的时间
                val baseFrame = lastFrame
                val ageNow = if (baseFrame != null && lastFrameElapsed > 0) {
                    baseFrame.srcAgeMs + (SystemClock.elapsedRealtime() - lastFrameElapsed)
                } else -1L

                LinkBus.update { cur ->
                    // 界面显示"实际注入的位置"，而不是原始帧 —— 两者可能差几米
                    val base = if (inj != null) cur.copy(
                        lat = inj.lat,
                        lon = inj.lon,
                        accuracy = inj.accuracy,
                        altitude = inj.altitude,
                        speed = inj.speed,
                        bearing = inj.bearing
                    ) else cur

                    base.copy(
                        rateHz = rate,
                        lossPercent = loss,
                        online = online,
                        // 帧数每秒重新发布一次：即使某一帧的即时更新被异常吞掉，
                        // 界面也会在 1 秒内自动纠正，不会卡在某个旧值上。
                        fixCount = received,
                        rxCount = whoCount + received,
                        peer = when {
                            fixedPlace != null -> cur.peer
                            lastPeerAddr.isEmpty() -> cur.peer
                            else -> lastPeerAddr
                        },
                        fixAgeMs = ageNow,
                        verifyAvailable = rb != null && inj != null,
                        verifyMock = rb?.isMock ?: false,
                        verifyProvider = rb?.provider ?: "",
                        verifyLat = rb?.lat ?: 0.0,
                        verifyLon = rb?.lon ?: 0.0,
                        verifyDeltaM = delta,
                        bridging = bridgeState == 1,
                        rejectedFrames = predictor.rejectedFrames,
                        injectProfile = engine.effectiveProfile.label
                    )
                }
                // BLE 分片丢帧诊断：计数有增长、且距上次打印超过 5 秒，才写一条，避免刷屏
                ble?.let { b ->
                    val d = b.droppedFrames
                    val t = SystemClock.elapsedRealtime()
                    if (d != lastBleDropped && t - lastBleDropLogAt > 5_000) {
                        lastBleDropped = d
                        lastBleDropLogAt = t
                        LinkBus.log("BLE 丢帧累计 $d")
                    }
                }
                // 详细诊断日志（限时开启）：每 2 秒落一条链路细节，便于排障
                if (fixedPlace == null && Prefs.isVerbose(this@ReceiveService)) {
                    val nowV = SystemClock.elapsedRealtime()
                    if (nowV - lastVerboseAt >= 2000) {
                        lastVerboseAt = nowV
                        LinkBus.log(
                            "详细：帧率 %.0fHz · 丢包 %.1f%% · 在线 %s · 桥接状态 %d · 注入偏差 %.1fm · 拒绝帧 %d · 对端 %s"
                                .format(
                                    java.util.Locale.US, rate, loss,
                                    if (online) "是" else "否", bridgeState,
                                    delta, predictor.rejectedFrames,
                                    lastPeerAddr.ifBlank { "—" }
                                )
                        )
                    }
                }
                h.postDelayed(this, 1000)
            }
        }
        h.postDelayed(ticker, 1000)

        // 主动心跳：即使 LOC 一条都收不到，也让发送端知道接收端还在，别把连接判死
        val beat = object : Runnable {
            override fun run() {
                if (!running) return
                sendToPeer(JSONObject().apply {
                    put("v", Protocol.VERSION)
                    put("t", Protocol.T_BEAT)
                    put("sid", sid)
                })
                out.postDelayed(this, 2000)
            }
        }
        out.postDelayed(beat, 2000)

        // 外推补点：把 1Hz 的输入补成 10Hz 的输出，蓝点才是连续移动的
        val injector = object : Runnable {
            override fun run() {
                if (!running) return
                if (fixedPlace == null) {
                    // 1.5s 预测窗口内按注入频率补点；断链桥接/超时保持期间也继续注入最后位置，
                    // 否则 1Hz 注入模式下一断链地图蓝点就完全停更了
                    val snap = predictor.snapshot(SystemClock.elapsedRealtime())
                    val hold = snap?.bridging == true || snap?.stale == true
                    if (injectIntervalMs < 1000 || hold) {
                        currentPosition()?.let { injectNow(it) }
                    }
                }
                h.postDelayed(this, injectIntervalMs.toLong().coerceAtLeast(50))
            }
        }
        h.postDelayed(injector, injectIntervalMs.toLong())
    }

    // ---------------------------------------------------------------- 插值注入

    /**
     * 收到新帧：交给预测引擎做跳变拒绝与残差计算。
     *
     * 残差 = 旧帧外推到此刻的位置 - 新帧位置，400ms 内线性衰减到 0；
     * 跳变帧（移动中偏离预测位置 > 150m）会被拒绝，保持原有轨迹不被拉飞。
     *
     * @return true = 帧被接受；false = 判定为跳变帧已忽略
     */
    private fun onFrame(f: LocationFrame): Boolean {
        val now = SystemClock.elapsedRealtime()
        val result = predictor.onFrame(f.lat, f.lon, f.speed, f.bearing, f.accuracy, now, f.srcAgeMs)
        if (!result.accepted) {
            if (now - lastRejectLogAt > 1000) {
                lastRejectLogAt = now
                LinkBus.log(
                    "检测到跳变帧（偏离预测位置 ${"%.0f".format(result.jumpMeters)} 米），已忽略并保持原轨迹"
                )
            }
            return false
        }
        // 断链判定阈值随实际帧间隔自适应：正常 1Hz 为 3.5 秒；源较慢（如 2~2.5 秒一帧）时放宽到最多 4.5 秒，
        // 让「偶发晚到 / 单帧丢失」不再触发运行中与断链保持来回闪
        if (lastFrameElapsed > 0L) {
            val gap = now - lastFrameElapsed
            if (gap in 100L..8000L) {
                frameGapEmaMs = frameGapEmaMs * 0.7 + gap * 0.3
            }
        }
        if (Prefs.loadBridgeEnabled(this)) {
            predictor.bridgeAfterMs = (frameGapEmaMs * 2.0).toLong()
                .coerceIn(bridgeAfterMinMs, bridgeAfterMaxMs)
        }
        // 轨迹记录：开关打开时自动开始，逐帧落盘，便于离线复现
        if (Prefs.loadTrackEnabled(this)) {
            if (!TrackRecorder.isRecording) {
                TrackRecorder.start(this)?.let { LinkBus.log("开始记录轨迹：${it.name}") }
            }
            TrackRecorder.appendFrame(f)
        }
        lastFrame = f
        lastFrameElapsed = now
        return true
    }

    /** 当前应该注入的位置：由预测引擎给出有界外推 / 断链保持 / 残差平滑后的结果 */
    private fun currentPosition(): LocationFrame? {
        val base = lastFrame ?: return null
        val now = SystemClock.elapsedRealtime()
        val snap = predictor.snapshot(now) ?: return base
        return base.copy(
            lat = snap.lat,
            lon = snap.lon,
            speed = snap.speed,
            bearing = snap.bearing,
            srcAgeMs = snap.srcAgeMs
        )
    }

    private fun injectNow(f: LocationFrame, logOk: Boolean = false) {
        try {
            val src = currentInjectSource()
            if (engine.inject(f, satStats)) {
                lastInjected = f
                failStreak = 0
                val provider = engine.activeProviders.joinToString("/").ifEmpty { "未知" }
                noteInjectSource(src)
                if (!loggedFirstInject) {
                    loggedFirstInject = true
                    LinkBus.log(
                        "注入开始 · ${if (src.isNotBlank()) "$src · " else ""}provider=$provider · 坐标 (${fmt6(f.lat)}, ${fmt6(f.lon)})"
                    )
                }
                // 每次收到新帧并注入成功都写一条「注入成功 OK」（Root 模式带注入来源）；10Hz 外推补点与固定点循环不写，避免刷屏
                if (logOk) {
                    LinkBus.log(TelemetryLog.injectOk(provider, f.lat, f.lon, f.accuracy, src))
                }
                return
            }
            // 注入失败：把 engine 记下的具体 provider 与异常一起抛给日志；Root 模式标明是哪种注入失败
            noteInjectSource(src)
            logOnce(
                if (src.isNotBlank()) "${src}失败：${engine.lastError ?: "未知原因"}"
                else "注入失败：${engine.lastError ?: "未知原因"}"
            )
            failStreak++
            if (failStreak >= 10) {
                failStreak = 0
                val now = SystemClock.elapsedRealtime()
                // 重建最多 10 秒一次：授权没恢复时不能每秒重建一次刷日志
                if (now - lastRebuildAt > 10_000) {
                    lastRebuildAt = now
                    LinkBus.log("模拟位置被系统回收，正在尝试重建 provider")
                    try {
                        // Shell 通道兜底：普通注入连续失败且开启增强时，先用 Shizuku 修复授权与定位模式
                        if (Prefs.loadShizukuEnabled(this) && Prefs.loadShizukuFallback(this)) {
                            val fb = ShizukuOps.shellFallbackRepair(this)
                            if (fb.isNotBlank()) LinkBus.log(fb)
                        }
                        if (Prefs.loadRootEnabled(this) && RootHelper.isGranted()) {
                            if (RootOps.grantMockLocation(packageName, 3000L) == true) {
                                LinkBus.log("Root：已重新授予模拟位置权限")
                            }
                        }
                        prepareEngine()
                        // 重建后允许同一条失败信息再次记录，便于后续排查
                        lastError = ""
                        loggedFirstInject = false
                        LinkBus.log("provider 重建成功：${engine.activeProviders.joinToString("/")}")
                    } catch (t: Throwable) {
                        logOnce("重建 provider 失败：${t.message ?: "未知错误"}，请重新授予模拟位置权限")
                    }
                }
            }
        } catch (t: Throwable) {
            // 单帧注入异常不能冒泡到接收 loop（那里会 sleep 200ms，连带丢后续包）
            val src = currentInjectSource()
            logOnce(if (src.isNotBlank()) "${src}异常：${t.message}" else "单帧注入失败：${t.message}")
        }
    }

    /** 当前注入来源：普通 / Root 注入 / Root + 模块注入（模块已接入卫星镜像时） */
    private fun currentInjectSource(): String =
        InjectSource.label(
            rootEnabled = Prefs.loadRootEnabled(this),
            rootGranted = RootHelper.isGranted(),
            moduleActive = SatMirrorServer.isModuleOnline()
        )

    /** 注入来源发生变化（如模块中途接入 / 断开）时写一条日志，便于确认当前是哪种注入在生效 */
    private fun noteInjectSource(src: String) {
        if (src == lastInjectSource) return
        val prev = lastInjectSource
        lastInjectSource = src
        if (prev.isBlank() && src.isBlank()) return
        val now = src.ifBlank { InjectSource.PLAIN }
        val lead = if (prev.isBlank()) "注入来源：$now" else "注入来源切换为：$now"
        LinkBus.log(
            lead + if (src == InjectSource.ROOT_MODULE) "（LSPosed 模块已接入，isMock 已隐藏、卫星数据已同步）" else ""
        )
    }

    /** 坐标日志统一保留 6 位小数，和界面上的显示精度一致 */
    private fun fmt6(v: Double): String = String.format(java.util.Locale.US, "%.6f", v)

    private fun stopAll() {
        // clearFixed 里已经停过一次，onDestroy 再来一次时直接返回：
        // 重复执行会清掉发送端正在显示的状态，日志也会重复
        if (!running && socket == null && bt == null && fixedPlace == null) return
        running = false
        fixedTicker?.let { handler.removeCallbacks(it) }
        fixedTicker = null
        stopVerifyTicker()
        fixedPlace = null
        releaseWakeLock()
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
        try {
            beaconSocket?.close()
        } catch (_: Throwable) {
        }
        beaconSocket = null
        beaconThread = null
        outbox?.removeCallbacksAndMessages(null)
        outboxThread?.quitSafely()
        outbox = null
        outboxThread = null
        senderKnowsMe = false
        findCount = 0
        thread = null
        bt?.stop()
        bt = null
        ble?.stop()
        ble = null
        try {
            engine.release()
        } catch (_: Throwable) {
        }
        // 停止接收：清空卫星快照并通知模块清掉伪装的卫星数据；镜像服务保留，模块接入状态不闪断
        try {
            SatMirrorServer.clearSatellites()
        } catch (_: Throwable) {
        }
        lastInjectSource = ""
        // 退出前把系统定位模式还原：否则用户关了应用，手机还停在「仅 GPS」，
        // 室内没有卫星信号时会表现为「完全定不了位」，很容易被当成故障
        try {
            if (MockLocationEngine.fusedDisabledByUs) {
                val ok = engine.restoreFusedLocationAny()
                LinkBus.log(
                    when (ok) {
                        true -> "已恢复系统高精度定位（location_mode=3）"
                        false -> "恢复高精度定位失败，请手动在设置中开启"
                        else -> "Shizuku / Root 均不可用，无法恢复定位模式，请手动检查系统定位设置"
                    }
                )
            }
        } catch (_: Throwable) {
        }
        // Shizuku 增强：恢复启动时关闭的 WLAN/蓝牙扫描开关
        try {
            val scanMsg = ShizukuOps.restoreScans(this)
            if (scanMsg.isNotBlank()) LinkBus.log(scanMsg)
        } catch (_: Throwable) {
        }
        lastFrame = null
        lastInjected = null
        lastFrameElapsed = 0
        selfTestMode = null
        satStats = SatStats.EMPTY
        // 下次启动重新打“注入开始”，失败计数也归零
        loggedFirstInject = false
        failStreak = 0
        lastRebuildAt = 0L
        predictor.reset()
        bridgeState = 0
        lastRejectLogAt = 0L
        if (TrackRecorder.isRecording) {
            LinkBus.log("轨迹已保存：${TrackRecorder.currentFile?.name ?: ""}")
            TrackRecorder.stop()
        }
        // 发送端还开着时，本服务只负责模拟定位，停掉的只是注入，别把发送会话的状态一并清空
        val senderAlive = LinkBus.status.role == Role.SENDER && LinkBus.status.running
        if (senderAlive) {
            LinkBus.update {
                it.copy(
                    fixedName = "", fixedOverride = false,
                    verifyAvailable = false, verifyMock = false,
                    verifyDeltaM = -1.0, verifyProvider = "",
                    bridging = false
                )
            }
        } else {
            LinkBus.update {
                it.copy(
                    running = false, role = Role.NONE, peer = "", online = false,
                    rateHz = 0f, lossPercent = 0f, lat = 0.0, lon = 0.0, fixCount = 0,
                    verifyAvailable = false, verifyDeltaM = -1.0, verifyProvider = "",
                    bridging = false, rejectedFrames = 0L, injectProfile = ""
                )
            }
            LinkBus.log("接收端已停止，模拟位置已撤销")
        }
    }

    private fun loop() {
        val s = socket ?: return
        val buf = ByteArray(Protocol.MAX_PACKET)
        while (running) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                handle(pkt)
            } catch (e: SocketTimeoutException) {
                checkPeerAlive()
            } catch (t: Throwable) {
                if (running) {
                    logOnce("接收异常：${t.message}")
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
    }

    /**
     * 发现通道。
     *
     * 两个职责：
     *  1. 在固定发现端口上收 WHO，业务端口被改过也能被找到；
     *  2. 还没学到发送端时，周期性往各网段广播 FIND，反过来去找发送端。
     *
     * 业务端口恰好就是发现端口时（默认 7007 的情况），复用同一个 socket，
     * 避免同端口二次绑定。
     */
    private fun startBeacon() {
        if (listenPort == Protocol.DISCOVERY_PORT) {
            beaconSocket = null
        } else {
            beaconSocket = try {
                DatagramSocket(Protocol.DISCOVERY_PORT).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1000
                }
            } catch (t: Throwable) {
                LinkBus.log("发现端口 ${Protocol.DISCOVERY_PORT} 未能绑定：${t.message}")
                null
            }
        }

        val s = beaconSocket ?: return
        beaconThread = Thread({
            val buf = ByteArray(Protocol.MAX_PACKET)
            while (running) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    s.receive(pkt)
                    val o = parse(String(pkt.data, 0, pkt.length, Charsets.UTF_8)) ?: continue
                    // 发现端口上只处理寻找类报文，业务数据照旧走业务端口
                    if (o.optString("t") == Protocol.T_WHO) {
                        handleMessage(o, pkt.address, pkt.port) { body ->
                            reply(pkt.address, pkt.port, body)
                        }
                    }
                } catch (_: SocketTimeoutException) {
                } catch (t: Throwable) {
                    if (running) {
                        try {
                            Thread.sleep(200)
                        } catch (_: InterruptedException) {
                        }
                    }
                }
            }
        }, "gps-recv-beacon").also {
            it.isDaemon = true
            it.start()
        }
    }

    /** 接收端先启动时，主动广播 FIND；学到发送端后停止，省电也少扰民 */
    private fun findLoop(s: DatagramSocket, h: Handler) {
        val step = object : Runnable {
            override fun run() {
                if (!running) return
                if (!senderKnowsMe) {
                    findCount++
                    val payload = JSONObject().apply {
                        put("v", Protocol.VERSION)
                        put("t", Protocol.T_FIND)
                        put("sid", sid)
                        put("port", listenPort)
                        put("name", Build.MODEL ?: "android")
                    }.toString().toByteArray(Charsets.UTF_8)

                    // 已知发送端 IP（扫码/手填/上次记住的）时直接单播，AP 隔离下广播会被路由器丢掉
                    val manual = manualHost.takeIf { it.isNotBlank() }?.let {
                        try {
                            InetAddress.getByName(it)
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (manual != null) {
                        for (p in discoveryPorts()) {
                            try {
                                s.send(DatagramPacket(payload, payload.size, manual, p))
                            } catch (_: Throwable) {
                            }
                        }
                        // 每隔一轮仍广播一次兜底：发送端 DHCP 换了 IP 时还能重新找回
                        if (findCount % 2 == 0L) {
                            for (addr in localBroadcasts()) {
                                for (p in discoveryPorts()) {
                                    try {
                                        s.send(DatagramPacket(payload, payload.size, addr, p))
                                    } catch (_: Throwable) {
                                    }
                                }
                            }
                        }
                    } else {
                        for (addr in localBroadcasts()) {
                            for (p in discoveryPorts()) {
                                try {
                                    s.send(DatagramPacket(payload, payload.size, addr, p))
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                }
                // 还没找到发送端时 1.2 秒一轮（更快建链），找到后停止广播省电
                h.postDelayed(this, 1200)
            }
        }
        h.postDelayed(step, 300)
    }

    private fun handle(pkt: DatagramPacket) {
        val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
        val o = parse(text) ?: return
        handleMessage(o, pkt.address, pkt.port) { body -> reply(pkt.address, pkt.port, body) }
    }

    /** 蓝牙链路上来的一行 JSON */
    /**
     * 定位帧静默的真实原因。
     *
     * 之前统一写"已请求发送端补发"，但 iOS 端收到心跳只计数、不补发，
     * 这句话会让人以为马上会恢复。这里按实际收到的数据量分三种情况说清楚。
     */
    private fun stallReason(silentMs: Long): String {
        val sec = silentMs / 1000
        if (link != "ble") return "$sec 秒没有新的定位帧，已请求发送端补发"

        val b = ble ?: return "$sec 秒没有新的定位帧"
        return when {
            b.packetCount == 0L ->
                "$sec 秒没有定位帧：蓝牙链路正常但没有数据发来，发送端在室内或信号弱时通常拿不到定位结果"

            b.droppedFrames > 0L ->
                "$sec 秒没有定位帧：收到 ${b.packetCount} 个分片但只拼成 ${b.frameCount} 帧，" +
                    "有 ${b.droppedFrames} 帧因分片不齐被丢弃，通常是信号弱导致发送端的上一个帧还没发完就被新帧替换"

            else ->
                "$sec 秒没有定位帧：已收到 ${b.packetCount} 个分片、拼成 ${b.frameCount} 帧，等待发送端的新定位"
        }
    }

    private fun handleBtLine(text: String) {
        val o = parse(text) ?: return
        handleMessage(o, null, 0) { body ->
            bt?.write(body.toString().toByteArray(Charsets.UTF_8))
        }
    }

    /** BLE 收到的整帧走与 RFCOMM 完全相同的处理，只有回包出口不同 */
    private fun handleBleLine(text: String) {
        val o = parse(text) ?: return
        handleMessage(o, null, 0) { body ->
            ble?.write(body.toString().toByteArray(Charsets.UTF_8))
        }
    }

    private fun parse(text: String): JSONObject? = try {
        JSONObject(text)
    } catch (t: Throwable) {
        null
    }

    /** UDP 与蓝牙共用的报文处理。from 为 null 表示走蓝牙。 */
    private fun handleMessage(
        o: JSONObject,
        from: InetAddress?,
        fromPort: Int,
        respond: (JSONObject) -> Unit
    ) {
        when (o.optString("t")) {
            Protocol.T_WHO -> {
                // 房间码不一致不再拒绝：以发送端房间码为准自动对齐，实现无需手改的自动连接
                if (!adoptSenderRoomCode(o.optString("sid"), from?.hostAddress ?: "蓝牙")) return
                whoCount++
                if (from != null) {
                    senderAddr = from
                    // WHO 里声明的是发送端的 UDP 端口；没有就退回报文源端口
                    senderPort = o.optInt("port", fromPort).takeIf { it in 1024..65535 } ?: fromPort
                    senderKnowsMe = true
                    from.hostAddress?.let { rememberSender(it) }
                }
                if (!warnedWho) {
                    warnedWho = true
                    LinkBus.log("收到发送端广播：${from?.hostAddress ?: "蓝牙"}，已应答")
                }
                LinkBus.update { it.copy(peer = from?.hostAddress ?: it.peer) }
                respond(JSONObject().apply {
                    put("v", Protocol.VERSION)
                    put("t", Protocol.T_HERE)
                    put("sid", sid)
                    put("port", listenPort)
                    put("name", Build.MODEL ?: "android")
                })
            }

            // 发送端回应了我们的 FIND：记下地址与端口，之后就能直接发心跳
            Protocol.T_SEND -> {
                if (!adoptSenderRoomCode(o.optString("sid"), from?.hostAddress ?: "蓝牙")) return
                if (from != null) {
                    senderAddr = from
                    senderPort = o.optInt("port", fromPort).takeIf { it in 1024..65535 } ?: fromPort
                    senderKnowsMe = true
                    lastPeerAddr = from.hostAddress ?: lastPeerAddr
                    from.hostAddress?.let { rememberSender(it) }
                }
                if (findCount > 0 || !warnedWho) {
                    warnedWho = true
                    LinkBus.log("已找到发送端：${from?.hostAddress ?: "蓝牙"}:$senderPort")
                }
                LinkBus.update { it.copy(peer = from?.hostAddress ?: it.peer) }
            }

            Protocol.T_LOC -> {
                // 固定点注入期间暂停接收：帧直接丢弃，不计帧、不回执、不刷坐标。
                // 丢弃而不是缓存，是为了恢复时立刻用最新一帧，而不是回放积压的旧点。
                if (fixedPlace != null) return
                if (o.optString("sid") != sid) {
                    if (!adoptSenderRoomCode(o.optString("sid"), from?.hostAddress ?: "蓝牙")) return
                }
                // 单帧解析失败（例如字段为 JSON null 时 getDouble 抛异常）只丢这一帧：
                // 异常不能冒泡到 loop 级 catch，那里会 sleep 200ms 连带丢掉后续包
                val parsed = try {
                    LocationFrame.fromJson(o)
                } catch (e: Exception) {
                    logOnce("单帧解析失败：${e.message}")
                    null
                }
                val frame = parsed ?: return
                val accepted = onFrame(frame)

                val seq = o.optLong("seq", 0L)
                if (expectedSeq >= 0 && seq > expectedSeq + 1) {
                    lost += seq - expectedSeq - 1
                }
                expectedSeq = seq

                val nowLoc = System.currentTimeMillis()
                lastPeerAt = nowLoc
                lastLocAt = nowLoc
                warnedLocStall = false
                if (from != null) {
                    val host = from.hostAddress ?: ""
                    lastPeerAddr = host
                    senderAddr = from
                    senderPort = fromPort
                    senderKnowsMe = true
                    // 记住最近成功发送数据的发送端，下次启动接收时自动重连
                    if (host.isNotBlank()) rememberSender(host)
                }
                if (!accepted) {
                    // 跳变帧：不计帧、不注入、不刷坐标，但仍回执让发送端知道包已到达
                    respond(JSONObject().apply {
                        put("v", Protocol.VERSION)
                        put("t", Protocol.T_ACK)
                        put("sid", sid)
                        put("port", listenPort)
                        put("echo", o.optLong("tms", 0L))
                    })
                    return
                }
                received++
                windowCount++
                if (received == 1L) {
                    LinkBus.log("收到第一帧定位：${from?.hostAddress ?: "蓝牙"}（seq=$seq）")
                }

                // 收到就立刻注入一次，保证零延迟；两次帧之间的补点由 injector 定时器负责。
                // 新帧注入成功写一条「注入成功 OK」日志（补点定时器不逐条写）
                injectNow(frame, logOk = true)

                LinkBus.update {
                    it.copy(
                        peer = if (from != null) lastPeerAddr else it.peer,
                        online = true,
                        lat = frame.lat,
                        lon = frame.lon,
                        accuracy = frame.accuracy,
                        altitude = frame.altitude,
                        speed = frame.speed,
                        bearing = frame.bearing,
                        fixAgeMs = frame.srcAgeMs,
                        fixCount = received,
                        rxCount = whoCount + received,
                        bridging = false
                    )
                }
                // 通知栏 1Hz 刷新太费电，5 秒更新一次就够
                val now = System.currentTimeMillis()
                if (now - lastNotifAt > 5000) {
                    lastNotifAt = now
                    val src = if (from != null) lastPeerAddr else "蓝牙"
                    updateNotification("正在接收 $src · 注入 ${1000 / injectIntervalMs} Hz")
                }

                // 回执里带上发送端自己的时间戳，让发送端用同一时钟算 RTT（避开两台设备的时钟偏差）
                respond(JSONObject().apply {
                    put("v", Protocol.VERSION)
                    put("t", Protocol.T_ACK)
                    put("sid", sid)
                    // 带上接收端真正监听的端口，发送端据此纠正目的端口
                    put("port", listenPort)
                    put("echo", o.optLong("tms", 0L))
                })
            }

            Protocol.T_SAT -> {
                // 同定位帧：暂停接收期间卫星快照也一并丢弃
                if (fixedPlace != null) return
                if (o.optString("sid") != sid) return
                val list = SatWire.decode(o)
                satStats = SatWire.stats(list)
                // 同步给本地卫星镜像（LSPosed 模块据此伪装 GnssStatus，让 GPS Test / 导航看到真实卫星）
                if (list.isNotEmpty()) SatMirrorServer.publish(o.toString())
                lastPeerAt = System.currentTimeMillis()
                if (from != null) {
                    senderAddr = from
                    senderPort = fromPort
                }
                LinkBus.emitSatellites(list, from?.hostAddress ?: "蓝牙")
                LinkBus.update {
                    it.copy(
                        satUsed = list.count { sat -> sat.usedInFix },
                        satTotal = list.size
                    )
                }
            }
        }
    }

    /**
     * 房间码不一致自动对齐：以发送端的房间码为准（发送端广播/回执里携带 sid），
     * 写入偏好并立即更新内存中的 sid，使双方无需手工改房间码就能自动连上。
     */
    private fun adoptSenderRoomCode(incomingSid: String, source: String): Boolean {
        val clean = incomingSid.trim()
        if (clean.isBlank() || clean.length > 64) return false
        if (clean == sid) return true
        val old = sid
        sid = clean
        val cfg = Prefs.loadSend(this)
        Prefs.saveReceive(this, port, sid)
        Prefs.saveSend(this, cfg.host, port, sid, cfg.intervalMs)
        LinkBus.log("房间码不一致（本机 $old / 发送端 $clean），已自动对齐为发送端房间码，正在自动连接…")
        return true
    }

    /** 记录最近一次握手的发送端 IP，供下次启动自动重连；只在变化时落盘 */
    private fun rememberSender(host: String) {
        if (host.isBlank()) return
        if (host != Prefs.loadLastSender(this)) {
            Prefs.saveLastSender(this, host)
            LinkBus.log("已记住发送端地址：$host（下次接收自动重连）")
        }
        Prefs.addRecentHost(this, host)
    }

    /** 发送端可能监听的端口：固定发现端口 + 用户填的业务端口，去重 */
    private fun discoveryPorts(): List<Int> {
        val out = LinkedHashSet<Int>()
        out.add(Protocol.DISCOVERY_PORT)
        if (port in 1024..65535) out.add(port)
        return out.toList()
    }

    /** 子网定向广播优先于全网广播：手机同时开着蜂窝时，全网广播可能从移动网络漏出去 */
    /**
     * 自动发现目标：子网广播 + 网关直探（手机/车机热点主机）+ 全网广播兜底，
     * 由 NetInfo.probeTargets 统一计算，已排除蜂窝网卡。
     */
    private fun localBroadcasts(): List<InetAddress> = NetInfo.probeTargets()

    /** 主动发给发送端（心跳用），蓝牙和 UDP 都能走 */
    private fun sendToPeer(body: JSONObject): Boolean {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        if (link == "ble") return ble?.write(bytes) == true
        if (link == "rfcomm") return bt?.write(bytes) == true

        val addr = senderAddr ?: return false
        if (senderPort <= 0) return false
        return try {
            socket?.send(DatagramPacket(bytes, bytes.size, addr, senderPort))
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun reply(addr: InetAddress, port: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        try {
            socket?.send(DatagramPacket(bytes, bytes.size, addr, port))
        } catch (_: Throwable) {
        }
    }

    private fun checkPeerAlive() {
        // 固定点注入期间接收已暂停，不能因为"没收到帧"就把发送端判成断开
        if (fixedPlace != null) return
        val now = System.currentTimeMillis()
        if (lastPeerAt > 0 && now - lastPeerAt > 5000) {
            lastPeerAt = 0
            // 发送端可能换了地址（热点重连、路由器重新分配 IP），
            // 重新进入「主动找发送端」状态，而不是一直对着旧地址发心跳
            senderKnowsMe = false
            LinkBus.update { it.copy(peer = "", online = false) }
            LinkBus.log("发送端已断开（5 秒没有收到定位帧），正在重新搜索")
            updateNotification("等待发送端…")
        }
        // 从头到尾一个包都没收到，基本可以断定是网络层不通，直接给排查提示
        if (!warnedSilent && whoCount == 0L && received == 0L && now - startedAt > 15_000) {
            warnedSilent = true
            LinkBus.log("15 秒内没有收到任何数据包")
            LinkBus.log("→ 两台设备是否连同一个 Wi-Fi？路由器是否开了 AP 隔离？")
            LinkBus.log("→ 可在发送端手动填接收端 IP：${NetInfo.localIpv4()}:$port")
        }
    }

    private fun logOnce(msg: String) {
        if (msg != lastError) {
            lastError = msg
            LinkBus.log(msg)
        }
    }
}
