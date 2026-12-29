package top.wxip.gpslink.core

import java.util.Locale

/** 星座 / 频段 的展示规则，仿 GPS Test 的分类方式 */
object Gnss {

    /**
     * 星座常量。
     *
     * 直接写数值而不是引用 GnssStatus.CONSTELLATION_*，有两个原因：
     * 1. CONSTELLATION_NAVIC 是 API 31 才加的，低版本类加载期引用会崩；
     * 2. 这些常量本身就是公开稳定的协议值（与 NMEA / RINEX 一致）。
     *
     * 取值来源：android.location.GnssStatus 的常量定义。
     */
    private const val C_UNKNOWN = 0
    private const val C_GPS = 1
    private const val C_SBAS = 2
    private const val C_GLONASS = 3
    private const val C_QZSS = 4
    private const val C_BEIDOU = 5
    private const val C_GALILEO = 6
    private const val C_IRNSS = 7
    /** API 31 起 IRNSS 的新名字，数值与 IRNSS 相同，保留以便未来区分 */
    private const val C_NAVIC = 8

    /** 列表里的短标签，控制宽度（超过 3 字符会挤掉信号条） */
    fun short(c: Int): String = when (c) {
        C_GPS -> "GPS"
        C_BEIDOU -> "北斗"
        C_GLONASS -> "GLO"
        C_GALILEO -> "GAL"
        C_QZSS -> "QZS"
        C_SBAS -> "SBS"
        C_IRNSS -> "IRN"
        C_NAVIC -> "NAV"
        // 老接口（API 19~23）拿不到星座类型，统一按未知处理；
        // 显示「卫星」而不是「???」，避免用户以为出了故障
        else -> "卫星"
    }

    fun full(c: Int): String = when (c) {
        C_GPS -> "GPS"
        C_BEIDOU -> "北斗"
        C_GLONASS -> "GLONASS"
        C_GALILEO -> "Galileo"
        C_QZSS -> "QZSS"
        C_SBAS -> "SBAS"
        C_IRNSS -> "NavIC (IRNSS)"
        C_NAVIC -> "NavIC"
        else -> "未知星座"
    }

    /** 卫星编号前缀，G01 / C19 / R07 这样；未知星座不给前缀，直接显示编号 */
    fun prefix(c: Int): String = when (c) {
        C_GPS -> "G"
        C_BEIDOU -> "C"
        C_GLONASS -> "R"
        C_GALILEO -> "E"
        C_QZSS -> "J"
        C_SBAS -> "S"
        C_IRNSS -> "I"
        C_NAVIC -> "I"
        else -> ""
    }

    fun color(c: Int): Int = when (c) {
        C_GPS -> 0xFF2F6FED.toInt()
        C_BEIDOU -> 0xFFE24B4A.toInt()
        C_GLONASS -> 0xFF639922.toInt()
        C_GALILEO -> 0xFF7F77DD.toInt()
        C_QZSS -> 0xFF1D9E75.toInt()
        C_SBAS -> 0xFF888780.toInt()
        C_IRNSS -> 0xFFBA7517.toInt()
        C_NAVIC -> 0xFFBA7517.toInt()
        else -> 0xFF5B6472.toInt()
    }

    /**
     * 按「星座 + 载波频率」给出频段名。
     *
     * 同一个频率在不同星座里叫法不同：1575.42MHz 对 GPS 是 L1、对北斗是 B1C、
     * 对 Galileo 是 E1、对 QZSS 是 L1；1176.45MHz 对 GPS 是 L5、对北斗是 B2a、
     * 对 Galileo 是 E5a。之前只按频率映射成 L1/L5，会把北斗/伽利略的频段都叫错。
     *
     * 频率对照（MHz，参考北斗官网与 NovAtel GNSS 频点表）：
     *  GPS      L1 1575.42 / L2 1227.60 / L5 1176.45
     *  北斗     B1I 1561.098 / B1C 1575.42 / B2a 1176.45 / B2b(B2I) 1207.14 / B3I 1268.52
     *  Galileo  E1 1575.42 / E5a 1176.45 / E5b 1207.14 / E5 1191.795 / E6 1278.75
     *  GLONASS  G1 1598~1609 / G2 1242~1252 / G3 1202.025
     *  QZSS     L1 1575.42 / L2 1227.60 / L5 1176.45 / L6 1278.75
     *  NavIC    L5 1176.45 / S 2492.028；SBAS L1 1575.42 / L5 1176.45
     */
    fun bandLabel(constellation: Int, freqHz: Float): String {
        if (freqHz <= 0f) return "—"
        val mhz: Double = freqHz.toDouble() / 1e6
        fun near(target: Double, tol: Double = 4.0) = Math.abs(mhz - target) < tol
        return when (constellation) {
            C_GPS -> when {
                near(1575.42) -> "L1"
                near(1227.60) -> "L2"
                near(1176.45) -> "L5"
                else -> rawName(mhz)
            }
            C_BEIDOU -> when {
                near(1561.098) -> "B1I"
                near(1575.42) -> "B1C"
                near(1176.45) -> "B2a"
                near(1207.14) -> "B2b"
                near(1268.52) -> "B3I"
                else -> rawName(mhz)
            }
            C_GALILEO -> when {
                near(1575.42) -> "E1"
                near(1176.45) -> "E5a"
                near(1207.14) -> "E5b"
                near(1191.795) -> "E5"
                near(1278.75) -> "E6"
                else -> rawName(mhz)
            }
            C_GLONASS -> when {
                mhz in 1597.0..1608.0 -> "G1"
                mhz in 1242.0..1253.0 -> "G2"
                mhz in 1199.0..1205.0 -> "G3"
                else -> rawName(mhz)
            }
            C_QZSS -> when {
                near(1575.42) -> "L1"
                near(1227.60) -> "L2"
                near(1176.45) -> "L5"
                near(1278.75) -> "L6"
                else -> rawName(mhz)
            }
            C_SBAS -> when {
                near(1575.42) -> "L1"
                near(1176.45) -> "L5"
                else -> rawName(mhz)
            }
            C_IRNSS, C_NAVIC -> when {
                near(1176.45) -> "L5"
                near(2492.028) -> "S"
                else -> rawName(mhz)
            }
            else -> when {
                near(1575.42) -> "L1"
                near(1176.45) -> "L5"
                near(1227.60) -> "L2"
                near(1561.098) -> "B1I"
                near(1207.14) -> "B2b"
                near(1268.52) -> "B3I"
                near(1278.75) -> "L6"
                else -> rawName(mhz)
            }
        }
    }

    /** 旧接口：不知道星座时按通用频率命名，保留给外部兼容调用 */
    fun band(freqHz: Float): String = bandLabel(C_UNKNOWN, freqHz)

    private fun rawName(mhz: Double): String = String.format(Locale.US, "%.0fM", mhz)

    /** 把当前实际收到的频点去重（按 0.1 MHz 粒度），仅供兼容/排障使用 */
    fun distinctFreqs(list: List<SatInfo>): List<Float> =
        list.filter { it.freqHz > 0f }
            .map { (Math.round(it.freqHz / 1e5) * 1e5).toFloat() }
            .distinct()
            .sorted()

    /** 频段数量描述：单频 / 双频 / 三频 / 四频 */
    fun bandClass(n: Int): String = when (n) {
        0 -> "频段未知"
        1 -> "单频"
        2 -> "双频"
        3 -> "三频"
        4 -> "四频"
        else -> "${n}频"
    }

    /** 兼容旧调用：全局去重频点数 */
    fun bandCountLabel(n: Int): String = bandClass(n)

    fun observedBandCount(list: List<SatInfo>): Int = distinctFreqs(list).size

    fun observedBands(list: List<SatInfo>): List<String> = distinctFreqs(list).map { band(it) }

    /**
     * 按星座分别统计频段。
     *
     * 返回顺序固定：北斗 → GPS → Galileo → GLONASS → QZSS → SBAS → NavIC → 未知；
     * 每个星座内的频段按频率从高到低排列且去重。
     * 例：北斗三频(B1I/B1C/B2a/B3I) + GPS 双频(L1/L5) + Galileo 双频(E1/E5a)。
     */
    fun bandsByConstellation(list: List<SatInfo>): List<Pair<String, List<String>>> {
        val order = listOf(C_BEIDOU, C_GPS, C_GALILEO, C_GLONASS, C_QZSS, C_SBAS, C_IRNSS, C_NAVIC, C_UNKNOWN)
        val out = ArrayList<Pair<String, List<String>>>()
        for (c in order) {
            val bands = list.filter { it.constellation == c && it.freqHz > 0f }
                .sortedByDescending { it.freqHz }
                .map { bandLabel(it.constellation, it.freqHz) }
                .filter { it != "—" }
                .distinct()
            if (bands.isEmpty()) continue
            out.add(full(c) to bands)
        }
        return out
    }

    /** 概览文案：如「北斗 三频 · GPS 双频 · Galileo 双频」 */
    fun bandSummaryShort(list: List<SatInfo>): String =
        bandsByConstellation(list).joinToString(" · ") { (name, bands) -> "$name ${bandClass(bands.size)}" }

    /** 明细文案：如「北斗 B1I+B1C+B2a · GPS L1+L5 · Galileo E1+E5a」 */
    fun bandSummaryDetail(list: List<SatInfo>): String =
        bandsByConstellation(list).joinToString(" · ") { (name, bands) -> "$name ${bands.joinToString("+")}" }
    // ---------------------------------------------------------------- 卫星信号强度分级

    /** 卫星信号强度等级：强 / 中 / 弱（没有任何可用信号时为 NONE，界面显示「—」） */
    enum class SignalGrade(val label: String) {
        NONE("—"),
        WEAK("弱"),
        MEDIUM("中"),
        STRONG("强")
    }

    /**
     * 卫星信号强度统计结果。
     *
     * @param grade   强 / 中 / 弱 / 无信号
     * @param avgCn0  参与定位（或可用）卫星的平均载噪比 C/N0，单位 dB-Hz；无数据为 0
     * @param used    参与定位（usedInFix）的卫星数
     * @param total   可见卫星总数
     */
    data class SignalStats(
        val grade: SignalGrade,
        val avgCn0: Double,
        val used: Int,
        val total: Int
    )

    /**
     * 卫星信号强度判断（强 / 中 / 弱）。
     *
     * 口径：
     *  - 平均载噪比 [SignalStats.avgCn0]：只统计「参与定位（usedInFix）且 cn0 > 0」的卫星；
     *    没有参与定位星时退回全部 cn0 > 0 的可见星；不把 cn0 = 0 的刚捕获/未跟踪星算进平均，
     *    避免可见星列表很长（如 48 颗）时把平均值拉成假象。
     *  - 分级阈值（行业常用经验值：开阔地强星 30~45 dB-Hz，参与定位一般要求 ≥ 20~25）：
     *      强：参与定位 ≥ 6 颗 且 平均 C/N0 ≥ 31 dB-Hz（开阔地典型）
     *      中：平均 C/N0 ≥ 22 dB-Hz（城市/窗边常见，可正常定位）
     *      弱：其余有信号情况；或参与定位不足 4 颗、没有任何参与定位星
     *      无信号：没有任何 cn0 > 0 的卫星
     * 该分级用于界面快速判读，不替代系统给出的 accuracy 精度值。
     */
    fun signalStats(list: List<SatInfo>): SignalStats {
        val used = list.count { it.usedInFix }
        val total = list.size
        val usedWithCn0 = list.filter { it.usedInFix && it.cn0 > 0f }
        val base = usedWithCn0.ifEmpty { list.filter { it.cn0 > 0f } }
        val avg = if (base.isEmpty()) 0.0 else base.sumOf { it.cn0.toDouble() } / base.size
        val grade = when {
            base.isEmpty() -> SignalGrade.NONE
            used == 0 || used < 4 -> SignalGrade.WEAK
            avg >= 31.0 && used >= 6 -> SignalGrade.STRONG
            avg >= 22.0 -> SignalGrade.MEDIUM
            else -> SignalGrade.WEAK
        }
        return SignalStats(grade, avg, used, total)
    }
}
