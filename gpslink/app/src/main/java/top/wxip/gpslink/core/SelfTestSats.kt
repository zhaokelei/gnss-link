package top.wxip.gpslink.core

/**
 * Root 注入自检用的「一眼可辨认」模拟卫星数据。
 *
 * 设计目标：在 GPS Test 这类软件里一眼就能确认「显示的是 GNSS Link 自检数据，不是真实 GPS」：
 *  - 10 颗卫星全部是 GPS（GPSTest 显示美国旗 / L1），ID 1~10；
 *  - 载噪比 C/N0 统一 88.0 dB-Hz（真实环境几乎不会超过 50，整列全是 88.0 非常醒目）；
 *  - 全部参与定位（U），高度角 39~75°，方位角 30~300° 均匀分布，频点 L1 1575.42 MHz。
 */
object SelfTestSats {
    const val CN0 = 88.0f
    const val COUNT = 10
    const val GPS_CONSTELLATION = 1
    const val L1_HZ = 1575.42e6f

    val list: List<SatInfo> = (1..COUNT).map { i ->
        SatInfo(
            svid = i,
            constellation = GPS_CONSTELLATION,
            cn0 = CN0,
            elevation = 39f + (i - 1) * 4f,
            azimuth = ((i * 30) % 360).toFloat(),
            usedInFix = true,
            freqHz = L1_HZ
        )
    }

    fun stats(): SatStats = SatWire.stats(list)

    /** 与发送端 T_SAT 同格式的卫星快照 JSON（模块 SatMask 直接用同一套解析） */
    fun encoded(sid: String): String = SatWire.encode(sid, list).toString()
}
