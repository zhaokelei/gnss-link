package top.wxip.gpslink

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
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
import top.wxip.gpslink.core.ReportExport
import top.wxip.gpslink.core.slotWriteFailureReason

/**
 * 1.4.8 收尾修复回归：
 *  - 完整报告导出（纯文本分享不截断、不带附件流；保存走系统创建文档）；
 *  - 槽位写入异常翻译成中文提示，不再透出「Failed to decode …」；
 *  - 深度检测入口归入注入档案卡片（横竖屏一致）；
 *  - 赞赏弹窗每 5 次启动弹出一次，横屏图片按屏高缩放不超出屏幕。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V148Fix2Test {

    @Test
    fun `完整报告分享为纯文本且不截断不带附件流`() {
        val big = (1..2000).joinToString("\n") { "第 $it 行 检测数据 0123456789" }
        assertTrue("测试文本需超过旧的 3000 字截断阈值", big.length > 3000)
        val i = ReportExport.shareTextIntent("GNSS Link 本机导航能力检测报告", big)
        assertEquals(Intent.ACTION_SEND, i.action)
        assertEquals("text/plain", i.type)
        assertEquals("EXTRA_TEXT 必须是完整报告，不得截断", big, i.getStringExtra(Intent.EXTRA_TEXT))
        assertFalse("不应再附带 EXTRA_STREAM，避免接收方把它当附件处理而失败", i.hasExtra(Intent.EXTRA_STREAM))
    }

    @Test
    fun `导出文件走系统创建文档并生成规范文件名`() {
        val name = ReportExport.fileName("gnsslink-deep-report", 1_700_000_000_000L)
        assertTrue("文件名格式应带时间戳: $name", Regex("gnsslink-deep-report-\\d{8}-\\d{6}\\.txt").matches(name))
        val i = ReportExport.createDocumentIntent(name)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, i.action)
        assertEquals("text/plain", i.type)
        assertTrue(i.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals(name, i.getStringExtra(Intent.EXTRA_TITLE))
    }

    @Test
    fun `槽位写入异常翻译成中文提示且不出现英文失败串`() {
        val decode = RuntimeException("Failed to decode: android.location.Location")
        val r1 = slotWriteFailureReason(decode)
        assertFalse("不应透出英文 Failed to decode", r1.contains("Failed"))
        assertTrue("应说明是回读反序列化受限: $r1", r1.contains("反序列化"))

        val r2 = slotWriteFailureReason(SecurityException("Permission denial: addTestProvider"))
        assertTrue("权限拒绝应翻译成中文原因: $r2", r2.contains("拒绝") || r2.contains("权限"))

        val r3 = slotWriteFailureReason(IllegalArgumentException("Provider unknown"))
        assertTrue("非法参数应给出中文说明: $r3", r3.contains("不接受"))

        val r4 = slotWriteFailureReason(IllegalStateException("oops"))
        assertFalse("英文系统异常信息不应原样透出", r4.contains("oops"))
        assertTrue(r4.isNotBlank())
    }

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `竖屏深度检测入口位于注入档案卡片内`() {
        assertDeepInProfileCard()
    }

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun `横屏深度检测入口位于注入档案卡片内`() {
        assertDeepInProfileCard()
    }

    @Test
    fun `悬浮窗在应用前台任意页面也显示不再受前台状态限制`() {
        val src = java.io.File("src/main/java/top/wxip/gpslink/MainActivity.kt").readText()
        assertTrue(
            "悬浮窗显示条件应为「保活开关 + 服务运行中」",
            src.contains("val want = keepAlive && LinkBus.status.running")
        )
        assertTrue(
            "显示条件应只含 保活 + 运行中 + 有权限",
            src.contains("val shouldShow = keepAlive && LinkBus.status.running && OverlayHud.canDraw(this)")
        )
        assertFalse(
            "悬浮窗显示不应再受 !resumed 限制（App 在前台也必须显示）",
            src.contains("keepAlive && !resumed")
        )
    }

    private fun assertDeepInProfileCard() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val btn = activity.findViewById<View>(R.id.btn_deep_test)
        val list = activity.findViewById<View>(R.id.profile_list)
        val diagRun = activity.findViewById<View>(R.id.btn_diag_run)
        assertNotNull("btn_deep_test 应存在", btn)
        assertNotNull("profile_list 应存在", list)
        assertNotNull("btn_diag_run 应存在", diagRun)
        val card = btn.parent as ViewGroup
        assertTrue("深度检测按钮应与注入档案列表在同一张卡片内", hasDirectChild(card, list))
        assertFalse("深度检测按钮不应再位于诊断卡内", hasDirectChild(card, diagRun))
    }

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun `横屏赞赏弹窗图片按屏高缩放不超出屏幕`() {
        val app = RuntimeEnvironment.getApplication()
        // 计数调到 4，启动后到 5，满足每 5 次弹一次
        repeat(4) { Prefs.bumpLaunchCount(app) }
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idleFor(java.time.Duration.ofMillis(900))
        val dlg = ShadowDialog.getLatestDialog() as? AlertDialog
        assertNotNull("第 5 次启动应在横屏弹出赞赏码对话框", dlg)
        val img = findTaggedImageView(dlg!!.window!!.decorView as ViewGroup, "sponsor_qr")
        assertNotNull("赞赏弹窗应包含赞赏码图片", img)
        val h = img!!.layoutParams.height
        val dm = activity.resources.displayMetrics
        assertTrue("横屏图片高度应随屏高等比缩小，避免被裁切（图高=$h, 屏高=${dm.heightPixels}）", h > 0 && h <= (dm.heightPixels * 0.4f).toInt())
        assertTrue("横屏图片不应缩到看不清（图高=$h, 密度=${dm.density}）", h >= (100 * dm.density).toInt())
        dlg.dismiss()
        activity.finish()
    }

    private fun hasDirectChild(parent: ViewGroup, child: View): Boolean {
        for (i in 0 until parent.childCount) {
            if (parent.getChildAt(i) === child) return true
        }
        return false
    }

    private fun findTaggedImageView(v: ViewGroup, tag: String): ImageView? {
        for (i in 0 until v.childCount) {
            val c = v.getChildAt(i)
            if (c is ImageView && c.tag == tag) return c
            if (c is ViewGroup) {
                val r = findTaggedImageView(c, tag)
                if (r != null) return r
            }
        }
        return null
    }
}
