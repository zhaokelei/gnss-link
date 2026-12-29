package top.wxip.gpslink.core

import kotlin.math.cos
import kotlin.math.sin

/**
 * 有界预测 + 断链桥接引擎。
 *
 * 接收端每秒才收到一帧真实定位，而注入循环需要 10Hz 的输出，所以两帧之间必须外推。
 * 旧实现（ReceiveService 里的 extrapolate）只会线性外推 1.5 秒、没有跳变过滤、
 * 也分不清「短暂断链」和「发送端停摆」，这里把相关状态机统一收口：
 *
 *  1. 有界预测：沿最后一帧的 speed/bearing 最多外推 [maxPredictMs]，到顶就停在终点，不再继续漂。
 *  2. 断链桥接：外推封顶（[maxPredictMs]）后先停在终点，静默超过 [bridgeAfterMs] 才标记
 *     bridging（默认等于 maxPredictMs，接收端放宽到 3.5~4.5 秒自适应）；超过 [bridgeMaxMs]
 *     仍保持该位置，改为标记 stale。
 *  3. 跳变拒绝：旧帧在移动（speed >= [minSpeed]）且新帧偏离「旧帧外推到新帧时刻的位置」
 *     超过 [jumpRejectMeters] 时视为 GPS 跳点，整帧丢弃、不污染基准；旧帧静止时的瞬移、
 *     以及旧帧已超出预测窗口（桥接 / 停摆后重新上线）的新帧一律接受。
 *  4. 残差平滑：接受新帧时若旧帧还能外推，把「预测位置 - 新帧位置」的差记成残差，
 *     按 [residualDecayMs] 线性衰减后叠加到输出上，注入点从预测位置平滑滑回真实帧；
 *     跳变达到 100 米时不记残差（沿用旧实现 v1.3.19 的语义）。
 *
 * 纯逻辑类：只依赖 [Geo] 与 kotlin.math，不引用任何 android.* / org.json 类型，可直接跑纯 JVM 单测。
 * 非线程安全：调用方保证在单线程（主线程 Handler 或接收线程）内使用。
 *
 * @param maxPredictMs 单帧可外推的最长时间（毫秒），到顶后停在终点，不再继续漂
 * @param bridgeMaxMs 断链桥接的最长时间（毫秒），超过后标记 stale
 * @param residualDecayMs 残差线性衰减时长（毫秒）
 * @param minSpeed 低于该速度（m/s）视为静止：不外推、不做跳变拒绝、不记残差
 * @param jumpRejectMeters 移动中允许的最大跳变距离（米），超过则拒帧
 */
class PredictionEngine(
    val maxPredictMs: Long = 1500L,
    val bridgeMaxMs: Long = 5000L,
    val residualDecayMs: Long = 400L,
    val minSpeed: Float = 0.5f,
    val jumpRejectMeters: Double = 150.0
) {

    /** 某一时刻应注入的位置与状态 */
    data class Snapshot(
        val lat: Double,
        val lon: Double,
        val speed: Float,
        val bearing: Float,
        val srcAgeMs: Long,
        /** 距上一帧超过 maxPredictMs 但在 bridgeMaxMs 以内：停在预测终点，速度视为 0 */
        val bridging: Boolean,
        /** 距上一帧超过 bridgeMaxMs：发送端疑似停摆，位置冻结在预测终点 */
        val stale: Boolean
    )

    /** [onFrame] 的处理结果，便于调用方打日志 / 计数 */
    data class FrameResult(
        val accepted: Boolean,
        /** 新帧与「旧帧外推位置」的距离（米）；无旧帧或旧帧静止时为 0 */
        val jumpMeters: Double,
        /** 本次是否基于旧帧做了外推（据此判断残差是否有意义） */
        val predicting: Boolean,
        /** 本次写入的残差大小（米），未写入为 0 */
        val residualMeters: Double
    )

    /** 是否收到过至少一帧（lastFrameAtMs 恰好为 0 时也以本标记为准） */
    var hasFrame: Boolean = false
        private set

    /** 最近一次被接受的真实帧的时间（调用方传入的单调时钟，毫秒） */
    var lastFrameAtMs: Long = 0L
        private set

    /** 累计被跳变拒绝丢弃的帧数 */
    var rejectedFrames: Long = 0L
        private set

    /**
     * 距上一帧超过多少毫秒才判定「断链保持」（bridging）。
     *
     * 与外推窗口 [maxPredictMs] 解耦：外推到顶后先原地停住（无感），
     * 只有静默超过这个阈值才亮「断链保持」告警。默认等于 [maxPredictMs] 保持旧语义；
     * 接收端会把它放宽到 3.5~4.5 秒（随实际帧间隔自适应），避免 1Hz 发送时
     * 单帧丢失或系统调度抖动就反复在「运行中 / 断链保持」之间闪烁。
     */
    var bridgeAfterMs: Long = maxPredictMs

    // ---- 基准帧 ----
    private var baseLat = 0.0
    private var baseLon = 0.0
    private var baseSpeed = 0f
    private var baseBearing = 0f
    private var baseSrcAgeMs = 0L

    // ---- 残差：以经纬度差（度）存储，与旧实现 offsetLat / offsetLon 一致 ----
    private var offLat = 0.0
    private var offLon = 0.0
    private var residualSetAtMs = 0L

    /** 清空所有状态：基准帧、残差、拒帧计数、时间戳全部归零 */
    fun reset() {
        hasFrame = false
        lastFrameAtMs = 0L
        rejectedFrames = 0L

        baseLat = 0.0
        baseLon = 0.0
        baseSpeed = 0f
        baseBearing = 0f
        baseSrcAgeMs = 0L

        offLat = 0.0
        offLon = 0.0
        residualSetAtMs = 0L
    }

    /**
     * 当前应注入的位置；从未收到帧时返回 null。
     *
     * 纯查询，不修改内部状态（残差的过期只通过 decay 系数体现，不在这里清理）。
     */
    fun snapshot(nowMs: Long): Snapshot? {
        if (!hasFrame) return null
        val elapsed = (nowMs - lastFrameAtMs).coerceAtLeast(0L)

        if (elapsed <= maxPredictMs) {
            // 预测窗口内：沿基准帧外推（时长封顶 maxPredictMs），再叠加正在衰减的残差
            val p = basePositionAt(elapsed)
            val scale = residualScale(nowMs)
            val lat = if (scale == 0.0) p.lat else p.lat + offLat * scale
            val lon = if (scale == 0.0) p.lon else p.lon + offLon * scale
            return Snapshot(
                lat = lat,
                lon = lon,
                speed = baseSpeed,
                bearing = baseBearing,
                srcAgeMs = baseSrcAgeMs + elapsed,
                bridging = false,
                stale = false
            )
        }

        // 超过预测窗口：停在封顶终点，不继续漂、不叠加残差，速度视为 0。
        // 静默时长先落在 (maxPredictMs, bridgeAfterMs] 的宽限区间：位置停住但不亮断链告警；
        // 超过 bridgeAfterMs 才开始 bridging，超过 bridgeMaxMs 转为 stale。
        val p = basePositionAt(maxPredictMs)
        val bridging = elapsed > bridgeAfterMs && elapsed <= bridgeMaxMs
        return Snapshot(
            lat = p.lat,
            lon = p.lon,
            speed = 0f,
            bearing = baseBearing,
            srcAgeMs = baseSrcAgeMs + elapsed,
            bridging = bridging,
            stale = elapsed > bridgeMaxMs
        )
    }

    /**
     * 输入一帧真实数据；[timeMs] 使用单调时钟（毫秒）。
     *
     * [accuracy] 是原始帧自带的定位精度，仅随帧透传保留在签名里方便调用方直接传 LocationFrame 全字段，
     * 当前不参与预测 / 拒帧决策。
     */
    @Suppress("UNUSED_PARAMETER")
    fun onFrame(
        lat: Double,
        lon: Double,
        speed: Float,
        bearing: Float,
        accuracy: Float,
        timeMs: Long,
        srcAgeMs: Long
    ): FrameResult {
        // 首帧：直接作为基准，清掉可能遗留的残差
        if (!hasFrame) {
            adoptBase(lat, lon, speed, bearing, srcAgeMs, timeMs)
            clearResidual()
            return FrameResult(accepted = true, jumpMeters = 0.0, predicting = false, residualMeters = 0.0)
        }

        // dt 为负（时钟倒退）按 0 处理
        val dt = (timeMs - lastFrameAtMs).coerceAtLeast(0L)
        val oldMoving = baseSpeed >= minSpeed
        val inPredictWindow = dt <= maxPredictMs

        // 旧基准外推到新帧时刻的位置（封顶 maxPredictMs，不叠加旧残差），用来衡量跳变与残差
        val pred = basePositionAt(dt)
        // 旧帧静止时不做跳变判定，jumpMeters 按 API 约定返回 0（固定点切换 / 瞬移必须立刻生效）
        val jump = if (oldMoving) Geo.distanceMeters(pred.lat, pred.lon, lat, lon) else 0.0

        // 跳变拒绝：只针对「移动中」且旧帧仍在预测窗口内的异常帧；
        // 旧帧已经桥接 / 停摆（dt > maxPredictMs）时说明发送端刚刚重新上线，一律接受。
        if (oldMoving && inPredictWindow && jump > jumpRejectMeters) {
            rejectedFrames++
            // 不更新基准、不动残差
            return FrameResult(accepted = false, jumpMeters = jump, predicting = false, residualMeters = 0.0)
        }

        // 只有旧帧在动、时间确实在推进、且还在预测窗口内，才谈得上「预测位置」与残差
        val predicting = oldMoving && dt > 0L && inPredictWindow
        var residualMeters = 0.0
        if (predicting && jump < RESIDUAL_MAX_METERS) {
            offLat = pred.lat - lat
            offLon = pred.lon - lon
            residualSetAtMs = timeMs
            residualMeters = jump
        } else {
            // 超出预测窗口（桥接 / 停摆后恢复）、旧帧静止、dt<=0 或跳变达到 100m：残差清零
            clearResidual()
        }

        adoptBase(lat, lon, speed, bearing, srcAgeMs, timeMs)
        return FrameResult(
            accepted = true,
            jumpMeters = jump,
            predicting = predicting,
            residualMeters = residualMeters
        )
    }

    // ---------------------------------------------------------------- 内部实现

    /** 用新帧覆盖基准；只有在帧被接受时才会调用 */
    private fun adoptBase(
        lat: Double,
        lon: Double,
        speed: Float,
        bearing: Float,
        srcAgeMs: Long,
        timeMs: Long
    ) {
        baseLat = lat
        baseLon = lon
        baseSpeed = speed
        baseBearing = bearing
        baseSrcAgeMs = srcAgeMs
        lastFrameAtMs = timeMs
        hasFrame = true
    }

    private fun clearResidual() {
        offLat = 0.0
        offLon = 0.0
        residualSetAtMs = 0L
    }

    /**
     * 从基准帧沿 speed/bearing 直线外推 [elapsedMs] 的位移；位移时长封顶 [maxPredictMs]。
     * 基准帧速度低于 [minSpeed] 时原地不动。结果不含残差。
     */
    private fun basePositionAt(elapsedMs: Long): Pos {
        val ms = elapsedMs.coerceIn(0L, maxPredictMs)
        if (baseSpeed < minSpeed || ms <= 0L) return Pos(baseLat, baseLon)

        val d = baseSpeed.toDouble() * (ms / 1000.0)
        val rad = Math.toRadians(baseBearing.toDouble())
        val dLat = d * cos(rad) / METERS_PER_DEGREE
        val cosLat = cos(Math.toRadians(baseLat))
        // 极点附近 cos(lat) 趋近 0，经度位移没有意义，保持经度不变避免产生 Inf
        val dLon = if (cosLat == 0.0) 0.0 else d * sin(rad) / (METERS_PER_DEGREE * cosLat)
        return Pos(baseLat + dLat, baseLon + dLon)
    }

    /**
     * 残差在当前时刻的保留比例：1.0（刚写入）线性衰减到 0.0（经过 [residualDecayMs] 之后）。
     * 没有残差、或衰减时长配置为非正数时返回 0.0。
     */
    private fun residualScale(nowMs: Long): Double {
        if (offLat == 0.0 && offLon == 0.0) return 0.0
        if (residualDecayMs <= 0L) return 0.0
        val k = ((nowMs - residualSetAtMs).toDouble() / residualDecayMs.toDouble()).coerceIn(0.0, 1.0)
        return 1.0 - k
    }

    /** 内部用的经纬度对，避免在热路径上构造公开类型 */
    private data class Pos(val lat: Double, val lon: Double)

    private companion object {
        /** 与旧 ReceiveService.extrapolate 一致的经纬度换算系数：1 度 = 111320 米 */
        const val METERS_PER_DEGREE = 111_320.0

        /** 跳变达到该值时不记录残差（沿用旧实现 v1.3.19 的语义） */
        const val RESIDUAL_MAX_METERS = 100.0
    }
}
