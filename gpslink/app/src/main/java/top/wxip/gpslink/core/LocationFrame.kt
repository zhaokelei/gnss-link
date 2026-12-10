package top.wxip.gpslink.core

import android.location.Location
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONObject
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * 一帧可跨设备传输的定位数据。
 *
 * 注意坐标系：Android 系统定位输出 **WGS-84**，这里原样透传，绝不做 GCJ-02/BD-09 转换。
 * 接收端注入到 test provider 后，高德/腾讯/百度地图 App 会按各自规则再做偏移，
 * 如果这里先转成 GCJ-02 再灌进去，地图上会稳定偏移 300~700 米。
 */
data class LocationFrame(
    val lat: Double,
    val lon: Double,
    val altitude: Double,
    val accuracy: Float,
    val speed: Float,
    val bearing: Float,
    val verticalAccuracy: Float,
    val speedAccuracy: Float,
    val bearingAccuracy: Float,
    val timeMs: Long,
    /**
     * 这一帧生成时，GPS 源点已经"老"了多少毫秒。
     *
     * 接收端直接用 `srcAgeMs + 收到之后过去的时间` 算源点年龄，
     * 完全不依赖两台手机的时钟同步 —— 比直接比较两端时间戳可靠得多。
     */
    val srcAgeMs: Long = 0L
) {

    fun toJson(sid: String, seq: Long): JSONObject = JSONObject().apply {
        put("v", Protocol.VERSION)
        put("t", Protocol.T_LOC)
        put("sid", sid)
        put("seq", seq)
        put("lat", lat.round(7))
        put("lon", lon.round(7))
        put("alt", altitude.round(2))
        put("acc", accuracy.toDouble().round(2))
        put("spd", speed.toDouble().round(2))
        put("brg", bearing.toDouble().round(2))
        put("vacc", verticalAccuracy.toDouble().round(2))
        put("sacc", speedAccuracy.toDouble().round(2))
        put("bacc", bearingAccuracy.toDouble().round(2))
        put("tms", timeMs)
        put("age", srcAgeMs)
        put("stale", if (srcAgeMs > 5000) 1 else 0)
    }

    /**
     * 转成可以直接喂给 setTestProviderLocation 的 Location。
     *
     * 有三个字段是硬性要求，缺一个就抛 IllegalArgumentException：
     *  - time != 0
     *  - elapsedRealtimeNanos != 0（必须是本机时钟，不能沿用发送端的时间）
     *  - accuracy > 0
     */
    fun toLocation(provider: String, stats: SatStats? = null): Location = Location(provider).apply {
        latitude = this@LocationFrame.lat
        longitude = this@LocationFrame.lon
        altitude = this@LocationFrame.altitude
        accuracy = this@LocationFrame.accuracy.coerceAtLeast(1f)
        speed = this@LocationFrame.speed.coerceAtLeast(0f)
        bearing = this@LocationFrame.bearing
        time = System.currentTimeMillis()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        // 三个精度字段是 API 26 才有，低版本直接写会 NoSuchMethodError
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            verticalAccuracyMeters = this@LocationFrame.verticalAccuracy.coerceAtLeast(0f)
            speedAccuracyMetersPerSecond = this@LocationFrame.speedAccuracy.coerceAtLeast(0f)
            bearingAccuracyDegrees = this@LocationFrame.bearingAccuracy.coerceAtLeast(0f)
        }

        // AOSP 的 GnssLocationProvider 会给定位结果塞这几个 extras，
        // 读 getExtras() 的应用（GPS Test、部分导航 SDK）就是靠它显示卫星数。
        // 模拟位置默认没有这些字段，我们补上，让下游应用至少能读到"多少颗星"。
        if (stats != null && stats.visible > 0) {
            extras = Bundle().apply {
                putInt("satellites", stats.used)
                putFloat("meanCn0", stats.meanCn0)
                putFloat("maxCn0", stats.maxCn0)
            }
        }

        // setTestProviderLocation 在系统侧会调 makeComplete()，对没打标记的字段
        // 一律补成 0 并标记为「有效」。速度/航向因此会被清零，导航软件就认为车没动。
        // 显式置一遍 has* 标记，让系统原样保留我们注入的值。
        markValid()
    }

    /** 反射设置 Location 的 has* 标记；隐藏 API，失败时保持原样不影响主流程 */
    private fun Location.markValid() {
        // 我们给这些字段都赋了明确值，所以统一标记为有效
        val always = listOf("setHasSpeed", "setHasBearing", "setHasAccuracy", "setHasAltitude")
        // 下面三项会读取 *AccuracyMeters/Degrees，都是 API 26 的 getter，低版本不能碰
        val conditional = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            listOf(
                "setHasVerticalAccuracy" to verticalAccuracyMeters,
                "setHasSpeedAccuracy" to speedAccuracyMetersPerSecond,
                "setHasBearingAccuracy" to bearingAccuracyDegrees,
            )
        } else emptyList()
        val type = Boolean::class.javaPrimitiveType ?: return
        for (name in always) {
            try {
                Location::class.java.getMethod(name, type).invoke(this, true)
            } catch (_: Throwable) {
                // 命中隐藏 API 限制时忽略，行为退回系统默认
            }
        }
        for ((name, value) in conditional) {
            try {
                Location::class.java.getMethod(name, type).invoke(this, value > 0f)
            } catch (_: Throwable) {
                // 同上
            }
        }
    }

    companion object {

        fun fromLocation(loc: Location): LocationFrame = LocationFrame(
            lat = loc.latitude,
            lon = loc.longitude,
            altitude = if (loc.hasAltitude()) loc.altitude else 0.0,
            accuracy = if (loc.hasAccuracy()) loc.accuracy else 5f,
            // 静止时 GPS 的多普勒测速会随机抖动在 0~1.5km/h 之间（位置不动、速度在跳）。
            // 低于 0.5m/s（1.8km/h）直接归零：停车/站立时速度稳定显示 0，
            // 又不影响真实低速移动（步行约 1.4m/s 远高于阈值）。
            speed = if (loc.hasSpeed() && loc.speed >= 0.5f) loc.speed else 0f,
            // 速度归零时航向没有意义，一并归零，避免 UI 上航向乱转
            bearing = if (loc.hasBearing() && loc.hasSpeed() && loc.speed >= 0.5f) loc.bearing else 0f,
            verticalAccuracy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                loc.hasVerticalAccuracy()) loc.verticalAccuracyMeters else 0f,
            speedAccuracy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                loc.hasSpeedAccuracy()) loc.speedAccuracyMetersPerSecond else 0f,
            bearingAccuracy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                loc.hasBearingAccuracy()) loc.bearingAccuracyDegrees else 0f,
            timeMs = System.currentTimeMillis(),
            srcAgeMs = when {
                // 单调时钟不受系统校时影响，两端不存在时钟偏差
                loc.elapsedRealtimeNanos > 0 ->
                    ((SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L)
                        .coerceIn(0L, 30_000L)
                loc.time > 0 ->
                    (System.currentTimeMillis() - loc.time).coerceIn(0L, 30_000L)
                else -> 0L
            }
        )

        fun fromJson(o: JSONObject): LocationFrame? {
            if (!o.has("lat") || !o.has("lon")) return null
            return LocationFrame(
                lat = o.getDouble("lat"),
                lon = o.getDouble("lon"),
                altitude = o.optDouble("alt", 0.0),
                accuracy = o.optDouble("acc", 5.0).toFloat(),
                speed = o.optDouble("spd", 0.0).toFloat(),
                bearing = o.optDouble("brg", 0.0).toFloat(),
                verticalAccuracy = o.optDouble("vacc", 0.0).toFloat(),
                speedAccuracy = o.optDouble("sacc", 0.0).toFloat(),
                bearingAccuracy = o.optDouble("bacc", 0.0).toFloat(),
                timeMs = o.optLong("tms", System.currentTimeMillis()),
                srcAgeMs = o.optLong("age", 0L)
            )
        }
    }
}

/** 保留 digits 位小数，减小 JSON 体积 */
private fun Double.round(digits: Int): Double {
    val f = 10.0.pow(digits)
    return (this * f).roundToLong() / f
}
