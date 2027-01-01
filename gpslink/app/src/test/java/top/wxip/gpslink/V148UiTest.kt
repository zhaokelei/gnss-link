package top.wxip.gpslink

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import android.view.View
import android.widget.LinearLayout
import android.widget.Button
import android.widget.RadioButton
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.LinkBus
import top.wxip.gpslink.core.Prefs
import top.wxip.gpslink.core.Protocol
import top.wxip.gpslink.core.Role
import top.wxip.gpslink.core.SatInfo

/** 1.4.8 交互与布局改动回归 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V148UiTest {

    @After
    fun tearDown() {
        LinkBus.reset()
    }

    private fun launch(): MainActivity =
        Robolectric.buildActivity(MainActivity::class.java).setup().get()

    @Test
    fun `发送端未连接时显示等待接收端且对端为未连接`() {
        val activity = launch()
        LinkBus.update { it.copy(running = true, role = Role.SENDER, online = false, peer = "") }
        shadowOf(activity.mainLooper).idle()
        assertEquals("等待接收端", activity.findViewById<TextView>(R.id.state_badge).text.toString())
        assertEquals("未连接", activity.findViewById<TextView>(R.id.link_peer).text.toString())
    }

    @Test
    fun `发送端模拟位置步骤显示可跳过且按钮禁用`() {
        // Robolectric 默认 AppOps 允许模拟位置；这里显式改为禁止，模拟真机未授权状态
        val app = RuntimeEnvironment.getApplication()
        val ops = app.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        Shadows.shadowOf(ops).setMode(
            AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), app.packageName, AppOpsManager.MODE_ERRORED
        )
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val btn = activity.findViewById<Button>(R.id.step_mock_btn)
        assertEquals("可跳过", btn.text.toString())
        assertFalse("发送端无需模拟位置授权，按钮应禁用避免误导", btn.isEnabled)
    }

    @Test
    fun `二维码卡片支持折叠展开`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val card = activity.findViewById<View>(R.id.qr_card)
        assertTrue("缺少二维码折叠容器 qr_body", activity.findViewById<View>(R.id.qr_body) != null)
        val toggle = activity.findViewById<Button>(R.id.btn_qr_toggle)
        // 卡片默认隐藏时点击不应崩溃/不应切换
        toggle.performClick()
        assertEquals("收起 ▴", toggle.text.toString())
        // 手动显示卡片后点击切换文案
        card.visibility = View.VISIBLE
        toggle.performClick()
        assertEquals("展开 ▾", toggle.text.toString())
        toggle.performClick()
        assertEquals("收起 ▴", toggle.text.toString())
    }

    @Test
    fun `设置页分组默认可折叠且点击标题切换`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val dataTitle = activity.findViewById<TextView>(R.id.group_data)
        val diagTitle = activity.findViewById<TextView>(R.id.group_diag)
        val connTitle = activity.findViewById<TextView>(R.id.group_conn)
        assertTrue("数据记录默认折叠", dataTitle.text.toString().contains("▸"))
        assertTrue("诊断与维护默认折叠", diagTitle.text.toString().contains("▸"))
        assertTrue("连接与配对默认展开", connTitle.text.toString().contains("▾"))
        diagTitle.performClick()
        shadowOf(activity.mainLooper).idle()
        assertTrue("点击后诊断与维护应展开", diagTitle.text.toString().contains("▾"))
        diagTitle.performClick()
        assertTrue("再次点击应收起", diagTitle.text.toString().contains("▸"))
    }

    @Test
    fun `高级参数卡片标明仅接收端生效`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val tag = activity.findViewById<TextView>(R.id.advanced_scope_tag)
        assertTrue(tag != null && tag.text.toString().contains("仅接收端"))
    }

    @Test
    fun `实时状态卫星信号行两个瓦片结构对齐`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        assertTrue(activity.findViewById<View>(R.id.link_sig_sub) != null)
        assertTrue("参与定位瓦片应有副文本与左侧等高", activity.findViewById<View>(R.id.link_sats_sub) != null)
    }
    @Test
    fun `默认接收注入频率为1Hz`() {
        assertEquals("默认注入间隔应为 1 秒（1Hz）", 1000, Protocol.DEFAULT_INJECT_MS)
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        assertTrue("默认应选中 1 Hz", activity.findViewById<RadioButton>(R.id.inject_1000).isChecked)
        assertFalse("默认不应选中 10 Hz", activity.findViewById<RadioButton>(R.id.inject_100).isChecked)
        assertEquals(1000, Prefs.loadInject(activity))
    }

    @Test
    fun `折叠卡片默认收起且点击标题展开`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        // 自检中心默认展开，点击标题可收起 / 再展开
        val presetList = activity.findViewById<View>(R.id.preset_list)
        assertEquals(View.VISIBLE, presetList.visibility)
        assertEquals("▾", activity.findViewById<TextView>(R.id.preset_arrow).text.toString())
        val presetHdr = activity.findViewById<View>(R.id.preset_arrow).parent as View
        presetHdr.performClick()
        assertEquals(View.GONE, presetList.visibility)
        assertEquals("▸", activity.findViewById<TextView>(R.id.preset_arrow).text.toString())
        presetHdr.performClick()
        assertEquals(View.VISIBLE, presetList.visibility)
        assertEquals("▾", activity.findViewById<TextView>(R.id.preset_arrow).text.toString())

        // 本机局域网地址默认收起
        val lanList = activity.findViewById<View>(R.id.lan_addr_list)
        assertEquals(View.GONE, lanList.visibility)
        val lanHdr = activity.findViewById<View>(R.id.lan_arrow).parent as View
        lanHdr.performClick()
        assertEquals(View.VISIBLE, lanList.visibility)
        // Shizuku 状态与命令行命令默认收起
        assertEquals(View.GONE, activity.findViewById<View>(R.id.shizuku_state).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.adb_cmd).visibility)
    }
    @Test
    fun `连接参数卡片在首页且默认折叠可展开`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val mode = activity.findViewById<View>(R.id.mode)
        assertTrue("传输方式选择应随连接参数卡片位于首页", mode != null)
        assertEquals("连接参数默认折叠", View.GONE, mode.visibility)
        assertEquals("▸", activity.findViewById<TextView>(R.id.conn_arrow).text.toString())
        val hdr = activity.findViewById<View>(R.id.conn_arrow).parent as View
        hdr.performClick()
        assertEquals(View.VISIBLE, mode.visibility)
        assertEquals("▾", activity.findViewById<TextView>(R.id.conn_arrow).text.toString())
        // 属于连接页而不是设置页
        var p: android.view.ViewParent? = mode.parent
        var inLink = false
        while (p != null) {
            if (p is View && p.id == R.id.page_link) { inLink = true; break }
            p = p.parent
        }
        assertTrue("连接参数卡应在 page_link 页面内", inLink)
    }

    @Test
    fun `实时状态显示链路质量与定位校验`() {
        val activity = launch()
        LinkBus.update {
            it.copy(
                running = true, role = Role.RECEIVER, rttMs = 12L, lossPercent = 0.2f, fixAgeMs = 345L,
                verifyAvailable = true, verifyMock = true, verifyProvider = "network", verifyDeltaM = 0.4
            )
        }
        shadowOf(activity.mainLooper).idle()
        val sub = activity.findViewById<TextView>(R.id.fix_count_sub).text.toString()
        assertTrue("应显示 RTT 与丢包，实际：$sub", sub.contains("RTT 12 ms") && sub.contains("0.2%"))
        val rateSub = activity.findViewById<TextView>(R.id.fix_rate_sub).text.toString()
        assertTrue("速率·精度瓦片应带源点年龄副文本（与帧数瓦片等高），实际：$rateSub", rateSub.contains("源点年龄 345 ms"))
        val verify = activity.findViewById<TextView>(R.id.verify_line).text.toString()
        assertTrue("应显示系统回读校验，实际：$verify", verify.contains("mock") && verify.contains("偏差 0.4 m") && verify.contains("network"))
    }
    @Test
    fun `卡片标题带品牌色图标且页面标题已内置到首卡`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        // 遍历找到「开始前检查」标题，应带左侧矢量图标（setupCardIcons 已着色并设置 compound drawable）
        var titleWithIcon: TextView? = null
        fun walk(v: View) {
            if (v is TextView && v.text.toString() == "开始前检查") titleWithIcon = v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(activity.window.decorView)
        val tv = titleWithIcon
        assertTrue("应找到开始前检查标题", tv != null)
        assertTrue("卡片标题应带图标", tv!!.compoundDrawablesRelative[0] != null)

        // 卫星页：标题与小字副标题 sat_sub 位于同一张首卡内
        var satTitle: TextView? = null
        fun walk2(v: View) {
            if (v is TextView && v.text.toString() == "信号与卫星详情") satTitle = v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk2(v.getChildAt(i))
        }
        walk2(activity.window.decorView)
        assertTrue("卫星页标题应内置到坐标首卡", satTitle != null)
        assertEquals(satTitle!!.parent, activity.findViewById<View>(R.id.sat_sub).parent)
        // 首页不应再有独立的大标题「定位共享」节点（改为 hero 卡 overline）
        var pageTitleCount = 0
        fun walk3(v: View) {
            if (v is TextView && v.text.toString() == "定位共享") pageTitleCount++
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk3(v.getChildAt(i))
        }
        walk3(activity.window.decorView)
        assertEquals("首页独立大标题应已移除", 0, pageTitleCount)
    }
    @Test
    fun `首页主卡显示实时卫星信号强中弱`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        assertEquals("无卫星数据时主卡信号应显示 —", "—", activity.findViewById<TextView>(R.id.hero_signal).text.toString())
        val field = MainActivity::class.java.getDeclaredField("lastSatList")
        field.isAccessible = true
        val render = MainActivity::class.java.getDeclaredMethod("renderLinkSignal")
        render.isAccessible = true

        // 强：8 颗参与定位、平均 36 dB-Hz
        field.set(activity, (1..8).map { SatInfo(it, 1, 36f, 45f, 90f, true, 0f) })
        render.invoke(activity)
        assertEquals("强", activity.findViewById<TextView>(R.id.hero_signal).text.toString())
        val strongSub = activity.findViewById<TextView>(R.id.hero_signal_sub).text.toString()
        assertTrue("强信号应带平均 dB-Hz，实际：$strongSub", strongSub.contains("36 dB-Hz"))
        assertFalse("主卡已有卫星颗数，信号副文本不应重复显示参与数", strongSub.contains("8/8"))

        // 中：8 颗参与、平均 25 dB-Hz
        field.set(activity, (1..8).map { SatInfo(it, 1, 25f, 45f, 90f, true, 0f) })
        render.invoke(activity)
        assertEquals("中", activity.findViewById<TextView>(R.id.hero_signal).text.toString())

        // 弱：6 颗参与、平均 12 dB-Hz
        field.set(activity, (1..6).map { SatInfo(it, 1, 12f, 45f, 90f, true, 0f) })
        render.invoke(activity)
        assertEquals("弱", activity.findViewById<TextView>(R.id.hero_signal).text.toString())
    }
    @Test
    fun `扫码连接按钮带扫码图标`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val scan = activity.findViewById<Button>(R.id.btn_scan)
        assertNotNull("扫码连接按钮应带左侧扫码图标", scan.compoundDrawablesRelative[0])
        assertTrue(scan.text.toString().contains("扫码连接") || scan.text.toString().contains("无摄像头"))
    }
}
