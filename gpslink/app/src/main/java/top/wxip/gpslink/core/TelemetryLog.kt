package top.wxip.gpslink.core

import java.util.Locale

/**
 * 运行日志里的逐帧遥测摘要（纯逻辑，便于单测）。
 *
 * - 发送端：每次定位帧真正发出成功后写一条「发送成功 OK」，含序号、坐标、精度、速度与去向；
 * - 接收端：每次收到新定位帧并注入系统成功后写一条「注入成功 OK」，含 provider、坐标与精度；
 *   两次新帧之间的 10Hz 外推补点与固定点循环不逐条写，避免刷屏。
 */
object TelemetryLog {

    /** 发送端定位帧发送成功摘要 */
    fun sendOk(
        seq: Long,
        lat: Double,
        lon: Double,
        accuracyMeters: Float,
        speedMps: Float,
        target: String
    ): String = String.format(
        Locale.US,
        "发送成功 OK · #%d · (%.6f, %.6f) · ±%.0fm · %.1f m/s · %s",
        seq, lat, lon, accuracyMeters, speedMps, target
    )

    /**
     * 接收端新帧注入成功摘要。
     * [source] 为注入来源（Root 注入 / Root + 模块注入），为空时保持普通格式不变。
     */
    fun injectOk(provider: String, lat: Double, lon: Double, accuracyMeters: Float, source: String = ""): String {
        val tag = if (source.isBlank()) "" else " · $source"
        return String.format(
            Locale.US,
            "注入成功 OK%s · provider=%s · 坐标 (%.6f, %.6f) · ±%.0fm",
            tag, provider, lat, lon, accuracyMeters
        )
    }
}
