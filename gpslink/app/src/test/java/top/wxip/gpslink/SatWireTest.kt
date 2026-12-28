package top.wxip.gpslink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.SatInfo
import top.wxip.gpslink.core.SatWire

/** 卫星快照传输的编解码与会话一致性的回归测试 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SatWireTest {

    @Test
    fun `编解码保持字段一致且48颗上限优先保留参与解算的卫星`() {
        val list = (0 until 60).map { i ->
            SatInfo(
                svid = i + 1,
                constellation = if (i % 2 == 0) 5 else 1,
                cn0 = 20f + i,
                elevation = 30f + (i % 40),
                azimuth = (i * 6 % 360).toFloat(),
                usedInFix = i >= 56, // 只有最后 4 颗参与解算，若不排序会被 48 颗上限截掉
                freqHz = 1575.42e6f
            )
        }
        val json = SatWire.encode("8888", list)
        val decoded = SatWire.decode(json)
        assertEquals(48, decoded.size)
        // 4 颗 used 星必须全部保留
        assertEquals(4, decoded.count { it.usedInFix })
        val first = decoded.first()
        val expected = list.first { it.svid == first.svid }
        assertEquals(expected.constellation, first.constellation)
        assertEquals(expected.cn0, first.cn0, 0.11f)
        assertEquals(expected.elevation.toInt(), first.elevation.toInt())
        assertEquals(expected.azimuth.toInt(), first.azimuth.toInt())
        assertEquals(expected.usedInFix, first.usedInFix)
        assertEquals(expected.freqHz / 1e6f, first.freqHz / 1e6f, 0.02f)
        assertTrue(json.optInt("vis") == 60)
    }
}
