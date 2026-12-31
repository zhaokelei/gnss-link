package top.wxip.gpslink

import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.Prefs

/** 1.5.2：角色/频率/传输方式/输入框持久化与模块状态展示回归 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PersistenceTest {

    @Test
    fun `接收定位角色重启后自动恢复`() {
        val app = RuntimeEnvironment.getApplication()
        val c1 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a1 = c1.get()
        shadowOf(a1.mainLooper).idle()
        a1.findViewById<RadioGroup>(R.id.role).check(R.id.role_receive)
        shadowOf(a1.mainLooper).idle()
        assertEquals("RECEIVER", Prefs.loadLastRole(app))
        assertEquals("接收另一台手机的定位", a1.findViewById<TextView>(R.id.action_title).text.toString())
        c1.pause()

        val c2 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a2 = c2.get()
        shadowOf(a2.mainLooper).idle()
        assertEquals("接收定位的选择重启后应保留", R.id.role_receive, a2.findViewById<RadioGroup>(R.id.role).checkedRadioButtonId)
        assertEquals("接收另一台手机的定位", a2.findViewById<TextView>(R.id.action_title).text.toString())
        c2.pause()
    }

    @Test
    fun `发送采样与接收注入频率切换即保存且重启恢复`() {
        val app = RuntimeEnvironment.getApplication()
        val c1 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a1 = c1.get()
        shadowOf(a1.mainLooper).idle()
        a1.findViewById<RadioGroup>(R.id.sample).check(R.id.sample_500)
        a1.findViewById<RadioGroup>(R.id.inject).check(R.id.inject_200)
        shadowOf(a1.mainLooper).idle()
        assertEquals(500, Prefs.loadSend(app).intervalMs)
        assertEquals(200, Prefs.loadInject(app))
        c1.pause()

        val c2 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a2 = c2.get()
        shadowOf(a2.mainLooper).idle()
        assertEquals("发送采样频率重启后应保留 2Hz", R.id.sample_500, a2.findViewById<RadioGroup>(R.id.sample).checkedRadioButtonId)
        assertEquals("接收注入频率重启后应保留 5Hz", R.id.inject_200, a2.findViewById<RadioGroup>(R.id.inject).checkedRadioButtonId)
        c2.pause()
    }

    @Test
    fun `传输方式切换即保存且重启恢复`() {
        val app = RuntimeEnvironment.getApplication()
        val c1 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a1 = c1.get()
        shadowOf(a1.mainLooper).idle()
        a1.findViewById<RadioGroup>(R.id.mode).check(R.id.mode_bt)
        shadowOf(a1.mainLooper).idle()
        assertEquals("rfcomm", Prefs.loadLink(app))
        c1.pause()

        val c2 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a2 = c2.get()
        shadowOf(a2.mainLooper).idle()
        assertEquals("传输方式重启后应保留安卓蓝牙", R.id.mode_bt, a2.findViewById<RadioGroup>(R.id.mode).checkedRadioButtonId)
        c2.pause()
    }

    @Test
    fun `连接参数输入框与NMEA端口在离开页面时保存`() {
        val app = RuntimeEnvironment.getApplication()
        val c1 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a1 = c1.get()
        shadowOf(a1.mainLooper).idle()
        a1.findViewById<EditText>(R.id.host).setText("192.168.10.88")
        a1.findViewById<EditText>(R.id.port).setText("7100")
        a1.findViewById<EditText>(R.id.sid).setText("123456")
        a1.findViewById<EditText>(R.id.nmea_port).setText("10111")
        c1.pause()
        val cfg = Prefs.loadSend(app)
        assertEquals("192.168.10.88", cfg.host)
        assertEquals(7100, cfg.port)
        assertEquals("123456", cfg.sid)
        assertEquals(10111, Prefs.loadNmeaPort(app))

        val c2 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a2 = c2.get()
        shadowOf(a2.mainLooper).idle()
        assertEquals("192.168.10.88", a2.findViewById<EditText>(R.id.host).text.toString())
        assertEquals("7100", a2.findViewById<EditText>(R.id.port).text.toString())
        assertEquals("123456", a2.findViewById<EditText>(R.id.sid).text.toString())
        assertEquals("10111", a2.findViewById<EditText>(R.id.nmea_port).text.toString())
        c2.pause()
    }

    @Test
    fun `授权页显示模块运行状态`() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = c.get()
        shadowOf(a.mainLooper).idle()
        val state = a.findViewById<TextView>(R.id.root_module_state)
        assertNotNull("root_module_state 应存在", state)
        val text = state.text.toString()
        assertTrue("应显示模块状态行: $text", text.startsWith("模块状态："))
        assertTrue("无 LSPosed 环境应显示未检测到: $text", text.contains("未检测到 LSPosed"))
        c.pause()
    }
}
