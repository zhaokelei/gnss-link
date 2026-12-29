package top.wxip.gpslink

import androidx.appcompat.app.AlertDialog
import android.view.View
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import top.wxip.gpslink.core.DeepNavTest
import top.wxip.gpslink.core.DeviceModel
import top.wxip.gpslink.core.Prefs
import top.wxip.gpslink.mock.InjectionProfile

/** 1.4.8：深度检测推荐逻辑 / 策略按钮 / 报告滚动 / 启动 10 次赞赏弹窗 回归 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeepNav2Test {

    private fun res(p: InjectionProfile, state: DeepNavTest.StrategyState, follow: Int = 6) =
        DeepNavTest.StrategyResult(p, state, state == DeepNavTest.StrategyState.OK, follow, 6, 0.5, "note")

    private fun profile(hasGps: Boolean): DeviceModel.Profile = DeviceModel.Profile(
        vendorKey = "other", brandLabel = "Test", romName = "ROM", deviceType = "手机",
        hasGpsFeature = hasGps, isTablet = false,
        recommendedProfile = if (hasGps) InjectionProfile.FUSED_PRIORITY else InjectionProfile.NO_GNSS_COMPAT,
        recommendReason = "reason", steps = listOf("a", "b", "c"), shizukuHint = "hint"
    )

    @Test
    fun `推荐逻辑_自带GPS且要用发送端数据时优先融合直通优先`() {
        val strategies = listOf(
            res(InjectionProfile.GPS_ONLY, DeepNavTest.StrategyState.FAIL, 0),
            res(InjectionProfile.FUSED_PRIORITY, DeepNavTest.StrategyState.OK),
            res(InjectionProfile.NO_GNSS_COMPAT, DeepNavTest.StrategyState.OK),
            res(InjectionProfile.STANDARD_GNSS, DeepNavTest.StrategyState.OK)
        )
        assertEquals(InjectionProfile.FUSED_PRIORITY, DeepNavTest.pickRecommended(profile(true), strategies))
    }

    @Test
    fun `推荐逻辑_无GPS模块只有网络定位时优先无GPS平板兼容`() {
        val strategies = listOf(
            res(InjectionProfile.GPS_ONLY, DeepNavTest.StrategyState.FAIL, 0),
            res(InjectionProfile.FUSED_PRIORITY, DeepNavTest.StrategyState.OK),
            res(InjectionProfile.NO_GNSS_COMPAT, DeepNavTest.StrategyState.OK),
            res(InjectionProfile.STANDARD_GNSS, DeepNavTest.StrategyState.OK)
        )
        assertEquals(InjectionProfile.NO_GNSS_COMPAT, DeepNavTest.pickRecommended(profile(false), strategies))
    }

    @Test
    fun `推荐逻辑_实测只有无GPS兼容通过时以实测为准`() {
        val strategies = listOf(
            res(InjectionProfile.GPS_ONLY, DeepNavTest.StrategyState.FAIL, 0),
            res(InjectionProfile.FUSED_PRIORITY, DeepNavTest.StrategyState.FAIL, 0),
            res(InjectionProfile.NO_GNSS_COMPAT, DeepNavTest.StrategyState.OK),
            res(InjectionProfile.STANDARD_GNSS, DeepNavTest.StrategyState.FAIL, 0)
        )
        assertEquals(InjectionProfile.NO_GNSS_COMPAT, DeepNavTest.pickRecommended(profile(true), strategies))
    }

    @Test
    fun `推荐逻辑_未实测时退回机型能力推荐_部分通过取跟随步数最多`() {
        val skipped = InjectionProfile.values().filter { it != InjectionProfile.AUTO }.map {
            res(it, DeepNavTest.StrategyState.SKIPPED, 0)
        }
        val m = profile(true)
        assertEquals(m.recommendedProfile, DeepNavTest.pickRecommended(m, skipped))

        val partial = listOf(
            res(InjectionProfile.GPS_ONLY, DeepNavTest.StrategyState.FAIL, 0),
            res(InjectionProfile.FUSED_PRIORITY, DeepNavTest.StrategyState.PARTIAL, 2),
            res(InjectionProfile.NO_GNSS_COMPAT, DeepNavTest.StrategyState.PARTIAL, 3),
            res(InjectionProfile.STANDARD_GNSS, DeepNavTest.StrategyState.PARTIAL, 5)
        )
        assertEquals(InjectionProfile.STANDARD_GNSS, DeepNavTest.pickRecommended(profile(true), partial))
    }

    @Test
    fun `深度检测页报告文本可整页滚动且策略行带应用按钮与折叠`() {
        val activity = Robolectric.buildActivity(DeepTestActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idle()
        val report = activity.findViewById<TextView>(R.id.deep_report_text)
        // 不再限制 maxHeight，也不再挂 ScrollingMovementMethod（改由外层 ScrollView 统一滚动）
        assertEquals(-1, report.maxHeight)
        assertFalse(report.movementMethod is android.text.method.ScrollingMovementMethod)
        // 折叠：默认展开，点标题收起
        val advice = activity.findViewById<View>(R.id.deep_advice)
        assertEquals(View.VISIBLE, advice.visibility)
        val hdr = activity.findViewById<View>(R.id.deep_advice_arrow).parent as View
        hdr.performClick()
        assertEquals(View.GONE, advice.visibility)
        assertEquals("▸", activity.findViewById<TextView>(R.id.deep_advice_arrow).text.toString())
        hdr.performClick()
        assertEquals(View.VISIBLE, advice.visibility)
        activity.finish()
    }

    @Test
    fun `启动计数每10次触发赞赏弹窗且可跳过`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        Prefs.bumpLaunchCount(app)
        assertEquals(1, Prefs.loadLaunchCount(app))
        // 调到 9 后启动 MainActivity：onCreate 计数到 10，延迟后弹赞赏码
        repeat(8) { Prefs.bumpLaunchCount(app) }
        assertEquals(9, Prefs.loadLaunchCount(app))
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(activity.mainLooper).idleFor(java.time.Duration.ofMillis(900))
        val dlg = ShadowDialog.getLatestDialog()
        assertNotNull("第 10 次启动应弹出赞赏码对话框", dlg)
        assertTrue(dlg is AlertDialog)
        dlg as AlertDialog
        val skip = dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        assertEquals("跳过", skip.text.toString())
        skip.performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(dlg.isShowing)
        activity.finish()
    }
}
