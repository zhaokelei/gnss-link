package top.wxip.gpslink

import android.content.res.Configuration
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.Prefs

/**
 * 横竖屏启动、强制横竖屏偏好与真实 configurationChange 重排防闪退回归测试。
 * 覆盖 Android 4.4（API 19）到 Android 14（API 34）。
 */
@RunWith(RobolectricTestRunner::class)
class OrientationCrashTest {

    private fun cfgFor(base: Configuration, landscape: Boolean): Configuration {
        val c = Configuration(base)
        if (landscape) {
            c.orientation = Configuration.ORIENTATION_LANDSCAPE
            c.screenWidthDp = 891
            c.screenHeightDp = 411
            c.smallestScreenWidthDp = 411
        } else {
            c.orientation = Configuration.ORIENTATION_PORTRAIT
            c.screenWidthDp = 411
            c.screenHeightDp = 891
            c.smallestScreenWidthDp = 411
        }
        return c
    }

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `竖屏启动后真实切换横屏再切回竖屏不崩溃且保留状态`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(activity.mainLooper).idle()

        // 旋转前修改状态：选接收定位、切到卫星页、展开日志
        activity.findViewById<RadioGroup>(R.id.role).check(R.id.role_receive)
        activity.findViewById<View>(R.id.dock_sat).performClick()
        activity.findViewById<Button>(R.id.btn_log_toggle).performClick()
        shadowOf(activity.mainLooper).idle()

        // 竖 -> 横：走真实 configurationChange，触发 layout-land 重排
        controller.configurationChange(cfgFor(activity.resources.configuration, true))
        shadowOf(activity.mainLooper).idle()
        assertEquals(Configuration.ORIENTATION_LANDSCAPE, activity.resources.configuration.orientation)
        assertNotNull(activity.findViewById<RadioGroup>(R.id.role))
        assertTrue(activity.findViewById<android.widget.RadioButton>(R.id.role_receive).isChecked)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_sat).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.page_link).visibility)
        assertEquals("收起 ▴", activity.findViewById<Button>(R.id.btn_log_toggle).text.toString())

        // 横 -> 竖：再切回竖屏资源
        controller.configurationChange(cfgFor(activity.resources.configuration, false))
        shadowOf(activity.mainLooper).idle()
        assertEquals(Configuration.ORIENTATION_PORTRAIT, activity.resources.configuration.orientation)
        assertTrue(activity.findViewById<android.widget.RadioButton>(R.id.role_receive).isChecked)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.page_sat).visibility)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun `横屏启动后手动触发竖屏 onConfigurationChanged`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.onConfigurationChanged(cfgFor(activity.resources.configuration, false))
        shadowOf(activity.mainLooper).idle()
        assertNotNull(activity.findViewById<RadioGroup>(R.id.role))
    }

    @Test
    @Config(sdk = [19], qualifiers = "w720dp-h360dp-land")
    fun `安卓4_4横屏车机分辨率启动`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        assertNotNull(activity)
        // 4.4 下 ellipsize 必须被清除（含 GnssTileValue 与按钮），避免 TextUtils.ellipsize 越界
        val withEllipsize = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView && v.ellipsize != null) {
                withEllipsize.add(v.text.toString())
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(activity.window.decorView)
        assertTrue("Android 4.4 不应残留 ellipsize：$withEllipsize", withEllipsize.isEmpty())
        // 4.4 低版本电池优化恒视为就绪，不应提示去开启电池权限
        assertEquals("开启保活", activity.findViewById<Button>(R.id.step_keep_btn).text.toString())
        // 4.4 横屏日志高度应是合法正值且不会超出屏幕
        assertTrue(activity.findViewById<TextView>(R.id.logs).layoutParams.height > 0)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `安卓5以上保留单行省略号效果`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertEquals(TextUtils.TruncateAt.END, activity.findViewById<TextView>(R.id.hero_pair).ellipsize)
        assertNotNull(activity)
    }

    @Test
    @Config(sdk = [19], qualifiers = "w720dp-h360dp-land")
    fun `安卓4_4横屏设备竖屏到横屏真实切换不闪退`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(activity.mainLooper).idle()
        controller.configurationChange(cfgFor(activity.resources.configuration, false))
        shadowOf(activity.mainLooper).idle()
        controller.configurationChange(cfgFor(activity.resources.configuration, true))
        shadowOf(activity.mainLooper).idle()
        assertNotNull(activity.findViewById<RadioGroup>(R.id.role))
    }

    @Test
    @Config(sdk = [23], qualifiers = "w640dp-h360dp-land")
    fun `安卓6横屏640x360启动`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertNotNull(activity)
    }

    @Test
    @Config(sdk = [28], qualifiers = "w640dp-h360dp-land")
    fun `安卓9横屏640x360启动`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertNotNull(activity)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w915dp-h412dp-land")
    fun `安卓14宽屏横屏启动`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertNotNull(activity)
    }

    @Test
    @Config(sdk = [33])
    fun `保存了强制横屏偏好后冷启动`() {
        Prefs.saveOrientation(RuntimeEnvironment.getApplication(), "landscape")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        shadowOf(controller.get().mainLooper).idle()
        assertNotNull(controller.get())
        controller.configurationChange(cfgFor(controller.get().resources.configuration, true))
        shadowOf(controller.get().mainLooper).idle()
        assertNotNull(controller.get().findViewById<RadioGroup>(R.id.role))
    }

    @Test
    @Config(sdk = [33])
    fun `保存了强制竖屏偏好后在横屏设备冷启动`() {
        Prefs.saveOrientation(RuntimeEnvironment.getApplication(), "portrait")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        shadowOf(controller.get().mainLooper).idle()
        assertNotNull(controller.get())
        controller.configurationChange(cfgFor(controller.get().resources.configuration, false))
        shadowOf(controller.get().mainLooper).idle()
        assertNotNull(controller.get().findViewById<RadioGroup>(R.id.role))
    }
}
