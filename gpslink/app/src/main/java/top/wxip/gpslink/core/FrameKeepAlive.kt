package top.wxip.gpslink.core

/**
 * 发送端定位帧保活重发工具（纯逻辑，便于单测）。
 *
 * 背景：室内或弱信号环境下手机没有 GPS 卫星（卫星 0/48），只有网络定位，
 * 系统定位回调可能几秒才来一次，甚至长时间重复回调同一帧旧数据；
 * 发送端如果只在 onLocationChanged 时发包，接收端预测窗口很快就会老化，
 * 状态在「运行中」与「断链保持」之间来回切换。
 *
 * 处理方式：当系统定位回调明显停更（超过 1.5 个采样周期没有新回调）时，
 * 由发送端按采样节奏重发最近一帧：坐标 / 速度 / 精度保持原样，
 * srcAgeMs（源点年龄）按真实流逝时间累加，不把旧位置伪装成新定位。
 */
object FrameKeepAlive {

    /** 源回调停更多久才进入保活重发：1.5 个采样周期，最短 900 毫秒 */
    fun quietAfterMs(sampleIntervalMs: Int): Long =
        (sampleIntervalMs.coerceAtLeast(200).toLong() * 3L / 2L).coerceAtLeast(900L)

    /**
     * 是否需要保活重发最近一帧。
     *
     * @param nowElapsedMs        当前单调时钟（SystemClock.elapsedRealtime）
     * @param lastCallbackElapsed 最近一次收到系统定位回调的单调时刻
     * @param lastSentElapsed     最近一次发出定位帧（真实回调或保活重发）的单调时刻
     * @param sampleIntervalMs    采样间隔（1000=1Hz / 500=2Hz / 200=5Hz / 100=10Hz）
     */
    fun shouldResend(
        nowElapsedMs: Long,
        lastCallbackElapsed: Long,
        lastSentElapsed: Long,
        sampleIntervalMs: Int
    ): Boolean {
        val interval = sampleIntervalMs.coerceAtLeast(200).toLong()
        if (nowElapsedMs - lastCallbackElapsed < quietAfterMs(sampleIntervalMs)) return false
        val minGap = (interval * 4L / 5L).coerceAtLeast(400L)
        return nowElapsedMs - lastSentElapsed >= minGap
    }

    /**
     * 以最近一帧真实定位为基准生成保活重发帧：
     * 坐标 / 速度 / 精度 / 航向全部保持，仅把时间戳更新为当前时刻、源点年龄加上真实流逝时长。
     */
    fun rebase(base: LocationFrame, elapsedSinceCaptureMs: Long, nowMs: Long): LocationFrame {
        val add = elapsedSinceCaptureMs.coerceAtLeast(0L)
        return base.copy(
            timeMs = nowMs,
            srcAgeMs = (base.srcAgeMs + add).coerceIn(0L, 30_000L)
        )
    }
}
