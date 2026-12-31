package top.wxip.gpslink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import top.wxip.gpslink.core.InjectSource
import top.wxip.gpslink.core.TelemetryLog

/** 1.5.1：注入来源标识（Root / Root + 模块）与卫星伪装接入回归 */
class InjectSourceTest {

    @Test
    fun `注入来源按 Root 与模块状态划分`() {
        assertEquals("", InjectSource.label(rootEnabled = false, rootGranted = true, moduleActive = true))
        assertEquals("", InjectSource.label(rootEnabled = true, rootGranted = false, moduleActive = true))
        assertEquals("Root 注入", InjectSource.label(rootEnabled = true, rootGranted = true, moduleActive = false))
        assertEquals("Root + 模块注入", InjectSource.label(rootEnabled = true, rootGranted = true, moduleActive = true))
    }

    @Test
    fun `运行中主按钮文字区分单独 Root 与 Root 加模块`() {
        assertEquals("停止接收", InjectSource.runningButtonText("RECEIVER", false, false, false))
        assertEquals("停止接收", InjectSource.runningButtonText("RECEIVER", true, false, true))
        assertEquals("正在用单 Root 注入", InjectSource.runningButtonText("RECEIVER", true, true, false))
        assertEquals("正在用 Root + 模块注入", InjectSource.runningButtonText("RECEIVER", true, true, true))
        assertEquals("发送端不受影响", "停止共享", InjectSource.runningButtonText("SENDER", true, true, true))
    }

    @Test
    fun `注入成功日志带来源且普通模式格式不变`() {
        val plain = TelemetryLog.injectOk("fused/gps", 23.02087, 114.351641, 10f)
        assertEquals("注入成功 OK · provider=fused/gps · 坐标 (23.020870, 114.351641) · ±10m", plain)
        val root = TelemetryLog.injectOk("fused/gps", 23.02087, 114.351641, 10f, "Root 注入")
        assertTrue(root.startsWith("注入成功 OK · Root 注入 · provider=fused/gps"))
        val mod = TelemetryLog.injectOk("fused/gps", 23.02087, 114.351641, 10f, "Root + 模块注入")
        assertTrue(mod.startsWith("注入成功 OK · Root + 模块注入 · provider=fused/gps"))
    }

    @Test
    fun `接收服务与模块已接入来源标注和卫星伪装`() {
        val svc = java.io.File("src/main/java/top/wxip/gpslink/service/ReceiveService.kt").readText()
        assertTrue(svc.contains("SatMirrorServer.start"))
        assertTrue(svc.contains("SatMirrorServer.publish(o.toString())"))
        assertTrue(svc.contains("SatMirrorServer.clearSatellites()"))
        assertTrue(svc.contains("TelemetryLog.injectOk(provider, f.lat, f.lon, f.accuracy, src)"))
        assertTrue(svc.contains("noteInjectSource(src)"))
        assertTrue("失败日志要带来源", svc.contains("${'$'}{src}失败："))

        val mirror = java.io.File("src/main/java/top/wxip/gpslink/core/SatMirrorServer.kt").readText()
        assertTrue(mirror.contains("127.0.0.1"))
        assertTrue(mirror.contains("47811"))
        assertTrue(mirror.contains("HELLO"))
        assertTrue(mirror.contains("hasModuleClient"))

        val hook = java.io.File("src/main/java/top/wxip/gpslink/xposed/MockHideHook.kt").readText()
        assertTrue(hook.contains("SatMask.install"))

        val sat = java.io.File("src/main/java/top/wxip/gpslink/xposed/SatMask.kt").readText()
        for (k in listOf("registerGnssStatusCallback", "onSatelliteStatusChanged", "getSatelliteCount",
            "getSvid", "getConstellationType", "getCn0DbHz", "usedInFix", "allocateInstance", "47811", "HELLO")) {
            assertTrue("SatMask 应包含 $k", sat.contains(k))
        }

        val main = java.io.File("src/main/java/top/wxip/gpslink/MainActivity.kt").readText()
        assertTrue("主按钮应使用 InjectSource.runningButtonText", main.contains("InjectSource.runningButtonText"))
    }
}
