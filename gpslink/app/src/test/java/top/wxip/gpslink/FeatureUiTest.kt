package top.wxip.gpslink

import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.ConnectCode
import androidx.appcompat.widget.SwitchCompat
import top.wxip.gpslink.core.LinkBus
import top.wxip.gpslink.core.Prefs
import top.wxip.gpslink.core.Role

/**
 * 1.4.1 新增/变更行为的回归测试：
 *  - 二维码 payload 带角色（扫接收端的码 → 本机当发送端；扫发送端的码 → 本机当接收端）；
 *  - 关于页赞赏码可展开/收起，点击二维码可放大；
 *  - 「本机局域网地址」卡片渲染不崩溃；
 *  - 「信号与卫星详情」页在状态更新时正确填充坐标/仪表/网格/链路状态；
 *  - 无摄像头设备上扫码按钮置灰并给出引导文案（车机场景）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeatureUiTest {

    @After
    fun tearDown() {
        LinkBus.reset()
    }

    private fun launch(): MainActivity =
        Robolectric.buildActivity(MainActivity::class.java).setup().get()

    @Test
    fun `二维码编解码支持角色且兼容旧格式`() {
        val receiverCode = ConnectCode.encode("192.168.1.20", 7007, "8899", "receiver")
        val r = ConnectCode.decode(receiverCode)!!
        assertEquals("192.168.1.20", r.ip)
        assertEquals(7007, r.port)
        assertEquals("8899", r.sid)
        assertEquals("receiver", r.role)

        val senderCode = ConnectCode.encode("192.168.1.5", 7008, "8888", "sender")
        assertEquals("sender", ConnectCode.decode(senderCode)!!.role)

        // 旧版本二维码没有 role 字段：仍能解析，role 为空由本机当前角色决定方向
        val legacy = ConnectCode.decode("gpslink://connect?ip=10.0.0.8&port=7007&sid=8888")!!
        assertEquals("", legacy.role)
        assertEquals("10.0.0.8", legacy.ip)
        // 纯文本 ip:port 兜底也仍然可用
        assertEquals("10.0.0.9", ConnectCode.decode("10.0.0.9:7007")!!.ip)
    }

    @Test
    fun `关于页赞赏码可展开收起并支持点击放大`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val panel = activity.findViewById<LinearLayout>(R.id.reward_panel)
        assertEquals(View.GONE, panel.visibility)

        activity.findViewById<LinearLayout>(R.id.reward_row).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals(View.VISIBLE, panel.visibility)
        assertTrue(activity.findViewById<TextView>(R.id.reward_arrow).text.toString().contains("收起"))

        // 点击二维码弹出放大查看对话框（不崩溃）
        activity.findViewById<android.widget.ImageView>(R.id.reward_qr).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.isFinishing)

        activity.findViewById<LinearLayout>(R.id.reward_row).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals(View.GONE, panel.visibility)
    }

    @Test
    fun `首页本机局域网地址卡片可刷新且不崩溃`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val list = activity.findViewById<LinearLayout>(R.id.lan_addr_list)
        assertTrue("局域网地址列表容器必须存在", list != null)
        activity.findViewById<Button>(R.id.btn_lan_refresh).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `信号与卫星详情页随状态更新坐标与仪表数据`() {
        val activity = launch()
        activity.findViewById<LinearLayout>(R.id.dock_sat).performClick()
        shadowOf(activity.mainLooper).idle()

        LinkBus.update {
            it.copy(
                running = true, role = Role.SENDER, online = true, peer = "192.168.1.20",
                lat = 31.2304, lon = 121.4737, accuracy = 5.0f, altitude = 12.0,
                speed = 10f, bearing = 90f, rateHz = 1.0f, fixAgeMs = 120
            )
        }
        shadowOf(activity.mainLooper).idle()

        assertEquals("31.230400", activity.findViewById<TextView>(R.id.sat_lat).text.toString())
        assertEquals("121.473700", activity.findViewById<TextView>(R.id.sat_lon).text.toString())
        assertEquals("发送", activity.findViewById<TextView>(R.id.sat_mode).text.toString())
        assertEquals("发送中", activity.findViewById<TextView>(R.id.sat_state).text.toString())
        assertEquals("在线", activity.findViewById<TextView>(R.id.sat_link_peer).text.toString())
        assertEquals("±5.0 m", activity.findViewById<TextView>(R.id.sat_acc_badge).text.toString())
        assertEquals("年龄 120ms", activity.findViewById<TextView>(R.id.sat_age_badge).text.toString())
        assertTrue(activity.findViewById<TextView>(R.id.sat_rate).text.toString().contains("1.0 Hz"))
        assertTrue(activity.findViewById<TextView>(R.id.sat_gspd).text.toString().contains("10.0 m/s"))
        assertTrue(activity.findViewById<TextView>(R.id.sat_link_hint).text.toString().contains("发送端运行中"))
    }

    @Test
    fun `无摄像头设备扫码按钮置灰并提示由对方扫码`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val scan = activity.findViewById<Button>(R.id.btn_scan)
        // Robolectric 默认设备没有摄像头，模拟车机场景
        assertFalse(scan.isEnabled)
        assertTrue(scan.text.toString().contains("无摄像头"))

        // 切到接收端：文案提示应变为「用发送端扫上方二维码」
        activity.findViewById<RadioGroup>(R.id.role).check(R.id.role_receive)
        shadowOf(activity.mainLooper).idle()
        assertTrue(activity.findViewById<Button>(R.id.btn_scan).text.toString().contains("上方二维码"))
    }

    @Test
    fun `Shizuku 增强区开关化并默认受授权约束`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        activity.findViewById<LinearLayout>(R.id.dock_access).performClick()
        shadowOf(activity.mainLooper).idle()
        assertTrue(activity.findViewById<Button>(R.id.btn_shizuku_refresh) != null)
        val enabled = activity.findViewById<SwitchCompat>(R.id.shizuku_enabled)
        val boost = activity.findViewById<SwitchCompat>(R.id.shizuku_boost)
        assertTrue(enabled != null && boost != null)
        assertTrue("总开关应可点击（未授权时点击会引导授权）", enabled.isEnabled)
        // 未授权 Shizuku 时子开关全部禁用
        assertFalse(boost.isEnabled)
        assertFalse(activity.findViewById<SwitchCompat>(R.id.shizuku_fused_off).isEnabled)
        assertFalse(activity.findViewById<SwitchCompat>(R.id.shizuku_shell_fallback).isEnabled)
        activity.findViewById<Button>(R.id.btn_shizuku_refresh).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `Shizuku 增强开关状态从偏好回填`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        Prefs.saveShizukuEnabled(app, true)
        Prefs.saveShizukuBoost(app, true)
        Prefs.saveShizukuFallback(app, true)
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        assertTrue(activity.findViewById<SwitchCompat>(R.id.shizuku_enabled).isChecked)
        assertTrue(activity.findViewById<SwitchCompat>(R.id.shizuku_boost).isChecked)
        assertTrue(activity.findViewById<SwitchCompat>(R.id.shizuku_shell_fallback).isChecked)
        assertFalse(Prefs.loadShizukuFusedOff(activity))
    }

    @Test
    fun `首页主卡实时指标与连接信息随状态更新`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        LinkBus.update {
            it.copy(running = true, role = Role.SENDER, speed = 10f, accuracy = 5f, rateHz = 1f)
        }
        shadowOf(activity.mainLooper).idle()
        // 10 m/s = 36 km/h
        assertEquals("36", activity.findViewById<TextView>(R.id.hero_speed).text.toString())
        assertEquals("±5.0 m", activity.findViewById<TextView>(R.id.hero_acc).text.toString())
        assertTrue(activity.findViewById<TextView>(R.id.hero_pair).text.toString().contains("房间码"))
        activity.findViewById<Button>(R.id.btn_copy_pair).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `高级参数开关持久化且恢复本机定位不崩溃`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val predict = activity.findViewById<SwitchCompat>(R.id.predict_toggle)
        val bridge = activity.findViewById<SwitchCompat>(R.id.bridge_toggle)
        assertTrue(predict.isChecked)
        assertTrue(bridge.isChecked)
        predict.isChecked = false
        bridge.isChecked = false
        shadowOf(activity.mainLooper).idle()
        assertFalse(Prefs.loadPredictEnabled(activity))
        assertFalse(Prefs.loadBridgeEnabled(activity))
        activity.findViewById<Button>(R.id.btn_restore_loc).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `清除日志与地图查看按钮可用`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        activity.findViewById<Button>(R.id.btn_clear_log).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals("暂无日志", activity.findViewById<TextView>(R.id.logs).text.toString())
        // 卫星页：没有定位时点地图查看只提示复制，不崩溃
        activity.findViewById<LinearLayout>(R.id.dock_sat).performClick()
        shadowOf(activity.mainLooper).idle()
        assertTrue(activity.findViewById<Button>(R.id.btn_open_map) != null)
        activity.findViewById<Button>(R.id.btn_open_map).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `关于页版本号连点七次不崩溃`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        repeat(7) {
            activity.findViewById<TextView>(R.id.about_version).performClick()
            shadowOf(activity.mainLooper).idle()
        }
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `首页悬浮窗快捷按钮切换保活开关`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val btn = activity.findViewById<Button>(R.id.btn_overlay_quick)
        assertTrue(btn.text.toString().contains("悬浮窗"))
        btn.performClick()
        shadowOf(activity.mainLooper).idle()
        assertTrue(Prefs.loadKeepAlive(activity))
        activity.findViewById<Button>(R.id.btn_overlay_quick).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(Prefs.loadKeepAlive(activity))
    }

    @Test
    fun `随机六位配对码与主卡配对码展示`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        activity.findViewById<Button>(R.id.btn_gen_sid).performClick()
        shadowOf(activity.mainLooper).idle()
        val sid = activity.findViewById<android.widget.EditText>(R.id.sid).text.toString()
        assertTrue("应为 6 位数字：$sid", sid.matches(Regex("\\d{6}")))
        val pair = activity.findViewById<TextView>(R.id.hero_pair).text.toString()
        assertTrue(pair.contains("配对码 ${sid.substring(0, 3)} ${sid.substring(3)}"))
    }

    @Test
    fun `剪贴板一键粘贴连接信息填入地址端口与房间码`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val cm = activity.getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("t", "192.168.1.9:7007 配对码 569 148"))
        activity.findViewById<Button>(R.id.btn_paste_host).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals("192.168.1.9", activity.findViewById<android.widget.EditText>(R.id.host).text.toString())
        assertEquals("7007", activity.findViewById<android.widget.EditText>(R.id.port).text.toString())
        assertEquals("569148", activity.findViewById<android.widget.EditText>(R.id.sid).text.toString())
    }

    @Test
    fun `详细诊断日志限时开关与历史设备展示`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        Prefs.addRecentHost(app, "10.0.0.8")
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        assertTrue(activity.findViewById<TextView>(R.id.recent_hosts).text.toString().contains("10.0.0.8"))

        val sw = activity.findViewById<SwitchCompat>(R.id.diag_log_toggle)
        assertFalse(sw.isChecked)
        sw.isChecked = true
        shadowOf(activity.mainLooper).idle()
        assertTrue(Prefs.isVerbose(activity))
        assertTrue(activity.findViewById<TextView>(R.id.diag_log_hint).text.toString().contains("运行中"))
        sw.isChecked = false
        shadowOf(activity.mainLooper).idle()
        assertFalse(Prefs.isVerbose(activity))
    }

    @Test
    fun `保活已开启时授权页开关与状态文字保持一致`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        Prefs.saveKeepAlive(app, true)
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val sw = activity.findViewById<SwitchCompat>(R.id.keepalive)
        assertTrue("保活已开启时开关必须为开", sw.isChecked)
        assertEquals("已开启", activity.findViewById<TextView>(R.id.keepalive_state).text.toString())

        // 通过连接页快捷按钮关闭，授权页开关与状态同步变化
        activity.findViewById<Button>(R.id.btn_overlay_quick).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.findViewById<SwitchCompat>(R.id.keepalive).isChecked)
        assertEquals("未开启", activity.findViewById<TextView>(R.id.keepalive_state).text.toString())
    }

    @Test
    fun `开始前检查有未完成项时保持展开且不显示折叠箭头`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        assertEquals(android.view.View.VISIBLE, activity.findViewById<LinearLayout>(R.id.step_body).visibility)
        assertEquals(android.view.View.GONE, activity.findViewById<TextView>(R.id.step_arrow).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.step_summary).text.toString().contains("还差"))
    }

    @Test
    fun `按钮使用原生Button不再被MaterialButton覆盖样式`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        for (id in listOf(R.id.btn_clear_log, R.id.btn_diag_run, R.id.btn_restore_loc, R.id.btn_copy_pair)) {
            val v = activity.findViewById<android.view.View>(id)
            assertTrue("控件 $id 应为 android.widget.Button", v is android.widget.Button)
            assertFalse(
                "控件 $id 不应是 MaterialButton（会覆盖背景造成蓝底蓝字）",
                v is com.google.android.material.button.MaterialButton
            )
        }
        // 运行日志已回到连接页
        assertTrue(activity.findViewById<android.view.View>(R.id.logs) != null)
    }
    @Test
    fun `注入档案卡片标明仅接收端生效`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val tag = activity.findViewById<TextView>(R.id.profile_scope_tag)
        assertTrue("缺少仅接收端提示标签", tag != null && tag.text.toString().contains("仅接收端"))
        val state = activity.findViewById<TextView>(R.id.profile_state).text.toString()
        assertTrue("当前选择文案应标明仅接收端生效，实际：$state", state.contains("仅接收端生效"))
    }
    @Test
    fun `实时状态包含卫星信号强度与参与定位瓦片`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val sig = activity.findViewById<TextView>(R.id.link_sig)
        val sub = activity.findViewById<TextView>(R.id.link_sig_sub)
        val sats = activity.findViewById<TextView>(R.id.link_sats)
        assertTrue("实时状态缺少卫星信号瓦片", sig != null && sub != null && sats != null)
        assertEquals("无卫星数据时信号强度应显示 —", "—", sig.text.toString())
        assertEquals("0/0", sats.text.toString())
    }
}
