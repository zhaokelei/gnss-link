package top.wxip.gpslink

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
import top.wxip.gpslink.core.LinkBus
import top.wxip.gpslink.core.Prefs
import top.wxip.gpslink.core.Role
import top.wxip.gpslink.service.ReceiveService

/**
 * v1.4.4 新增回归：
 *  - 开始/停止合并到同一个主按钮并按状态切换；
 *  - 运行日志只保留最近若干行，旧的自动丢弃；
 *  - 房间码不一致时自动对齐为发送端房间码。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MergeButtonAndRoomCodeTest {

    @After
    fun tearDown() {
        LinkBus.reset()
    }

    @Test
    fun `开始与停止合并到同一个按钮并随状态切换`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        val start = activity.findViewById<Button>(R.id.start)
        val stop = activity.findViewById<Button>(R.id.stop)
        assertEquals("开始共享", start.text.toString())
        assertEquals(android.view.View.GONE, stop.visibility)

        LinkBus.update { it.copy(running = true, role = Role.SENDER, online = true) }
        shadowOf(activity.mainLooper).idle()
        assertEquals("停止共享", activity.findViewById<Button>(R.id.start).text.toString())
        assertEquals(android.view.View.GONE, activity.findViewById<Button>(R.id.stop).visibility)

        LinkBus.update { it.copy(running = true, role = Role.RECEIVER, online = true) }
        shadowOf(activity.mainLooper).idle()
        assertEquals("停止接收", activity.findViewById<Button>(R.id.start).text.toString())
        assertEquals(android.view.View.GONE, activity.findViewById<Button>(R.id.stop).visibility)

        LinkBus.update { it.copy(running = false, role = Role.NONE, online = false) }
        shadowOf(activity.mainLooper).idle()
        activity.findViewById<RadioGroup>(R.id.role).check(R.id.role_receive)
        shadowOf(activity.mainLooper).idle()
        assertEquals("开始接收", activity.findViewById<Button>(R.id.start).text.toString())
        assertEquals(android.view.View.GONE, activity.findViewById<Button>(R.id.stop).visibility)
    }

    @Test
    fun `运行日志只保留最近若干行`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        for (i in 0 until 360) LinkBus.log("line-$i")
        shadowOf(activity.mainLooper).idle()
        val text = activity.findViewById<TextView>(R.id.logs).text.toString()
        val lines = text.lines()
        assertTrue("显示行数不应超过 200，实际 ${lines.size}", lines.size <= 200)
        assertTrue("最后一条应是最新的日志", lines.last().contains("line-359"))
        assertFalse("过老的日志应已被顶走", lines.first().contains("line-0 "))
    }

    @Test
    fun `房间码不一致自动对齐为发送端房间码`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        Prefs.saveSend(app, "", 7007, "1111", 1000)
        val service = Robolectric.buildService(ReceiveService::class.java).create().get()
        val m = ReceiveService::class.java.getDeclaredMethod("adoptSenderRoomCode", String::class.java, String::class.java)
        m.isAccessible = true

        val ok = m.invoke(service, "569148", "192.168.1.50") as Boolean
        assertTrue(ok)
        assertEquals("569148", Prefs.loadSend(service).sid)

        // 空值不接受，避免破坏参数
        val bad = m.invoke(service, "   ", "192.168.1.50") as Boolean
        assertFalse(bad)
        assertEquals("569148", Prefs.loadSend(service).sid)
    }

    @Test
    fun `日志默认折叠显示最新几条展开后显示全部且高度不撑出屏幕`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        for (i in 0 until 30) LinkBus.log("line-$i")
        shadowOf(activity.mainLooper).idle()
        val tv = activity.findViewById<TextView>(R.id.logs)
        assertTrue("默认折叠只显示最新几条: ${tv.text}", tv.text.lines().size <= 6)
        assertTrue(tv.text.contains("line-29"))
        assertTrue(activity.findViewById<Button>(R.id.btn_log_toggle).text.toString().contains("展开"))
        val collapsedH = tv.layoutParams.height

        activity.findViewById<Button>(R.id.btn_log_toggle).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals("展开应显示全部 30 行", 30, tv.text.lines().size)
        assertTrue("展开后高度应增大", tv.layoutParams.height >= collapsedH)
        assertTrue(tv.layoutParams.height <= activity.resources.displayMetrics.heightPixels * 0.45f)
        assertTrue(activity.findViewById<Button>(R.id.btn_log_toggle).text.toString().contains("收起"))

        activity.findViewById<Button>(R.id.btn_log_toggle).performClick()
        shadowOf(activity.mainLooper).idle()
        assertTrue(tv.text.lines().size <= 6)
        assertEquals(collapsedH, tv.layoutParams.height)
    }

    private fun containsView(root: android.view.View, id: Int): Boolean {
        if (root.id == id) return true
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                if (containsView(root.getChildAt(i), id)) return true
            }
        }
        return false
    }

    private fun cardOf(v: android.view.View, mustContainId: Int): android.view.View {
        var cur: android.view.View? = v
        while (cur != null) {
            val p = cur.parent as? android.view.View
            if (p == null || containsView(cur, mustContainId)) return cur
            cur = p
        }
        return v
    }

    @Test
    fun `日志展开按钮和条数归属运行日志卡而不在实时状态卡`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        val toggle = activity.findViewById<android.view.View>(R.id.btn_log_toggle)
        val count = activity.findViewById<android.view.View>(R.id.log_count)
        val header = activity.findViewById<android.view.View>(R.id.log_header)
        val overlayQuick = activity.findViewById<android.view.View>(R.id.btn_overlay_quick)

        val toggleCard = cardOf(toggle, R.id.logs)
        val countCard = cardOf(count, R.id.logs)
        val headerCard = cardOf(header, R.id.logs)
        assertTrue("展开按钮必须在包含运行日志 logs 的同一张卡片里", toggleCard === cardOf(count, R.id.logs))
        assertTrue("卡片必须同时包含日志控件", containsView(toggleCard, R.id.logs))
        assertFalse("日志展开按钮不能出现在实时状态卡片里", containsView(cardOf(overlayQuick, R.id.link_ip), R.id.btn_log_toggle))
        assertTrue("log_header 必须在运行日志卡", containsView(log_card_verify(toggleCard, headerCard), R.id.log_header))
        assertTrue("实时状态卡不应包含 log_header", !containsView(cardOf(overlayQuick, R.id.link_ip), R.id.log_header))

        // 点悬浮窗按钮不能触发日志展开切换
        val beforeText = toggle.let { (it as TextView).text.toString() }
        overlayQuick.performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals("点悬浮窗按钮不应改变日志展开按钮文案", beforeText, (toggle as TextView).text.toString())
    }

    private fun log_card_verify(a: android.view.View, b: android.view.View): android.view.View =
        if (a === b) a else b
}
