package top.wxip.gpslink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.wxip.gpslink.core.Geo
import top.wxip.gpslink.core.SelfTestRoute

/** 1.5.4：模拟移动的真实道路环线（直行 / 左转 / 右转）与按里程采样回归 */
class SelfTestRouteTest {

    @Test
    fun `三条环线均为闭合真实道路且长度合理`() {
        assertEquals(3, SelfTestRoute.all.size)
        for (r in SelfTestRoute.all) {
            assertEquals("${r.key} 起点终点纬度应闭合", r.points.first().lat, r.points.last().lat, 1e-4)
            assertEquals("${r.key} 起点终点经度应闭合", r.points.first().lon, r.points.last().lon, 1e-4)
            assertTrue("${r.key} 折线点应足够密: ${r.points.size}", r.points.size >= 60)
            assertTrue("${r.key} 长度应在 2~10km: ${r.totalMeters}", r.totalMeters in 2000.0..10000.0)
            val lat = r.points.first().lat
            val lon = r.points.first().lon
            assertTrue("${r.key} 坐标应在中国城市范围: $lat,$lon", lat in 20.0..42.0 && lon in 110.0..123.0)
            assertTrue(r.name.isNotBlank() && r.desc.isNotBlank())
        }
        assertEquals(SelfTestRoute.shanghaiLoop, SelfTestRoute.find("sh_loop"))
        assertEquals(SelfTestRoute.beijingLoop, SelfTestRoute.find("bj_loop"))
        assertEquals(SelfTestRoute.guangzhouLoop, SelfTestRoute.find("gz_loop"))
        assertNull(SelfTestRoute.find("nope"))
    }

    @Test
    fun `三条路线均包含直行与左转右转`() {
        for (r in SelfTestRoute.all) {
            val st = SelfTestRoute.turnStats(r)
            println("${r.key} turns=$st total=${r.totalMeters}")
            assertTrue("${r.key} 应有直行段: $st", st.straight >= 10)
            assertTrue("${r.key} 应有左转: $st", st.left >= 1)
            assertTrue("${r.key} 应有右转: $st", st.right >= 1)
        }
    }

    @Test
    fun `按里程采样_行驶速度正确且超长自动循环`() {
        val r = SelfTestRoute.beijingLoop
        val f0 = SelfTestRoute.sample(r, 0.0)
        assertEquals(r.points.first().lat, f0.lat, 1e-4)
        assertEquals(r.points.first().lon, f0.lon, 1e-4)
        // 行驶 1 秒（40km/h ≈ 11.1m）应前进约一个车速的距离
        val f1 = SelfTestRoute.sample(r, r.speedMps)
        val moved = Geo.distanceMeters(f0.lat, f0.lon, f1.lat, f1.lon)
        assertTrue("1 秒应前进约 %.1f 米，实际 %.1f".format(r.speedMps, moved), moved > r.speedMps * 0.6 && moved < r.speedMps * 1.4)
        assertTrue("航向应在 0~360: ${f1.bearing}", f1.bearing >= 0.0 && f1.bearing < 360.0)
        // 超过总长自动取模回到起点附近（无缝循环）
        val wrap = SelfTestRoute.sample(r, r.totalMeters + 0.0001)
        assertEquals(f0.lat, wrap.lat, 1e-3)
        assertEquals(f0.lon, wrap.lon, 1e-3)
        // 60 km 全程采样不越界，航向合法
        var t = 0.0
        while (t < 60000.0) {
            val p = SelfTestRoute.sample(r, t)
            assertTrue(p.lat.isFinite() && p.lon.isFinite() && p.bearing.isFinite())
            assertTrue(p.bearing >= 0.0 && p.bearing < 360.0)
            t += 11.1
        }
    }

    @Test
    fun `航向变化包含左转与右转且方向符合顺时针方位角`() {
        // 正北 0°、正东 90°、正南 180°、正西 270°
        assertEquals(90.0, SelfTestRoute.bearing(0.0, 0.0, 0.0, 0.001), 0.5)
        assertEquals(0.0, SelfTestRoute.bearing(0.0, 0.0, 0.001, 0.0), 0.5)
        assertEquals(180.0, SelfTestRoute.bearing(0.001, 0.0, 0.0, 0.0), 0.5)
        assertEquals(270.0, SelfTestRoute.bearing(0.0, 0.001, 0.0, 0.0), 0.5)
    }
}
