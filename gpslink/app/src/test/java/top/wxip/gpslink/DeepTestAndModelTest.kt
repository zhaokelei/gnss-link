package top.wxip.gpslink

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.DeepNavTest
import top.wxip.gpslink.core.DeviceModel
import top.wxip.gpslink.core.LinkBus

/**
 * v1.4.4：机型检测与厂商适配、本机导航能力深度检测页面与 11 节报告。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeepTestAndModelTest {

    @Test
    fun `机型检测返回厂商ROM与适配步骤`() {
        val app = RuntimeEnvironment.getApplication()
        val p = DeviceModel.detect(app)
        assertTrue(p.brandLabel.isNotBlank())
        assertTrue(p.romName.isNotBlank())
        assertTrue(p.deviceType.isNotBlank())
        assertTrue("至少要有 3 条厂商适配步骤: ${p.steps.size}", p.steps.size >= 3)
        assertTrue(p.shizukuHint.isNotBlank())
        assertTrue(p.brief().contains("推荐"))
    }

    @Test
    fun `深度检测只读模式生成完整11节报告并给机型推荐`() {
        LinkBus.reset()
        val app = RuntimeEnvironment.getApplication()
        val outcome = DeepNavTest.run(app)
        // 4 个对照策略都要有结果（只读模式为 SKIPPED，授权后为实测结果）
        assertEquals(4, outcome.strategies.size)
        // 即使未授权/未测出结果，也按机型适配给出推荐档案
        assertTrue("应给出推荐档案", outcome.recommended != null)
        val r = outcome.report
        val headers = listOf(
            "════════ 结论 ════════", "一、设备与系统", "二、系统能力声明", "三、定位 Provider 清单",
            "四、授权与后台保活状态", "五、槽位写入测试", "六、GNSS 硬件痕迹", "七、传感器与导航方向",
            "八、已安装的地图", "九、实时定位与卫星实测", "十、动态轨迹连续回调", "十一、Shizuku 透视"
        )
        for (h in headers) {
            assertTrue("报告缺少章节：$h", r.contains(h))
        }
        assertTrue("报告应含机型识别", r.contains("机型识别"))
        assertTrue("报告应含厂商针对性建议", r.contains("针对性建议"))
        assertEquals(DeepNavTest.TOTAL_STEPS, 11)
    }

    @Test
    fun `深度检测页面可打开并展示各区块`() {
        LinkBus.reset()
        val activity = Robolectric.buildActivity(DeepTestActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        assertTrue(activity.findViewById<View>(R.id.deep_strategy_list) != null)
        assertTrue(activity.findViewById<View>(R.id.deep_check_list) != null)
        assertTrue(activity.findViewById<View>(R.id.deep_report_text) != null)
        assertTrue(activity.findViewById<View>(R.id.btn_deep_rerun) != null)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.deep_overview).visibility)
        // 切到完整报告标签页
        activity.findViewById<android.widget.RadioGroup>(R.id.deep_tabs).check(R.id.deep_tab_report)
        shadowOf(activity.mainLooper).idle()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.deep_report).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.deep_overview).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.deep_model).text.toString().isNotBlank())
        activity.finish()
    }

    @Test
    fun `设置页有深度检测入口按钮`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        val btn = activity.findViewById<View>(R.id.btn_deep_test)
        assertTrue("设置页应有本机导航能力深度检测入口", btn != null)
    }

    @Test
    fun `局域网探测目标包含全网广播与网关直探且排除回环`() {
        val targets = top.wxip.gpslink.core.NetInfo.probeTargets()
        assertTrue("至少要有 255.255.255.255 兜底", targets.any { it.hostAddress == "255.255.255.255" })
        assertTrue("不应包含回环地址", targets.none { it.isLoopbackAddress })
    }

    @Test
    fun `关于页存在品牌图标视图`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val logo = activity.findViewById<android.widget.ImageView>(R.id.about_logo)
        assertTrue("关于页应有 logo 视图", logo != null)
        assertTrue("应使用官方 icon-192 资源",
            activity.resources.getIdentifier("ic_app_logo", "drawable", activity.packageName) != 0)
        assertTrue("自适应图标底图应存在",
            activity.resources.getIdentifier("ic_launcher_bg_official", "drawable", activity.packageName) != 0)
    }
}
