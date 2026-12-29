package top.wxip.gpslink

import android.Manifest
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.Prefs
import org.robolectric.shadows.ShadowLooper

/**
 * 1.4.0 新增行为的回归测试：
 *  - 未授予定位权限时界面照常渲染、显示引导条，点「开始」不崩溃；
 *  - 首次打开会主动申请定位权限（记录 asked 标记），不会每次冷启动都重复弹；
 *  - 注入档案 5 张卡片可选并写入偏好；
 *  - 自动重连开关写入偏好。
 *
 * Robolectric 默认不授予任何运行时权限，正好覆盖「用户拒绝授权」的场景。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PermissionUiTest {

    private fun launch(): MainActivity =
        Robolectric.buildActivity(MainActivity::class.java).setup().get()

    @Test
    fun `未授权定位时界面正常渲染并由开始前检查引导`() {
        val activity = launch()
        // 首次启动期间不重复显示顶部横幅（普通未授权由「开始前检查」第 1 项 + 系统权限框承担；
        // 横幅只在被系统永久拒绝、或非首次冷启动仍缺定位时出现），避免重复提醒
        assertEquals(View.GONE, activity.findViewById<View>(R.id.perm_banner).visibility)
        val steps = activity.findViewById<TextView>(R.id.hero_steps).text.toString()
        assertTrue("未授权时进度提示应提到定位权限，实际：$steps", steps.contains("定位权限"))
        val permHint = activity.findViewById<TextView>(R.id.step_perm_hint).text.toString()
        assertTrue("权限行应提示需要精确定位权限，实际：$permHint", permHint.contains("精确定位"))

        // 未授权状态点「开始」：只提示并引导，不能崩溃、不能把界面卡死
        activity.findViewById<Button>(R.id.start).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.isFinishing)
        assertTrue(activity.findViewById<Button>(R.id.start).isEnabled)
    }

    @Test
    fun `首次打开主动申请定位权限并记录标记`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        assertTrue(
            "首次打开应主动申请过定位权限",
            Prefs.wasLocationAsked(activity)
        )
        // 再启动一次不会重复走首次引导（标记仍在，界面依旧可正常渲染）
        val second = launch()
        assertTrue(Prefs.wasLocationAsked(second))
        assertEquals(View.VISIBLE, second.findViewById<View>(R.id.perm_banner).visibility)
    }

    @Test
    fun `未授权时打开授权页与设置页不崩溃`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        activity.findViewById<LinearLayout>(R.id.dock_access).performClick()
        activity.findViewById<LinearLayout>(R.id.dock_settings).performClick()
        activity.findViewById<LinearLayout>(R.id.dock_sat).performClick()
        activity.findViewById<LinearLayout>(R.id.dock_about).performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.isFinishing)
    }

    /** 取出注入档案网格里的所有档案卡片（带 tag 的 LinearLayout），跳过占位 View */
    private fun profileCards(activity: MainActivity): List<LinearLayout> {
        val host = activity.findViewById<LinearLayout>(R.id.profile_list)
        val out = ArrayList<LinearLayout>()
        for (i in 0 until host.childCount) {
            val row = host.getChildAt(i) as? LinearLayout ?: continue
            for (j in 0 until row.childCount) {
                val card = row.getChildAt(j) as? LinearLayout ?: continue
                if (card.tag != null) out.add(card)
            }
        }
        return out
    }

    @Test
    fun `注入档案五张卡片可选并持久化`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val cards = profileCards(activity)
        assertEquals(5, cards.size)

        val fused = cards.first { it.tag == "fused" }
        fused.performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals("fused", Prefs.loadInjectProfile(activity))
        assertTrue("选中卡片应处于 selected 状态", fused.isSelected)
        assertFalse(cards.first { it.tag == "auto" }.isSelected)

        cards.first { it.tag == "gps_only" }.performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals("gps_only", Prefs.loadInjectProfile(activity))
    }

    @Test
    fun `自动重连开关写入偏好并可清除上次发送端`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val sw = activity.findViewById<SwitchCompat>(R.id.auto_reconnect)
        assertTrue("默认应开启自动重连", sw.isChecked)

        sw.isChecked = false
        shadowOf(activity.mainLooper).idle()
        assertFalse(Prefs.loadAutoReconnect(activity))

        Prefs.saveLastSender(activity, "192.168.1.9")
        activity.findViewById<Button>(R.id.btn_clear_last_sender).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals("", Prefs.loadLastSender(activity))
    }

    @Test
    fun `定位权限被授予后引导条消失且步骤打勾`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.perm_banner).visibility)
        assertEquals("✓", activity.findViewById<TextView>(R.id.step_perm_dot).text.toString())
        assertEquals("已授权", activity.findViewById<Button>(R.id.step_perm_btn).text.toString())
    }
}
