package top.wxip.gpslink

import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.Prefs
import top.wxip.gpslink.mock.RootHelper
import top.wxip.gpslink.mock.RootOps

/** 1.5.0：Root 注入（授权 / 自动授权模拟位置 / 关闭融合 / 状态渲染）回归 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RootModeTest {

    @Test
    fun `root 身份解析_识别 uid=0 并拒绝普通用户`() {
        assertTrue(RootHelper.isRootIdentity("uid=0(root) gid=0(root) groups=0(root) context=u:r:magisk:s0"))
        assertTrue(RootHelper.isRootIdentity("uid=0(root) gid=0(root)"))
        assertFalse(RootHelper.isRootIdentity("uid=10234(u0_a234) gid=10234(u0_a234)"))
        assertFalse(RootHelper.isRootIdentity("uid=1000(system) gid=1000(system)"))
        assertFalse(RootHelper.isRootIdentity(""))
    }

    @Test
    fun `root 授权模拟位置命令按系统版本区分`() {
        assertEquals(
            "appops set top.wxip.gpslink android:mock_location allow",
            RootOps.mockGrantCommand("top.wxip.gpslink", 33)
        )
        assertEquals(
            "settings put secure mock_location 1",
            RootOps.mockGrantCommand("top.wxip.gpslink", 19)
        )
    }

    @Test
    fun `未 root 环境下 request 失败且不抛异常`() {
        assumeFalse("主机环境意外存在 su，跳过", RootHelper.isRooted())
        assertFalse(RootHelper.request())
        assertFalse(RootHelper.isGranted())
        assertNotNull(RootHelper.lastError)
        assertTrue("未授权时不再执行 root 命令", RootOps.grantMockLocation("top.wxip.gpslink") == null)
        assertNull(RootOps.setLocationMode(1))
    }

    @Test
    fun `设置页持久化 Root 开关`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        assertFalse(Prefs.loadRootEnabled(ctx))
        Prefs.saveRootEnabled(ctx, true)
        assertTrue(Prefs.loadRootEnabled(ctx))
        Prefs.saveRootEnabled(ctx, false)
        assertFalse(Prefs.loadRootEnabled(ctx))
        assertTrue("Root 模式默认开启关闭系统融合定位（屏蔽自带 GPS）", Prefs.loadRootFusedOff(ctx))
        Prefs.saveRootFusedOff(ctx, false)
        assertFalse(Prefs.loadRootFusedOff(ctx))
        Prefs.saveRootFusedOff(ctx, true)
        assertTrue(Prefs.loadRootFusedOff(ctx))
    }

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `竖屏授权页 Root 注入卡片与未 root 状态`() {
        assertRootCard()
    }

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun `横屏授权页 Root 注入卡片与未 root 状态`() {
        assertRootCard()
    }

    private fun assertRootCard() {
        assumeFalse("主机环境意外存在 su，跳过 UI 状态断言", RootHelper.isRooted())
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        val state = activity.findViewById<TextView>(R.id.root_state)
        val btn = activity.findViewById<Button>(R.id.btn_root)
        val tag = activity.findViewById<TextView>(R.id.root_tag)
        val sw = activity.findViewById<SwitchCompat>(R.id.root_enabled)
        val swFused = activity.findViewById<SwitchCompat>(R.id.root_fused_off)
        val boundary = activity.findViewById<TextView>(R.id.root_boundary)
        val lspHint = activity.findViewById<TextView>(R.id.root_lsposed_hint)
        assertNotNull("root_lsposed_hint 应存在", lspHint)
        assertTrue("LSPosed 提示应说明内置模块用法", lspHint.text.toString().contains("LSPosed"))
        assertNotNull("root_state 应存在", state)
        assertNotNull("btn_root 应存在", btn)
        assertNotNull("root_tag 应存在", tag)
        assertNotNull("root_enabled 应存在", sw)
        assertNotNull("root_fused_off 应存在", swFused)
        assertNotNull("root_boundary 应存在", boundary)
        assertEquals("未 Root", tag.text.toString())
        assertEquals(View.VISIBLE, btn.visibility)
        assertEquals("重新检测 Root", btn.text.toString())
        assertTrue("未 root 时提示应说明不是 root 设备", state.text.toString().contains("未检测到 root"))
        assertTrue("边界说明应写明 isMock 标记无法靠 root 抹除", boundary.text.toString().contains("isMock"))
        assertFalse("融合定位开关未授权时不可用", swFused.isEnabled)
        assertFalse("默认不开启 Root 注入", sw.isChecked)
        activity.finish()
    }

    @Test
    fun `内置 LSPosed 模块声明与入口就绪`() {
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:name=\"xposedmodule\""))
        assertTrue(manifest.contains("android:name=\"xposeddescription\""))
        assertTrue(manifest.contains("android:name=\"xposedminversion\""))
        assertTrue(manifest.contains("android:name=\"xposedscope\""))
        val init = java.io.File("src/main/assets/xposed_init").readText().trim()
        assertEquals("top.wxip.gpslink.xposed.MockHideHook", init)
        val hook = java.io.File("src/main/java/top/wxip/gpslink/xposed/MockHideHook.kt").readText()
        assertTrue(hook.contains("IXposedHookLoadPackage"))
        assertTrue(hook.contains("\"isMock\""))
        assertTrue(hook.contains("\"isFromMockProvider\""))
        assertTrue(hook.contains("\"getExtras\""))
        assertTrue(hook.contains("mockLocation"))
        assertTrue("模块应对 GNSS Link 自身跳过，保留 isMock 校验", hook.contains("top.wxip.gpslink") && hook.contains("return"))
        val gradle = java.io.File("build.gradle.kts").readText()
        assertTrue("Xposed API 必须只 compileOnly，不打包进 APK", gradle.contains("compileOnly(files(\"libs/api-82.jar\"))"))
    }

    @Test
    @Config(sdk = [33], qualifiers = "w411dp-h891dp-port")
    fun `未 root 时打开 Root 注入开关会被拒绝并回弹`() {
        assumeFalse("主机环境意外存在 su，跳过", RootHelper.isRooted())
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        val sw = activity.findViewById<SwitchCompat>(R.id.root_enabled)
        sw.performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse("未 root 时开关应回弹为关闭", sw.isChecked)
        assertFalse(Prefs.loadRootEnabled(activity))
        activity.finish()
    }
}
