package top.wxip.gpslink.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 发送端源停更保活重发的纯 JVM 单测：
 * 正常 1Hz 回调期间不插帧；回调明显停更后按采样节奏重发最近一帧；
 * 重发帧坐标不变、源点年龄如实累加。
 */
class FrameKeepAliveTest {

    private fun frame(ageMs: Long = 0L) = LocationFrame(
        lat = 31.2304,
        lon = 121.4737,
        altitude = 10.0,
        accuracy = 30f,
        speed = 1.5f,
        bearing = 90f,
        verticalAccuracy = 0f,
        speedAccuracy = 0f,
        bearingAccuracy = 0f,
        timeMs = 1000L,
        srcAgeMs = ageMs
    )

    @Test
    fun `正常1Hz回调期间不触发保活重发`() {
        // 回调刚过去 1 秒（1 个采样周期）：不插帧，避免帧率翻倍
        assertFalse(FrameKeepAlive.shouldResend(1000L, 0L, 0L, 1000))
        // 刚过 1.4 秒仍在宽限内
        assertFalse(FrameKeepAlive.shouldResend(1400L, 0L, 0L, 1000))
    }

    @Test
    fun `回调停更超过1点5个采样周期后开始保活重发`() {
        // 回调 1.6 秒没来，且距上次发送也 1.6 秒 → 该补发了
        assertTrue(FrameKeepAlive.shouldResend(1600L, 0L, 0L, 1000))
        // 刚补发过 0.5 秒：不重复发
        assertFalse(FrameKeepAlive.shouldResend(2100L, 0L, 1600L, 1000))
        // 距上次补发 0.8 秒 → 再补一帧，保持 1Hz 连续
        assertTrue(FrameKeepAlive.shouldResend(2400L, 0L, 1600L, 1000))
    }

    @Test
    fun `10Hz采样时停更900毫秒起补发`() {
        assertEquals(900L, FrameKeepAlive.quietAfterMs(100))
        assertFalse(FrameKeepAlive.shouldResend(800L, 0L, 0L, 100))
        assertTrue(FrameKeepAlive.shouldResend(1000L, 0L, 0L, 100))
    }

    @Test
    fun `重发帧保持坐标速度不变且源点年龄如实累加`() {
        val base = frame(ageMs = 200L)
        val r = FrameKeepAlive.rebase(base, elapsedSinceCaptureMs = 1500L, nowMs = 9000L)
        assertEquals(base.lat, r.lat, 0.0)
        assertEquals(base.lon, r.lon, 0.0)
        assertEquals(base.speed, r.speed, 0.0f)
        assertEquals(base.accuracy, r.accuracy, 0.0f)
        assertEquals(9000L, r.timeMs)
        assertEquals(1700L, r.srcAgeMs)
    }

    @Test
    fun `源点年龄封顶30秒且负流逝夹到0`() {
        val r = FrameKeepAlive.rebase(frame(ageMs = 29_000L), elapsedSinceCaptureMs = 5_000L, nowMs = 9000L)
        assertEquals(30_000L, r.srcAgeMs)
        val r2 = FrameKeepAlive.rebase(frame(ageMs = 100L), elapsedSinceCaptureMs = -50L, nowMs = 9000L)
        assertEquals(100L, r2.srcAgeMs)
    }
}
