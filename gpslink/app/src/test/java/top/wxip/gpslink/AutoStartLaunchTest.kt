package top.wxip.gpslink

import android.Manifest
import android.content.Intent
import androidx.appcompat.widget.SwitchCompat
import android.widget.RadioGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import top.wxip.gpslink.service.BootReceiver

/** 1.5.6：开机自启 / 启动 App 后自动运行（独立开关 + 自动接收或发送角色）回归 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutoStartLaunchTest {

    @Test
    fun `开机自启与启动后自动运行是两个独立配置默认关闭`() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(Prefs.loadAutoStart(app))
        assertFalse(Prefs.loadAutoLaunch(app))
        assertEquals("默认自动开始接收", "receiver", Prefs.loadAutoRole(app))

        Prefs.saveAutoStart(app, true)
        assertTrue(Prefs.loadAutoStart(app))
        assertFalse("只开开机自启不应顺带开启启动后自动运行", Prefs.loadAutoLaunch(app))
        Prefs.saveAutoStart(app, false)
        Prefs.saveAutoLaunch(app, true)
        assertTrue(Prefs.loadAutoLaunch(app))
        assertFalse("反过来也一样独立", Prefs.loadAutoStart(app))

        Prefs.saveAutoRole(app, "sender")
        assertEquals("sender", Prefs.loadAutoRole(app))
        Prefs.saveAutoRole(app, "receiver")
        assertEquals("receiver", Prefs.loadAutoRole(app))
    }

    @Test
    fun `设置页可分别开关并选择自动接收或发送且重启恢复`() {
        val app = RuntimeEnvironment.getApplication()
        val c1 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a1 = c1.get()
        shadowOf(a1.mainLooper).idle()

        val boot = a1.findViewById<SwitchCompat>(R.id.autostart)
        val launch = a1.findViewById<SwitchCompat>(R.id.autolaunch)
        val role = a1.findViewById<RadioGroup>(R.id.auto_role)
        assertNotNull("开机自启开关应存在", boot)
        assertNotNull("启动 App 后自动运行开关应存在", launch)
        assertNotNull("自动运行角色选择应存在", role)
        assertFalse(boot.isChecked)
        assertFalse(launch.isChecked)

        boot.performClick()
        launch.performClick()
        role.check(R.id.auto_role_send)
        shadowOf(a1.mainLooper).idle()

        assertTrue(Prefs.loadAutoStart(app))
        assertTrue(Prefs.loadAutoLaunch(app))
        assertEquals("sender", Prefs.loadAutoRole(app))
        val hint = a1.findViewById<TextView>(R.id.autostart_hint).text.toString()
        assertTrue("提示应显示当前配置: $hint", hint.contains("开机自启 已开启") && hint.contains("启动 App 后自动运行 已开启") && hint.contains("自动开始发送"))
        c1.pause()

        val c2 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a2 = c2.get()
        shadowOf(a2.mainLooper).idle()
        assertTrue("开机自启开关应恢复", a2.findViewById<SwitchCompat>(R.id.autostart).isChecked)
        assertTrue("启动后自动运行开关应恢复", a2.findViewById<SwitchCompat>(R.id.autolaunch).isChecked)
        assertEquals("自动运行角色应恢复自动开始发送", R.id.auto_role_send, a2.findViewById<RadioGroup>(R.id.auto_role).checkedRadioButtonId)
        c2.pause()
    }

    @Test
    fun `开机自启按自动运行角色分别启动接收或发送`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        Prefs.saveAutoStart(app, true)

        Prefs.saveAutoRole(app, "receiver")
        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        val first = shadowOf(app).nextStartedService
        assertNotNull("自动开始接收应启动 ReceiveService", first)
        assertTrue("应以 ReceiveService 启动: ${first.component}", first.component?.className?.endsWith("ReceiveService") == true)

        Prefs.saveAutoRole(app, "sender")
        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        val second = shadowOf(app).nextStartedService
        assertNotNull("自动开始发送应启动 SendService", second)
        assertTrue("应以 SendService 启动: ${second.component}", second.component?.className?.endsWith("SendService") == true)
    }

    @Test
    fun `关闭开机自启时开机广播不启动任何服务`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        Prefs.saveAutoStart(app, false)
        Prefs.saveAutoRole(app, "receiver")
        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(null, shadowOf(app).nextStartedService)
    }

    @Test
    fun `主界面与开机广播已接入自动运行逻辑`() {
        val boot = java.io.File("src/main/java/top/wxip/gpslink/service/BootReceiver.kt").readText()
        assertTrue(boot.contains("Prefs.loadAutoRole(context)"))
        assertTrue(boot.contains("ReceiveService.start("))
        assertTrue(boot.contains("SendService.start("))
        val main = java.io.File("src/main/java/top/wxip/gpslink/MainActivity.kt").readText()
        assertTrue(main.contains("maybeAutoStartOnLaunch()"))
        assertTrue(main.contains("Prefs.loadAutoLaunch(this)"))
        assertTrue(main.contains("Prefs.loadAutoRole(this)"))
        assertTrue(main.contains("\"autolaunch\""))
        assertTrue(main.contains("\"auto-role\""))
        assertTrue(main.contains("启动后自动开始"))
    }
}
