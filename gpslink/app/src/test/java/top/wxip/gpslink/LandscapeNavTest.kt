package top.wxip.gpslink

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 横屏左侧导航栏 / 竖屏底部导航栏布局回归 */
@RunWith(RobolectricTestRunner::class)
class LandscapeNavTest {

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun `横屏导航栏在左侧竖排`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val dock = activity.findViewById<View>(R.id.dock)
        val parent = dock.parent as? ViewGroup
        assertTrue("横屏 dock 应放在横向根容器里（左侧栏）", parent is LinearLayout && parent.orientation == LinearLayout.HORIZONTAL)
        val width = dock.layoutParams?.width ?: 0
        assertTrue("横屏 dock 应是固定窄列而不是整宽", width > 0 && width <= (160 * activity.resources.displayMetrics.density).toInt())
        // 5 个导航项都在且可找到
        for (id in intArrayOf(R.id.dock_link, R.id.dock_sat, R.id.dock_access, R.id.dock_settings, R.id.dock_about)) {
            assertTrue(activity.findViewById<View>(id) != null)
        }
        // 页面容器仍存在
        assertTrue(activity.findViewById<View>(R.id.page_link) != null)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `竖屏导航栏仍在底部`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val dock = activity.findViewById<View>(R.id.dock)
        val lp = dock.layoutParams as? android.widget.FrameLayout.LayoutParams
        assertTrue("竖屏 dock 应保持底部 gravity", lp != null && lp.gravity == (android.view.Gravity.BOTTOM))
        assertEquals(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dock.layoutParams.width)
    }
}
