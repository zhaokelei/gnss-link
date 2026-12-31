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
    fun `自检卫星_10颗GPS且信号值全是88便于一眼辨认`() {
        val list = SelfTestSats.list
        assertEquals(10, list.size)
        assertEquals(SelfTestSats.COUNT, list.size)
        assertEquals(88.0f, SelfTestSats.CN0, 0.001f)
        for ((idx, s) in list.withIndex()) {
            assertEquals(idx + 1, s.svid)
            assertEquals("全部为 GPS（美国旗/L1）", 1, s.constellation)
            assertEquals("C/N0 全为 88.0", 88.0f, s.cn0, 0.001f)
            assertTrue("全部参与定位", s.usedInFix)
            assertEquals(1575.42e6f, s.freqHz, 1.0f)
        }
        val st = SelfTestSats.stats()
        assertEquals(10, st.visible)
        assertEquals(10, st.used)
        assertEquals(88.0f, st.meanCn0, 0.01f)
        assertEquals(88.0f, st.maxCn0, 0.01f)
        // 与模块 SatMask 共用 T_SAT 编码格式
        val encoded = SelfTestSats.encoded("8888")
        val obj = JSONObject(encoded)
        assertEquals("SAT", obj.optString("t"))
        assertEquals(10, obj.optInt("vis"))
        val decoded = SatWire.decode(obj)
        assertEquals(10, decoded.size)
        assertTrue(decoded.all { it.constellation == 1 && it.cn0 == 88.0f && it.usedInFix })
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
        assertTrue(mvRoot.text.toString().contains("北京"))
        assertTrue(mvModule.text.toString().contains("广州"))
        assertTrue(root.text.toString().contains("北京"))
        assertTrue(module.text.toString().contains("广州"))
        val h = hint.text.toString()
        assertTrue("说明应写明显眼信号值 88.0", h.contains("88.0"))
        assertTrue("说明应写明北京 / 广州位置", h.contains("北京") && h.contains("广州"))
        assertTrue("说明应提及模拟移动", h.contains("模拟移动"))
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
        assertTrue(svc.contains("SelfTestRoute.sample(route"))
        assertTrue(main.contains("startMoveSelfTest"))
        assertTrue(main.contains("SelfTestRoute.shanghaiLoop"))
        assertTrue(main.contains("SelfTestRoute.beijingLoop"))
        assertTrue(main.contains("SelfTestRoute.guangzhouLoop"))
    }
}
