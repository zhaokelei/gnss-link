package top.wxip.gpslink.mock

import android.content.Context
import top.wxip.gpslink.core.Prefs

/**
 * Shizuku 增强能力的具体动作（全部走 shell 命令，失败只影响增强本身）。
 *
 * - 启动增强：电池白名单 + active 待机分桶 + 代授权模拟位置 + 关闭 WLAN/蓝牙常开扫描（记录原值，停止后恢复）
 * - 关闭融合定位：location_mode 1（仅 GPS/传感器），停止后恢复 3
 * - Shell 通道兜底：普通注入连续失败时重新授予模拟位置并压一次定位模式，帮助重建注入通道
 */
object ShizukuOps {

    private fun canRun(): Boolean = ShizukuHelper.isAvailable() && ShizukuHelper.hasPermission()

    private fun readSetting(key: String): String? {
        val r = ShizukuHelper.runShell("settings get $key") ?: return null
        if (r.first != 0) return null
        val v = r.second.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        return if (v == "null") null else v
    }

    /** 启动时应用防冻结与扫描干扰控制，返回可写入日志的简要结果 */
    fun applyStartupBoost(ctx: Context): String {
        if (!canRun()) return "Shizuku 不可用或未授权，跳过自动增强"
        val pkg = ctx.packageName
        val sb = StringBuilder()
        val wl = ShizukuHelper.whitelistBattery(pkg)
        sb.append("电池白名单=").append(if (wl == true) "成功" else "失败")
        val bucket = ShizukuHelper.runShell("am set-standby-bucket $pkg active")
        sb.append(" · active分桶=").append(if (bucket?.first == 0) "成功" else "失败")
        val mock = ShizukuHelper.grantMockLocation(pkg)
        sb.append(" · 模拟位置授权=").append(if (mock == true) "成功" else "失败")
        if (!Prefs.loadShizukuScansSaved(ctx)) {
            val wifi = readSetting("global wifi_scan_always_enabled")
            val ble = readSetting("global ble_scan_always_enabled")
            Prefs.saveShizukuScanBackup(ctx, wifi ?: "", ble ?: "", true)
            if (wifi == "1") ShizukuHelper.runShell("settings put global wifi_scan_always_enabled 0")
            if (ble == "1") ShizukuHelper.runShell("settings put global ble_scan_always_enabled 0")
            sb.append(" · 扫描干扰=已关闭")
        } else {
            if (readSetting("global wifi_scan_always_enabled") == "1") {
                ShizukuHelper.runShell("settings put global wifi_scan_always_enabled 0")
            }
            if (readSetting("global ble_scan_always_enabled") == "1") {
                ShizukuHelper.runShell("settings put global ble_scan_always_enabled 0")
            }
            sb.append(" · 扫描干扰=保持关闭")
        }
        return sb.toString()
    }

    /** 停止服务或关闭开关时恢复 WLAN/蓝牙扫描原值 */
    fun restoreScans(ctx: Context): String {
        if (!Prefs.loadShizukuScansSaved(ctx)) return ""
        if (!canRun()) return ""
        val wifi = Prefs.loadShizukuWifiScanBackup(ctx)
        val ble = Prefs.loadShizukuBleScanBackup(ctx)
        if (wifi == "0" || wifi == "1") ShizukuHelper.runShell("settings put global wifi_scan_always_enabled $wifi")
        if (ble == "0" || ble == "1") ShizukuHelper.runShell("settings put global ble_scan_always_enabled $ble")
        Prefs.saveShizukuScanBackup(ctx, "", "", false)
        return "已恢复 WLAN/蓝牙扫描开关"
    }

    /** 关闭系统融合定位（仅 GPS/传感器） */
    fun disableFused(): Boolean? = ShizukuHelper.setLocationMode(1)

    fun restoreFused(): Boolean? = ShizukuHelper.setLocationMode(3)

    /** Shell 通道兜底：重新授予模拟位置并压一次定位模式 */
    fun shellFallbackRepair(ctx: Context): String {
        if (!canRun()) return "Shizuku 不可用或未授权"
        val pkg = ctx.packageName
        val mock = ShizukuHelper.grantMockLocation(pkg)
        val mode = ShizukuHelper.setLocationMode(1)
        return "Shell 兜底：重新授权模拟位置=" + (if (mock == true) "成功" else "失败") +
            " · 定位模式设为仅设备=" + (if (mode == true) "成功" else "失败")
    }
}
