package top.wxip.gpslink.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 频段命名与按星座统计的回归测试。
 * 依据：北斗官网/NovAtel 公开频点表；同一频率在不同星座里叫法不同。
 */
class GnssBandTest {

    private val gps = 1
    private val bds = 5
    private val glo = 3
    private val gal = 6
    private val qzss = 4
    private val navic = 8

    private fun sat(c: Int, svid: Int, freqMhz: Double, used: Boolean = false) = SatInfo(
        svid = svid, constellation = c, cn0 = 40f, elevation = 45f, azimuth = 90f,
        usedInFix = used, freqHz = (freqMhz * 1e6).toFloat()
    )

    @Test
    fun `同一频率在不同星座命名不同`() {
        val f = 1575.42e6.toFloat()
        assertEquals("L1", Gnss.bandLabel(gps, f))
        assertEquals("B1C", Gnss.bandLabel(bds, f))
        assertEquals("E1", Gnss.bandLabel(gal, f))
        assertEquals("L1", Gnss.bandLabel(qzss, f))
        val f2 = 1176.45e6.toFloat()
        assertEquals("L5", Gnss.bandLabel(gps, f2))
        assertEquals("B2a", Gnss.bandLabel(bds, f2))
        assertEquals("E5a", Gnss.bandLabel(gal, f2))
    }

    @Test
    fun `各星座频段映射完整`() {
        assertEquals("L2", Gnss.bandLabel(gps, 1227.60e6.toFloat()))
        assertEquals("B1I", Gnss.bandLabel(bds, 1561.098e6.toFloat()))
        assertEquals("B2b", Gnss.bandLabel(bds, 1207.14e6.toFloat()))
        assertEquals("B3I", Gnss.bandLabel(bds, 1268.52e6.toFloat()))
        assertEquals("E5b", Gnss.bandLabel(gal, 1207.14e6.toFloat()))
        assertEquals("E6", Gnss.bandLabel(gal, 1278.75e6.toFloat()))
        assertEquals("G1", Gnss.bandLabel(glo, 1602.0e6.toFloat()))
        assertEquals("G2", Gnss.bandLabel(glo, 1246.5e6.toFloat()))
        assertEquals("G3", Gnss.bandLabel(glo, 1202.025e6.toFloat()))
        assertEquals("L6", Gnss.bandLabel(qzss, 1278.75e6.toFloat()))
        assertEquals("S", Gnss.bandLabel(navic, 2492.028e6.toFloat()))
        assertEquals("—", Gnss.bandLabel(gps, 0f))
    }

    @Test
    fun `按星座分别统计频段而不是累加成十频`() {
        val list = listOf(
            // 北斗三频：B1I + B1C + B2a
            sat(bds, 20, 1561.098), sat(bds, 21, 1561.098), sat(bds, 22, 1575.42), sat(bds, 23, 1176.45),
            // GPS 双频：L1 + L5
            sat(gps, 3, 1575.42), sat(gps, 8, 1176.45),
            // Galileo 双频：E1 + E5a
            sat(gal, 11, 1575.42), sat(gal, 30, 1176.45)
        )
        val groups = Gnss.bandsByConstellation(list)
        assertEquals(listOf("北斗", "GPS", "Galileo"), groups.map { it.first })
        assertEquals(listOf("B1C", "B1I", "B2a"), groups[0].second)
        assertEquals(listOf("L1", "L5"), groups[1].second)
        assertEquals("北斗 三频 · GPS 双频 · Galileo 双频", Gnss.bandSummaryShort(list))
        val detail = Gnss.bandSummaryDetail(list)
        assertTrue(detail.contains("北斗 B1C+B1I+B2a"))
        assertTrue(detail.contains("GPS L1+L5"))
        assertTrue("不应出现累加的 10 频", !detail.contains("10"))
    }

    @Test
    fun `无载波频率时返回空统计`() {
        val list = listOf(sat(gps, 1, 0.0), sat(bds, 2, 0.0))
        assertTrue(Gnss.bandsByConstellation(list).isEmpty())
        assertEquals("", Gnss.bandSummaryShort(list))
        assertEquals("—", Gnss.bandLabel(bds, 0f))
    }
}
