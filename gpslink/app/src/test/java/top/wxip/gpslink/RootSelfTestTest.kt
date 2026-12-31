package top.wxip.gpslink

import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.json.JSONObject
import top.wxip.gpslink.core.Presets
import top.wxip.gpslink.core.SatWire
import top.wxip.gpslink.core.SelfTestSats

/** 1.5.3：Root / Root+模块 注入自检（北京 / 广州、显眼模拟卫星、模块可见）回归 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RootSelfTestTest {

    @Test
    fun `自检地点_单Root北京_模块广州`() {
        val bj = Presets.find("bj_tiananmen")
        assertNotNull("应有北京天安门预设", bj)
        assertEquals(39.90550, bj!!.lat, 1e-4)
        assertEquals(116.39775, bj.lon, 1e-4)
        val gz = Presets.find("gd_canton")
        assertNotNull("应有广州塔预设", gz)
        assertEquals(23.10661, gz!!.lat, 1e-4)
        assertEquals(113.32452, gz.lon, 1e-4)
    }

    @Test
    fun `自检卫星_对标真我GT5全频段多星座且信号强而不夸张`() {
        val list = SelfTestSats.list
        assertEquals("98 条多频记录", 98, list.size)
        assertEquals(98, SelfTestSats.COUNT)
        assertEquals("36 颗卫星", 36, SelfTestSats.PRN_COUNT)
        for (s in list) {
            assertTrue("全部参与定位", s.usedInFix)
            assertTrue("C/N0 应在 36~46 强信号区间: ${s.cn0}", s.cn0 >= SelfTestSats.CN0_MIN && s.cn0 <= SelfTestSats.CN0_MAX)
            assertTrue("频率应有效", s.freqHz > 1e8f)
        }
        // 星座齐全：GPS / 北斗 / GLONASS / Galileo / QZSS / NavIC
        val cs = list.map { it.constellation }.toSet()
        assertEquals(setOf(1, 5, 3, 6, 4, 7), cs)
        fun bands(c: Int) = list.filter { it.constellation == c }.map { top.wxip.gpslink.core.Gnss.bandLabel(c, it.freqHz) }.toSet()
        assertEquals("GPS L1/L2/L5", setOf("L1", "L2", "L5"), bands(1))
        assertEquals("北斗 B1I/B1C/B2a/B2b", setOf("B1I", "B1C", "B2a", "B2b"), bands(5))
        assertEquals("GLONASS G1", setOf("G1"), bands(3))
        assertEquals("Galileo E1/E5a/E5b", setOf("E1", "E5a", "E5b"), bands(6))
        assertEquals("QZSS L1/L2/L5", setOf("L1", "L2", "L5"), bands(4))
        assertEquals("NavIC L5/S", setOf("L5", "S"), bands(7))

        val st = SelfTestSats.stats()
        assertEquals(98, st.visible)
        assertEquals(98, st.used)
        assertTrue("平均信号应在 36~46 之间: ${st.meanCn0}", st.meanCn0 in 36.0f..46.0f)
        assertTrue("最大信号不超过 46: ${st.maxCn0}", st.maxCn0 <= 46.0f)

        // 与模块 SatMask 共用 T_SAT 编码格式（不受 SatWire 48 条限制）
        val data = SelfTestSats.encoded("8888")
        val obj = JSONObject(data)
        assertEquals("SAT", obj.optString("t"))
        assertEquals(98, obj.optInt("vis"))
        assertEquals(98, obj.optInt("used"))
        assertTrue(obj.optDouble("mean", 0.0) in 36.0..46.0)
        val decoded = SatWire.decode(obj)
        assertEquals(98, decoded.size)
        assertTrue(decoded.all { it.cn0 in 36.0f..46.0f && it.usedInFix && it.freqHz > 1e8f })
        assertTrue(SelfTestSats.summary().contains("多频多星座"))
        assertTrue(SelfTestSats.summary().contains("36~46"))
    }

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `竖屏授权页有单Root与Root加模块自检按钮`() = assertSelfTestUi()

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun `横屏授权页有单Root与Root加模块自检按钮`() = assertSelfTestUi()

    private fun assertSelfTestUi() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = c.get()
        shadowOf(a.mainLooper).idle()
        val root = a.findViewById<Button>(R.id.btn_selftest_root)
        val module = a.findViewById<Button>(R.id.btn_selftest_module)
        val hint = a.findViewById<TextView>(R.id.root_selftest_hint)
        val mvNormal = a.findViewById<Button>(R.id.btn_move_normal)
        val mvRoot = a.findViewById<Button>(R.id.btn_move_root)
        val mvModule = a.findViewById<Button>(R.id.btn_move_module)
        assertNotNull("btn_selftest_root 应存在", root)
        assertNotNull("btn_selftest_module 应存在", module)
        assertNotNull("root_selftest_hint 应存在", hint)
        assertNotNull("btn_move_normal 应存在", mvNormal)
        assertNotNull("btn_move_root 应存在", mvRoot)
        assertNotNull("btn_move_module 应存在", mvModule)
        assertTrue(mvNormal.text.toString().contains("模拟移动") && mvNormal.text.toString().contains("上海"))
        assertTrue(mvRoot.text.toString().contains("北京") && mvRoot.text.toString().contains("内务部街"))
        assertTrue(mvModule.text.toString().contains("广州") && mvModule.text.toString().contains("广州塔"))
        // 每个自检按钮下方都有起终点说明
        for ((id, must) in listOf(
            R.id.root_selftest_root_hint to "起点 / 终点",
            R.id.root_selftest_module_hint to "起点 / 终点",
            R.id.root_move_root_hint to "起点：内务部街",
            R.id.root_move_module_hint to "终点：珠江新城",
            R.id.preset_move_hint to "起点：人民广场"
        )) {
            val tv = a.findViewById<TextView>(id)
            assertNotNull("缺少起终点说明 $id", tv)
            assertTrue("说明应包含 $must: ${tv.text}", tv.text.toString().contains(must))
            assertTrue("移动路线说明应写终点: ${tv.text}", tv.text.toString().contains("终点"))
        }
        assertTrue(root.text.toString().contains("北京"))
        assertTrue(module.text.toString().contains("广州"))
        val h = hint.text.toString()
        assertTrue("说明应写明北京 / 广州位置", h.contains("北京") && h.contains("广州"))
        assertTrue("说明应提及模拟移动", h.contains("模拟移动"))
        assertTrue("说明应写明起点终点", h.contains("起点") || h.contains("→"))
        assertTrue("说明应写明真我 GT5 频段与强信号区间", h.contains("GT5") && h.contains("36~46"))
        c.pause()
    }

    @Test
    fun `接收服务与主界面已接入自检流程`() {
        val svc = java.io.File("src/main/java/top/wxip/gpslink/service/ReceiveService.kt").readText()
        assertTrue(svc.contains("ACTION_SELFTEST"))
        assertTrue(svc.contains("fun selfTest(ctx: Context, key: String, module: Boolean)"))
        assertTrue(svc.contains("SatMirrorServer.publish(SelfTestSats.encoded(sid))"))
        assertTrue(svc.contains("单 Root 注入自检：北京"))
        assertTrue(svc.contains("Root + 模块注入自检：广州"))
        assertTrue("自检应屏蔽融合定位", svc.contains("engine.disableFusedLocationViaRoot()"))
        assertTrue("自检用融合直通优先覆盖 gps/fused/network", svc.contains("InjectionProfile.FUSED_PRIORITY"))
        val main = java.io.File("src/main/java/top/wxip/gpslink/MainActivity.kt").readText()
        assertTrue(main.contains("startRootSelfTest"))
        assertTrue(main.contains("\"bj_tiananmen\""))
        assertTrue(main.contains("\"gd_canton\""))
        assertTrue("模块自检要先检查模块已接入", main.contains("SatMirrorServer.isModuleOnline()"))
        assertTrue(svc.contains("ACTION_MOVE"))
        assertTrue(svc.contains("fun startMoveSimulation"))
        assertTrue(svc.contains("SelfTestRoute.sampleAtTime(route"))
        assertTrue(svc.contains("SelfTestSats.summary()"))
        assertTrue(main.contains("startMoveSelfTest"))
        assertTrue(main.contains("SelfTestRoute.shanghaiRoute"))
        assertTrue(main.contains("SelfTestRoute.beijingRoute"))
        assertTrue(main.contains("SelfTestRoute.guangzhouRoute"))
    }
}
