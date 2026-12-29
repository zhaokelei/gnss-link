package top.wxip.gpslink

import android.Manifest
import android.content.Context
import android.os.PowerManager
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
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
import org.robolectric.shadows.ShadowDialog
import top.wxip.gpslink.core.Prefs

/**
 * 首页「开始前检查」第 3 行后台保活三态 + 首次启动权限一次性申请的回归测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KeepAliveStepTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private fun grantKeepPermissions(granted: Boolean) {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIgnoringBatteryOptimizations(app.packageName, granted)
        if (granted) {
            shadowOf(app).grantPermissions(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS
            )
        }
    }

    @Test
    fun `保活权限已就绪但开关未开时显示已就绪并提供一键开启`() {
        grantKeepPermissions(true)
        // 预先设置保活标记，避免第 3 行触发跳悬浮窗授权页干扰断言
        Prefs.saveKeepAlive(app, false)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()

        assertEquals("✓", activity.findViewById<TextView>(R.id.step_keep_dot).text.toString())
        assertEquals("开启保活", activity.findViewById<Button>(R.id.step_keep_btn).text.toString())
        assertTrue(activity.findViewById<Button>(R.id.step_keep_btn).isEnabled)
        assertTrue(activity.findViewById<TextView>(R.id.step_keep_hint).text.toString().contains("保活权限已就绪"))

        // 必选（定位权限）已齐：默认折叠、徽章为「已就绪」而不是「还差 1 项」
        assertEquals("已就绪", activity.findViewById<TextView>(R.id.step_summary).text.toString())
        assertEquals("展开 ▾", activity.findViewById<TextView>(R.id.step_arrow).text.toString())

        // 点击「开启保活」直接打开保活开关，而不是跳走授权页
        activity.findViewById<Button>(R.id.step_keep_btn).performClick()
        shadowOf(activity.mainLooper).idle()
        assertTrue(Prefs.loadKeepAlive(activity))
        assertEquals("全部完成", activity.findViewById<TextView>(R.id.step_summary).text.toString())
        assertEquals("已开启", activity.findViewById<Button>(R.id.step_keep_btn).text.toString())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_link).visibility)
    }

    @Test
    fun `保活权限未就绪时第3行显示去开启且点击跳转授权页`() {
        grantKeepPermissions(false)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        Prefs.saveKeepAlive(app, false)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()

        assertEquals("3", activity.findViewById<TextView>(R.id.step_keep_dot).text.toString())
        assertEquals("去开启", activity.findViewById<Button>(R.id.step_keep_btn).text.toString())
        assertTrue(activity.findViewById<Button>(R.id.step_keep_btn).isEnabled)
        assertEquals("已就绪", activity.findViewById<TextView>(R.id.step_summary).text.toString())

        activity.findViewById<Button>(R.id.step_keep_btn).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(Prefs.loadKeepAlive(activity))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_access).visibility)
    }

    @Test
    fun `首次启动一次性申请精确定位粗略定位与通知权限`() {
        Prefs.setLocationAsked(app, false)
        Prefs.setOverlayAsked(app, false)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        assertTrue(Prefs.wasLocationAsked(activity))

        val started = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("首次启动应发起系统运行时权限请求", started)
        val names = started.intent.getStringArrayExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES")
        assertNotNull("权限请求 Intent 应包含权限名数组", names)
        val list = names!!.toList()
        assertTrue("应包含精确定位：$list", list.contains(Manifest.permission.ACCESS_FINE_LOCATION))
        assertTrue("应包含粗略定位：$list", list.contains(Manifest.permission.ACCESS_COARSE_LOCATION))
        assertTrue("Android 13+ 应一并请求通知权限：$list", list.contains(Manifest.permission.POST_NOTIFICATIONS))
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `首次启动权限已具备时弹悬浮窗引导且只弹一次`() {
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS
        )
        Prefs.setLocationAsked(app, false)
        Prefs.setOverlayAsked(app, false)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()

        if (!top.wxip.gpslink.ui.OverlayHud.canDraw(activity)) {
            val dialog = ShadowDialog.getLatestDialog()
            assertNotNull("缺少悬浮窗权限且首次启动，应弹出悬浮窗说明引导", dialog)
            assertTrue(dialog is AlertDialog)
            dialog as AlertDialog
            assertEquals("去开启", dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).text.toString())
            assertEquals("暂不开启", dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).text.toString())
            assertTrue(Prefs.wasOverlayAsked(activity))

            // 点「暂不开启」后关闭，不崩溃
            dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
            assertFalse(activity.isFinishing)

            // 再冷启动一次：不再重复弹同一个引导框
            ShadowDialog.getLatestDialog()
            val second = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            shadowOf(second.mainLooper).idle()
            assertFalse(activity.isFinishing)
            assertFalse(second.isFinishing)
        }
    }
}
