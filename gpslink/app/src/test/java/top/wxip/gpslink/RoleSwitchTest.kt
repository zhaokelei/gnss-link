package top.wxip.gpslink

import android.widget.Button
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
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import top.wxip.gpslink.core.LinkBus
import top.wxip.gpslink.core.Role

/**
 * 角色切换的界面回归测试。
 *
 * 线上 bug（1.3.13 修复）：车机横屏下点「接收模式」没反应，主按钮还停在「开始共享」。
 * 原因是 `layout-land/page_settings.xml` 少了 `mode_ble` / `link_hint`，
 * `applyModeUi` 里 findViewById 拿到 null 抛 NPE，被 render 的 try/catch 吞掉，
 * 连带 `uiBinding` 卡在 true，之后所有切换都被 `if (!uiBinding)` 挡掉。
 *
 * 这两个用例分别跑竖屏和横屏，必须都通过。
 */
@RunWith(RobolectricTestRunner::class)
class RoleSwitchTest {

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `竖屏下切换接收模式按钮变为开始接收`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<RadioGroup>(R.id.role).check(R.id.role_receive)
        assertEquals("开始接收", activity.findViewById<Button>(R.id.start).text.toString())
    }

    @Test
    @Config(sdk = [33], qualifiers = "w1024dp-h600dp-land")
    fun `横屏下切换接收模式按钮变为开始接收`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<RadioGroup>(R.id.role).check(R.id.role_receive)
        assertEquals("开始接收", activity.findViewById<Button>(R.id.start).text.toString())
    }

    @Test
    @Config(sdk = [33], qualifiers = "w1024dp-h600dp-land")
    fun `横屏下切回发送模式按钮回到开始共享`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<RadioGroup>(R.id.role).check(R.id.role_receive)
        activity.findViewById<RadioGroup>(R.id.role).check(R.id.role_send)
        assertEquals("开始共享", activity.findViewById<Button>(R.id.start).text.toString())
    }

    @Test
    @Config(sdk = [33])
    fun `切换传输方式后界面仍可切角色`() {
        // 覆盖 uiBinding 卡死的回归：先切链路，再切角色，按钮必须还能变
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.findViewById<RadioGroup>(R.id.mode).check(R.id.mode_bt)
        activity.findViewById<RadioGroup>(R.id.mode).check(R.id.mode_lan)
        activity.findViewById<RadioGroup>(R.id.role).check(R.id.role_receive)
        assertEquals("开始接收", activity.findViewById<Button>(R.id.start).text.toString())
    }

    @After
    fun tearDown() {
        LinkBus.reset()
    }

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `共享运行中不能切换到接收定位`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        LinkBus.update { it.copy(running = true, role = Role.SENDER, online = true) }
        shadowOf(activity.mainLooper).idle()

        val role = activity.findViewById<RadioGroup>(R.id.role)
        // 两个分段都被禁用，且主按钮显示停止共享
        assertFalse(activity.findViewById<android.widget.RadioButton>(R.id.role_send).isEnabled)
        assertFalse(activity.findViewById<android.widget.RadioButton>(R.id.role_receive).isEnabled)
        assertEquals("停止共享", activity.findViewById<Button>(R.id.start).text.toString())

        // 即使代码里强行 check 接收，也会被恢复为发送并给出提示
        role.check(R.id.role_receive)
        shadowOf(activity.mainLooper).idle()
        assertEquals(R.id.role_send, role.checkedRadioButtonId)
        assertEquals("停止共享", activity.findViewById<Button>(R.id.start).text.toString())
        assertTrue(activity.findViewById<TextView>(R.id.hero_steps).text.toString().contains("先停止才能切换角色"))

        // 停止后恢复可切换
        LinkBus.update { it.copy(running = false, role = Role.NONE, online = false) }
        shadowOf(activity.mainLooper).idle()
        assertTrue(activity.findViewById<android.widget.RadioButton>(R.id.role_receive).isEnabled)
        role.check(R.id.role_receive)
        shadowOf(activity.mainLooper).idle()
        assertEquals("开始接收", activity.findViewById<Button>(R.id.start).text.toString())
    }

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `接收运行中不能切换到共享定位`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        LinkBus.update { it.copy(running = true, role = Role.RECEIVER, online = true) }
        shadowOf(activity.mainLooper).idle()

        val role = activity.findViewById<RadioGroup>(R.id.role)
        assertEquals(R.id.role_receive, role.checkedRadioButtonId)
        assertEquals("停止接收", activity.findViewById<Button>(R.id.start).text.toString())

        role.check(R.id.role_send)
        shadowOf(activity.mainLooper).idle()
        assertEquals(R.id.role_receive, role.checkedRadioButtonId)
        assertEquals("停止接收", activity.findViewById<Button>(R.id.start).text.toString())
        assertTrue(activity.findViewById<TextView>(R.id.hero_steps).text.toString().contains("先停止才能切换角色"))
    }
}
