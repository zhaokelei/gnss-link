package top.wxip.gpslink.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 卫星信号强度（强 / 中 / 弱）分级口径的纯 JVM 单测。
 *
 * 口径：只统计参与定位（usedInFix）且 cn0 > 0 的卫星平均载噪比；
 * 强 = 参与定位 ≥ 6 且均 ≥ 31 dB-Hz；中 = 均 ≥ 22 dB-Hz；弱 = 其余或参与定位不足 4 颗。
 */
class SignalStatsTest {

    private fun s(cn0: Float, used: Boolean = true, id: Int = 1) = SatInfo(
        svid = id,
        constellation = 1,
        cn0 = cn0,
        elevation = 45f,
        azimuth = 90f,
        usedInFix = used,
        freqHz = 0f
    )

    @Test
    fun `参与定位星多且平均载噪比高判为强`() {
        val st = Gnss.signalStats((1..8).map { s(36f, true, it) })
        assertEquals(Gnss.SignalGrade.STRONG, st.grade)
        assertEquals("强", st.grade.label)
        assertEquals(36.0, st.avgCn0, 0.01)
        assertEquals(8, st.used)
        assertEquals(8, st.total)
    }

    @Test
    fun `平均载噪比中等判为中`() {
        val st = Gnss.signalStats((1..8).map { s(25f, true, it) })
        assertEquals(Gnss.SignalGrade.MEDIUM, st.grade)
        assertEquals("中", st.grade.label)
        assertEquals(25.0, st.avgCn0, 0.01)
    }

    @Test
    fun `载噪比偏低判为弱`() {
        val st = Gnss.signalStats((1..6).map { s(15f, true, it) })
        assertEquals(Gnss.SignalGrade.WEAK, st.grade)
        assertEquals("弱", st.grade.label)
    }

    @Test
    fun `参与定位不足4颗即使单星很强也判为弱`() {
        val list = (1..3).map { s(42f, true, it) } + (4..8).map { s(0f, false, it) }
        val st = Gnss.signalStats(list)
        assertEquals(Gnss.SignalGrade.WEAK, st.grade)
        assertEquals(3, st.used)
        assertEquals(8, st.total)
    }

    @Test
    fun `零载噪比的可见星不拉低平均`() {
        val used = (1..6).map { s(32f, true, it) }
        val idle = (7..40).map { s(0f, false, it) }
        val st = Gnss.signalStats(used + idle)
        assertEquals(Gnss.SignalGrade.STRONG, st.grade)
        assertEquals(32.0, st.avgCn0, 0.01)
        assertEquals(6, st.used)
        assertEquals(40, st.total)
    }

    @Test
    fun `没有任何可用载噪比判为无信号`() {
        assertEquals(Gnss.SignalGrade.NONE, Gnss.signalStats(emptyList()).grade)
        assertEquals(Gnss.SignalGrade.NONE, Gnss.signalStats((1..5).map { s(0f, false, it) }).grade)
        assertEquals(0.0, Gnss.signalStats(emptyList()).avgCn0, 0.0)
    }

    @Test
    fun `没有参与定位星但有可见信号时判为弱`() {
        val st = Gnss.signalStats((1..5).map { s(35f, false, it) })
        assertEquals(Gnss.SignalGrade.WEAK, st.grade)
        assertEquals(35.0, st.avgCn0, 0.01)
        assertEquals(0, st.used)
    }
}
