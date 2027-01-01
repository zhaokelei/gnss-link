package top.wxip.gpslink

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import top.wxip.gpslink.core.LinkBus
import top.wxip.gpslink.core.Prefs
import top.wxip.gpslink.core.Role

/**
 * 使用逻辑优化（1.5.8）回归：
 *  - 首次启动 3 步向导（选角色 → 按角色串联授权 → 选连接方式），跳过与完成后不再弹出；
 *  - 首页按角色裁剪（发送端 / 接收端只看到自己需要的项）；
 *  - 自检中心把固定位置与模拟移动自检合并到同一张卡；
 *  - 开始前检查的「一键修复」按待办项切换文案与动作。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LogicOptimizeTest {

    @After
    fun tearDown() {
        LinkBus.reset()
    }

    private fun launch(): MainActivity =
        Robolectric.buildActivity(MainActivity::class.java).setup().get()

    private fun texts(root: View): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView) out.add(v.text.toString())
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    /** 在视图树里找文字包含 needle 的可点击行，点击它 */
    private fun clickRowByText(root: View, needle: String): Boolean {
        var target: View? = null
        fun walk(v: View) {
            if (target != null) return
            if (v is TextView && v.text.toString().contains(needle)) {
                var p: View? = v
                while (p != null) {
                    if (p.isClickable) {
                        target = p
                        return
                    }
                    p = p.parent as? View
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        target?.performClick()
        return target != null
    }

    @Test
    fun `首次启动弹出3步向导并可一路完成保存角色与连接方式`() {
        val app = RuntimeEnvironment.getApplication()
        Prefs.setOnboardDone(app, false)
        val activity = launch()
        shadowOf(activity.mainLooper).idle()

        val dialog = ShadowDialog.getLatestDialog() as? AlertDialog
        assertNotNull("首次启动应弹出新手向导", dialog)
        assertTrue("向导应处于显示状态", dialog!!.isShowing)
        val decor = dialog.window!!.decorView as ViewGroup

        // 第 1 步：选角色
        assertTrue("第 1 步应提示选角色", texts(decor).any { it.contains("哪一端") })
        assertTrue("应提供接收端选项", clickRowByText(decor, "接收端（车机"))
        // 第 2 步：按角色串联授权
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertTrue("第 2 步应提示完成授权", texts(decor).any { it.contains("必需的授权") })
        assertTrue("接收端应显示模拟位置授权一项", texts(decor).any { it.contains("模拟位置授权") })
        // 第 3 步：连接方式
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals("完成", dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertTrue("第 3 步应列出局域网 / 蓝牙连接方式", texts(decor).any { it.contains("局域网（推荐）") })
        assertTrue(clickRowByText(decor, "安卓蓝牙"))
        // 完成：保存标记、角色、连接方式
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(activity.mainLooper).idle()
        assertTrue("完成向导后应写入 onboard 标记", Prefs.onboardDone(activity))
        assertFalse("完成后向导应关闭", dialog.isShowing)
        assertEquals("角色应保存为接收端", Role.RECEIVER.name, Prefs.loadLastRole(activity))
        assertEquals("连接方式应保存为安卓蓝牙", "rfcomm", Prefs.loadLink(activity))
        assertEquals(
            "主界面应同步切到接收定位",
            R.id.role_receive,
            activity.findViewById<android.widget.RadioGroup>(R.id.role).checkedRadioButtonId
        )
    }

    @Test
    fun `跳过向导后不再弹出`() {
        val app = RuntimeEnvironment.getApplication()
        Prefs.setOnboardDone(app, false)
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val dialog = ShadowDialog.getLatestDialog() as? AlertDialog
        assertNotNull(dialog)
        dialog!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(activity.mainLooper).idle()
        assertTrue("跳过后也应写入标记", Prefs.onboardDone(activity))

        // 再次冷启动不应再弹向导
        val second = launch()
        shadowOf(second.mainLooper).idle()
        val latest = ShadowDialog.getLatestDialog()
        assertTrue("已完成引导后不应再弹向导", latest == null || !latest.isShowing)
    }

    @Test
    fun `发送端隐藏注入相关项而接收端隐藏NMEA与发送采样`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()

        // 默认发送端
        assertEquals(View.GONE, activity.findViewById<View>(R.id.verify_line).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.card_profile).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.card_advanced).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.inject).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.sample).visibility)

        // 展开数据记录分组：发送端能看到 NMEA 卡
        activity.findViewById<TextView>(R.id.group_data).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.card_nmea).visibility)

        // 切到接收端
        activity.findViewById<RadioButton>(R.id.role_receive).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.verify_line).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.card_profile).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.card_advanced).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.inject).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.sample).visibility)
        assertEquals("接收端不应看到 NMEA 输出", View.GONE, activity.findViewById<View>(R.id.card_nmea).visibility)
    }

    @Test
    fun `自检中心把普通与Root自检合并到同一张卡`() {
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val presetList = activity.findViewById<View>(R.id.preset_list)
        assertNotNull(presetList)
        val card = presetList.parent
        val ids = listOf(
            R.id.btn_move_normal, R.id.btn_selftest_root, R.id.btn_selftest_module,
            R.id.btn_move_root, R.id.btn_move_module
        )
        for (id in ids) {
            val btn = activity.findViewById<View>(id)
            assertNotNull("自检按钮 $id 应存在", btn)
            assertSame("自检按钮 $id 应与地点列表在同一张卡内", card, btn.parent)
        }
        assertEquals("模拟移动按钮应整宽显示", ViewGroup.LayoutParams.MATCH_PARENT, activity.findViewById<View>(R.id.btn_move_module).layoutParams.width)
    }

    @Test
    fun `开始前检查缺定位权限时显示一键修复`() {
        val app = RuntimeEnvironment.getApplication()
        val ops = app.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        shadowOf(ops).setMode(
            AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), app.packageName, AppOpsManager.MODE_ERRORED
        )
        val activity = launch()
        shadowOf(activity.mainLooper).idle()
        val btn = activity.findViewById<Button>(R.id.btn_step_fix)
        val txt = activity.findViewById<TextView>(R.id.step_fix_text)
        assertEquals(View.VISIBLE, btn.visibility)
        assertEquals("一键授权定位", btn.text.toString())
        assertTrue("应写明卡住的原因", txt.text.toString().contains("精确定位"))

        // 切到接收端前先补上定位权限：缺模拟位置授权 → 一键修复改为去选择模拟位置应用
        shadowOf(app).grantPermissions(
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
        )
        activity.findViewById<RadioButton>(R.id.role_receive).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals("去选择模拟位置应用", activity.findViewById<Button>(R.id.btn_step_fix).text.toString())
    }
}
