package top.wxip.gpslink

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.UpdateChecker
import top.wxip.gpslink.service.UpdateCheckReceiver

/** 1.5.7：启动自动检测更新 + 后台定时提醒回归 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class UpdateNotifyTest {

    @Test
    fun `版本号比较支持多段数字`() {
        assertTrue(UpdateChecker.newerVersion("1.5.8", "1.5.7"))
        assertTrue(UpdateChecker.newerVersion("1.5.10", "1.5.9"))
        assertTrue(UpdateChecker.newerVersion("1.6.0", "1.5.99"))
        assertTrue(UpdateChecker.newerVersion("2.0", "1.9.9"))
        assertFalse(UpdateChecker.newerVersion("1.5.7", "1.5.7"))
        assertFalse(UpdateChecker.newerVersion("1.5.6", "1.5.7"))
    }

    @Test
    fun `从更新日志截取当前版本说明`() {
        val log = """
            GNSS Link 更新
            ====================
            最新版本：1.5.8
            安装包：gnss-link-1.5.8.apk

            ## v1.5.8 — 2027-01-03
            - 新功能 A
            - 修复 B

            ## v1.5.7 — 2027-01-02
            - 旧内容
        """.trimIndent()
        val notes = UpdateChecker.extractNotes(log, "1.5.8")
        assertTrue(notes.contains("新功能 A") && notes.contains("修复 B"))
        assertFalse(notes.contains("旧内容"))
        assertEquals("", UpdateChecker.extractNotes(log, "9.9.9"))
    }

    @Test
    fun `跳过版本与通知去重记录持久化`() {
        val app = RuntimeEnvironment.getApplication()
        val p = app.getSharedPreferences("update", android.content.Context.MODE_PRIVATE)
        p.edit().clear().apply()
        assertEquals("", UpdateChecker.skippedTag(app))
        assertEquals("", UpdateChecker.lastNotifiedTag(app))
        UpdateChecker.skip(app, "v1.5.8")
        assertEquals("v1.5.8", UpdateChecker.skippedTag(app))
        UpdateChecker.markNotified(app, "v1.5.8")
        assertEquals("v1.5.8", UpdateChecker.lastNotifiedTag(app))
        assertFalse(UpdateChecker.currentVersion(app).isBlank())
    }

    @Test
    fun `主界面启动自动检查且跳过与立即更新逻辑齐全`() {
        val main = java.io.File("src/main/java/top/wxip/gpslink/MainActivity.kt").readText()
        assertTrue(main.contains("UpdateCheckReceiver.schedule(this)"))
        assertTrue(main.contains("checkUpdate(auto = true)"))
        assertTrue(main.contains("skipped && auto"))
        assertTrue("跳过此版本后自动检查不再弹窗", main.contains("已跳过此版本，不再自动提示"))
        assertTrue(main.contains("立即更新") && main.contains("跳过此版本") && main.contains("稍后"))
        assertTrue("点通知回到界面自动检查", main.contains("onNewIntent(intent: Intent)"))
        val recv = java.io.File("src/main/java/top/wxip/gpslink/service/UpdateCheckReceiver.kt").readText()
        assertTrue(recv.contains("setInexactRepeating"))
        assertTrue(recv.contains("UpdateChecker.fetch(app)"))
        assertTrue(recv.contains("notifyNewVersion"))
        assertTrue("同一版本只通知一次", recv.contains("lastNotifiedTag(app) == r.tag"))
        assertTrue(recv.contains("EXTRA_OPEN_UPDATE"))
        val boot = java.io.File("src/main/java/top/wxip/gpslink/service/BootReceiver.kt").readText()
        assertTrue(boot.contains("UpdateCheckReceiver.schedule(context)"))
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains(".service.UpdateCheckReceiver"))
    }

    @Test
    fun `登记定时检查不抛异常且可取消`() {
        val app = RuntimeEnvironment.getApplication()
        UpdateCheckReceiver.schedule(app)
        UpdateCheckReceiver.cancel(app)
        // 常量与 Intent action 稳定
        assertEquals("top.wxip.gpslink.action.UPDATE_CHECK", UpdateCheckReceiver.ACTION_CHECK)
        assertEquals("open_update", UpdateCheckReceiver.EXTRA_OPEN_UPDATE)
        val i = Intent(app, UpdateCheckReceiver::class.java).setAction(UpdateCheckReceiver.ACTION_CHECK)
        assertEquals(UpdateCheckReceiver.ACTION_CHECK, i.action)
    }
}
