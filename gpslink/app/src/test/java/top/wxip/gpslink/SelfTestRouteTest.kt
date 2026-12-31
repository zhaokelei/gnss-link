package top.wxip.gpslink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.wxip.gpslink.core.Geo
import top.wxip.gpslink.core.SelfTestRoute

/** 1.5.5：模拟移动的真实道路路线（明确起点/终点、直行 / 左转 / 右转）与按时间采样回归 */
class SelfTestRouteTest {

    @Test
    fun `三条路线都有明确起点终点且为真实城市道路`() {
        assertEquals(3, SelfTestRoute.all.size)
        for (r in SelfTestRoute.all) {
            assertTrue("${r.key} 名称应含起点→终点: ${r.name}", r.name.contains("→"))
            assertTrue(r.startName.isNotBlank() && r.endName.isNotBlank())
            assertNotEquals("${r.key} 起点终点坐标不能相同", r.startPoint.lat to r.startPoint.lon, r.endPoint.lat to r.endPoint.lon)
            assertTrue("${r.key} 折线点应足够密: ${r.points.size}", r.points.size >= 40)
            assertTrue("${r.key} 里程应在 1.5~5km: ${r.totalMeters}", r.totalMeters in 1500.0..5000.0)
            val lat = r.startPoint.lat
            val lon = r.startPoint.lon
            assertTrue("${r.key} 坐标应在中国城市范围: $lat,$lon", lat in 20.0..42.0 && lon in 110.0..123.0)
            assertTrue(r.desc.isNotBlank())
            assertTrue("${r.key} 行驶时间应合理: ${r.driveSeconds}s", r.driveSeconds in 120.0..400.0)
        }
        // 与需求对应的城市与起终点
        assertEquals("上海 · 人民广场 → 豫园 / 城隍庙", SelfTestRoute.shanghaiRoute.name)
        assertEquals("北京 · 内务部街 → 东单北大街", SelfTestRoute.beijingRoute.name)
        assertEquals("广州 · 广州塔 → 珠江新城", SelfTestRoute.guangzhouRoute.name)
        assertEquals(SelfTestRoute.shanghaiRoute, SelfTestRoute.find("sh_route"))
        assertEquals(SelfTestRoute.beijingRoute, SelfTestRoute.find("bj_route"))
        assertEquals(SelfTestRoute.guangzhouRoute, SelfTestRoute.find("gz_route"))
        assertNull(SelfTestRoute.find("nope"))
    }

    @Test
    fun `三条路线均包含直行与左转右转且无掉头`() {
        for (r in SelfTestRoute.all) {
            val st = SelfTestRoute.turnStats(r)
            println("${r.key} turns=$st total=${r.totalMeters}")
            assertTrue("${r.key} 应有直行段: $st", st.straight >= 10)
            assertTrue("${r.key} 应有左转: $st", st.left >= 1)
            assertTrue("${r.key} 应有右转: $st", st.right >= 1)
            assertEquals("${r.key} 不应有掉头: $st", 0, st.uturn)
        }
    }

    @Test
    fun `按里程采样从起点到终点_超范围夹到端点`() {
        val r = SelfTestRoute.beijingRoute
        val f0 = SelfTestRoute.sample(r, 0.0)
        assertEquals(r.startPoint.lat, f0.lat, 1e-5)
        assertEquals(r.startPoint.lon, f0.lon, 1e-5)
        // 行驶 1 秒（40km/h ≈ 11.1m）应前进约一个车速的距离
        val f1 = SelfTestRoute.sample(r, r.speedMps)
        val moved = Geo.distanceMeters(f0.lat, f0.lon, f1.lat, f1.lon)
        assertTrue("1 秒应前进约 %.1f 米，实际 %.1f".format(r.speedMps, moved), moved > r.speedMps * 0.6 && moved < r.speedMps * 1.4)
        assertTrue("航向应在 0~360: ${f1.bearing}", f1.bearing >= 0.0 && f1.bearing < 360.0)
        // 超过总长不绕回，夹在终点
        val beyond = SelfTestRoute.sample(r, r.totalMeters + 200.0)
        assertEquals(r.endPoint.lat, beyond.lat, 1e-5)
        assertEquals(r.endPoint.lon, beyond.lon, 1e-5)
    }

    @Test
    fun `按时间采样_到终点停留5秒后从起点循环`() {
        val r = SelfTestRoute.guangzhouRoute
        // 行驶中：时间 * 车速 = 里程
        val mid = SelfTestRoute.sampleAtTime(r, 60.0)
        val midDist = SelfTestRoute.sample(r, 60.0 * r.speedMps)
        assertEquals(midDist.lat, mid.lat, 1e-5)
        assertEquals(midDist.lon, mid.lon, 1e-5)
        // 到达终点后停留阶段仍停在终点
        val hold1 = SelfTestRoute.sampleAtTime(r, r.driveSeconds + 0.5)
        assertEquals(r.endPoint.lat, hold1.lat, 1e-5)
        val hold2 = SelfTestRoute.sampleAtTime(r, r.driveSeconds + SelfTestRoute.HOLD_AT_END_SEC - 0.5)
        assertEquals(r.endPoint.lat, hold2.lat, 1e-5)
        // 停留结束 + 一点时间后从起点重新开始
        val loop = SelfTestRoute.sampleAtTime(r, r.driveSeconds + SelfTestRoute.HOLD_AT_END_SEC + 0.01)
        assertEquals(r.startPoint.lat, loop.lat, 1e-4)
        assertEquals(r.startPoint.lon, loop.lon, 1e-4)
    }

    @Test
    fun `航向方位角计算正确`() {
        assertEquals(90.0, SelfTestRoute.bearing(0.0, 0.0, 0.0, 0.001), 0.5)
        assertEquals(0.0, SelfTestRoute.bearing(0.0, 0.0, 0.001, 0.0), 0.5)
        assertEquals(180.0, SelfTestRoute.bearing(0.001, 0.0, 0.0, 0.0), 0.5)
        assertEquals(270.0, SelfTestRoute.bearing(0.0, 0.001, 0.0, 0.0), 0.5)
    }
}
