package top.wxip.gpslink.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Root 注入自检用的「多频多星座」模拟卫星数据（对标真我 GT5 的定位频段能力）。
 *
 * 真我 GT5 支持的定位频段：
 *  - GPS：L1 + L2 + L5
 *  - 北斗：B1I + B1C + B2a + B2b（四频）
 *  - GLONASS：G1
 *  - Galileo：E1 + E5a + E5b
 *  - QZSS：L1 + L2 + L5
 *  - NavIC：L5 + S
 * 与真实多频设备一致：同一颗卫星的每个频点各占一条 GnssStatus 记录（同 SVID、不同载波频率），
 * 让 GPS Test / 导航软件把它识别成一台支持超多频段的设备。
 *
 * 一眼辨认自检数据：98 条记录覆盖全部 6 大星座的全频段、36 颗卫星全部参与定位（U），
 * 且载噪比 C/N0 全在 36~46 dB-Hz 之间（强信号但不夸张，接近真实环境强信号水平，
 * 让导航软件以为设备卫星信号很好）；GPSTest 中看到「全星座全频段 98 条 + 全部 U + 信号 36~46」即为自检数据。
 */
object SelfTestSats {
    /** 自检卫星信号强度范围：36~46 dB-Hz（真实强信号区间，避免 88.0 这种不可能值让导航/系统判定异常） */
    const val CN0_MIN = 36.0f
    const val CN0_MAX = 46.0f

    // 星座编号与 android.location.GnssStatus 常量一致
    private const val GPS = 1
    private const val GLONASS = 3
    private const val QZSS = 4
    private const val BEIDOU = 5
    private const val GALILEO = 6
    private const val NAVIC = 7

    private class Band(val label: String, val mhz: Double)

    private class Group(
        val constellation: Int,
        val constellationName: String,
        val svids: IntRange,
        val bands: List<Band>
    )

    private val GROUPS: List<Group> = listOf(
        Group(
            GPS, "GPS", 1..8,
            listOf(Band("L1", 1575.42), Band("L2", 1227.60), Band("L5", 1176.45))
        ),
        Group(
            BEIDOU, "北斗", 1..8,
            listOf(Band("B1I", 1561.098), Band("B1C", 1575.42), Band("B2a", 1176.45), Band("B2b", 1207.14))
        ),
        Group(GLONASS, "GLONASS", 1..8, listOf(Band("G1", 1602.0))),
        Group(
            GALILEO, "Galileo", 1..6,
            listOf(Band("E1", 1575.42), Band("E5a", 1176.45), Band("E5b", 1207.14))
        ),
        Group(
            QZSS, "QZSS", 193..196,
            listOf(Band("L1", 1575.42), Band("L2", 1227.60), Band("L5", 1176.45))
        ),
        Group(NAVIC, "NavIC", 1..2, listOf(Band("L5", 1176.45), Band("S", 2492.028)))
    )

    /** 卫星条目（一颗卫星的每个频点算一条，与系统 GnssStatus 一致） */
    val list: List<SatInfo> = buildList {
        for (g in GROUPS) {
            for (svid in g.svids) {
                val elev = 25f + ((svid * 7) % 50)
                val azim = ((svid * 47) % 360).toFloat()
                for ((bi, b) in g.bands.withIndex()) {
                    add(
                        SatInfo(
                            svid = svid,
                            constellation = g.constellation,
                            cn0 = cn0For(svid, bi, g.bands.size),
                            elevation = elev,
                            azimuth = azim,
                            usedInFix = true,
                            freqHz = (b.mhz * 1e6).toFloat()
                        )
                    )
                }
            }
        }
    }

    /**
     * 单颗卫星某个频段的信号强度：36.0~46.0 dB-Hz 之间按 SVID 错开，主频段略高、副频段略低，
     * 看起来像真实环境下的强信号（不是 88.0 这种一眼假的值）。
     */
    private fun cn0For(svid: Int, bandIndex: Int, bandCount: Int): Float {
        val base = 36.0 + ((svid * 13) % 7) * 1.2 // 36.0 ~ 43.2
        val bandBoost = if (bandCount <= 1) 2.0 else (bandCount - 1 - bandIndex) * (4.0 / bandCount)
        val v = (base + bandBoost).coerceIn(CN0_MIN.toDouble(), CN0_MAX.toDouble())
        return (Math.round(v * 10.0) / 10.0).toFloat()
    }

    /** 条目数（多频展开后的卫星记录数，即 GPSTest 列表行数） */
    val COUNT: Int = list.size

    /** 实际卫星颗数（同一颗卫星的多个频点只算一颗） */
    val PRN_COUNT: Int = GROUPS.sumOf { it.svids.count() }

    fun stats(): SatStats = SatWire.stats(list)

    /** 自检卫星摘要（写入运行日志与界面提示） */
    fun summary(): String = buildString {
        append("多频多星座 ${list.size} 条（${PRN_COUNT} 颗）：")
        append(GROUPS.joinToString(" · ") { g ->
            val count = g.svids.count()
            "${g.constellationName} ${count}×" + g.bands.joinToString("/") { it.label }
        })
        append("；C/N0 36~46 dB-Hz（强信号、接近真实）")
    }

    /**
     * 与发送端 T_SAT 同格式的卫星快照 JSON（模块 SatMask 用同一套解析）。
     * 这里不受 SatWire.MAX_SATS=48（UDP 单包 1400 字节限制）的约束，直接写全部多频条目。
     */
    fun encoded(sid: String): String {
        val arr = JSONArray()
        for (s in list) {
            val e = JSONArray()
            e.put(s.svid)
            e.put(s.constellation)
            e.put(Math.round(s.cn0 * 10.0) / 10.0)
            // MHz 两位小数（与 SatWire 编码一致；解码侧再 ×1e6 还原 Hz）
            e.put(Math.round(s.freqHz / 1e4) / 100.0)
            e.put(if (s.usedInFix) 1 else 0)
            e.put(s.elevation.toInt())
            e.put(s.azimuth.toInt())
            arr.put(e)
        }
        val st = stats()
        return JSONObject().apply {
            put("v", Protocol.VERSION)
            put("t", Protocol.T_SAT)
            put("sid", sid)
            put("vis", st.visible)
            put("used", st.used)
            put("mean", Math.round(st.meanCn0 * 10.0) / 10.0)
            put("max", Math.round(st.maxCn0 * 10.0) / 10.0)
            put("s", arr)
        }.toString()
    }
}
