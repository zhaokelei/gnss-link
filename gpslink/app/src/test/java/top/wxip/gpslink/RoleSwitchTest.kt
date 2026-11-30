package top.wxip.gpslink

import android.widget.Button
import android.widget.RadioGroup
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
}
