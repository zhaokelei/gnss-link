package top.wxip.gpslink

import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import top.wxip.gpslink.ui.UiFx

/** UiFx 动效参数与 Android 4.4 兼容（MOTION 插值器回退不崩）回归 */
@RunWith(RobolectricTestRunner::class)
class UiFxCompatTest {

    @Test
    @Config(sdk = [19])
    fun `安卓4_4加载UiFx并使用回退插值器不崩溃`() {
        assertNotNull(UiFx.MOTION)
        val v = View(RuntimeEnvironment.getApplication())
        assertTrue(UiFx.duration(v, 100L) >= 0L)
        UiFx.flashBadge(v)
        UiFx.animatePageIn(v)
        UiFx.cancelAll(v)
    }

    @Test
    @Config(sdk = [33])
    fun `动效参数表与原型一致`() {
        assertEquals(460L, UiFx.UiFxSpec.PAGE_CARD)
        assertEquals(52L, UiFx.UiFxSpec.PAGE_STAGGER)
        assertEquals(340L, UiFx.UiFxSpec.FLASH)
        assertEquals(0.95f, UiFx.UiFxSpec.SCALE_PRESSED)
        assertNotNull(UiFx.MOTION)
    }
}
