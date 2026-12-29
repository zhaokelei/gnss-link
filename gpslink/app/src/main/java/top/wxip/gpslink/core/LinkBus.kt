package top.wxip.gpslink.core

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

enum class Role { NONE, SENDER, RECEIVER }

/** 给界面看的运行状态快照 */
data class LinkStatus(
    val running: Boolean = false,
    val role: Role = Role.NONE,
    val peer: String = "",
    val online: Boolean = false,
    val localIp: String = "",
    val fixCount: Long = 0,
    val rateHz: Float = 0f,
    val rttMs: Long = -1L,
    val lossPercent: Float = 0f,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    /** 定位详情 */
    val accuracy: Float = 0f,
    val altitude: Double = 0.0,
    val speed: Float = 0f,
    val bearing: Float = -1f,
    /** 源点年龄：这一帧数据从 GPS 产生到现在过了多久（毫秒），-1 表示未知 */
    val fixAgeMs: Long = -1L,
    /** 已收 / 已发包总数，排障用 */
    val rxCount: Long = 0,
    val txCount: Long = 0,
    /** 正在注入的固定点名称；空串表示没有固定点注入，走正常接收 */
    val fixedName: String = "",
    /** 固定点注入是否让接收处于暂停状态（链路还在，但发送端数据不再处理） */
    val fixedOverride: Boolean = false,
    /** 定位校验：从系统读回的当前定位 */
    val verifyAvailable: Boolean = false,
    val verifyMock: Boolean = false,
    val verifyProvider: String = "",
    val verifyLat: Double = 0.0,
    val verifyLon: Double = 0.0,
    val verifyDeltaM: Double = -1.0,
    /** NMEA 输出：0 表示未开启 */
    val nmeaPort: Int = 0,
    /** 当前连上 NMEA 端口的客户端数量 */
    val nmeaClients: Int = 0,
    /** 断链桥接中：定位帧已中断，正在 5 秒窗口内保持最后位置，避免蓝点停摆/漂移 */
    val bridging: Boolean = false,
    /** 被预测引擎判定为跳变并拒绝的帧数，排障用 */
    val rejectedFrames: Long = 0,
    /** 当前生效的注入档案 key（auto / gps_only / standard / no_gnss / fused） */
    val injectProfile: String = "",
    /** 参与定位解算的卫星数 / 可见卫星数（悬浮窗与首页指标用） */
    val satUsed: Int = 0,
    val satTotal: Int = 0
)

/**
 * 服务与界面之间的极简事件总线。
 *
 * 刻意不用 LiveData / Flow / 广播：这里只有一个进程、一个界面，
 * 用回调 + 主线程 Handler 最少依赖、最少坑。
 */
object LinkBus {

    interface Observer {
        fun onStatus(status: LinkStatus)
        fun onLog(line: String)

        /** 接收端收到发送端发来的卫星快照 */
        fun onRemoteSatellites(list: List<SatInfo>, from: String) = Unit
    }

    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<Observer>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Volatile
    var status: LinkStatus = LinkStatus()
        private set

    fun add(o: Observer) {
        observers.addIfAbsent(o)
        val s = status
        main.post { o.onStatus(s) }
    }

    fun remove(o: Observer) {
        observers.remove(o)
    }

    @Synchronized
    fun update(block: (LinkStatus) -> LinkStatus) {
        status = block(status)
        val s = status
        main.post { observers.forEach { it.onStatus(s) } }
    }

    @Synchronized
    fun reset() {
        status = LinkStatus()
        val s = status
        main.post { observers.forEach { it.onStatus(s) } }
    }

    fun log(msg: String) {
        // SimpleDateFormat 非线程安全：发送线程、接收线程与主线程都会调用 log()，必须同步格式化
        val stamp = synchronized(fmt) { fmt.format(Date()) }
        val line = stamp + "  " + msg
        main.post { observers.forEach { it.onLog(line) } }
    }

    fun emitSatellites(list: List<SatInfo>, from: String) {
        main.post { observers.forEach { it.onRemoteSatellites(list, from) } }
    }
}
