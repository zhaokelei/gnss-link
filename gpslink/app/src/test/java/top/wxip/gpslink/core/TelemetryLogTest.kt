package top.wxip.gpslink.core

import org.junit.Assert.assertTrue
import org.junit.Test

/** 运行日志逐帧摘要格式的纯 JVM 单测 */
class TelemetryLogTest {

    @Test
    fun `发送成功日志包含序号坐标精度速度与去向`() {
        val line = TelemetryLog.sendOk(12L, 31.2304, 121.4737, 12.4f, 1.53f, "UDP → 10.0.2.2:7007")
        assertTrue(line.contains("发送成功 OK"))
        assertTrue(line.contains("#12"))
        assertTrue(line.contains("(31.230400, 121.473700)"))
        assertTrue(line.contains("±12m"))
        assertTrue(line.contains("1.5 m/s"))
        assertTrue(line.contains("UDP → 10.0.2.2:7007"))
    }

    @Test
    fun `注入成功日志包含provider坐标与精度`() {
        val line = TelemetryLog.injectOk("network", 34.792194, 113.884283, 30.2f)
        assertTrue(line.contains("注入成功 OK"))
        assertTrue(line.contains("provider=network"))
        assertTrue(line.contains("坐标 (34.792194, 113.884283)"))
        assertTrue(line.contains("±30m"))
    }
}
