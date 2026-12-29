package top.wxip.gpslink.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import top.wxip.gpslink.mock.InjectionProfile

/**
 * 机型检测与厂商适配。
 *
 * 对齐竞品「自动识别机型 / 针对不同品牌平板的适配策略」：
 *  - 识别厂商、ROM 类型（OriginOS / HyperOS / MIUI / HarmonyOS / MagicOS / ColorOS / One UI / ZUI 等）、
 *    设备形态（手机 / 平板·车机）、是否有 GPS 硬件框架；
 *  - 给出该机型推荐的注入档案（如 vivo 有框优先「纯 GPS 透传」、无 GPS 硬件用「无 GPS 平板兼容」、
 *    其余按是否有 GPS 框架走「智能适配」）；
 *  - 给出该厂商专属的后台保活 / 权限 / 扫描干扰适配步骤与 Shizuku 建议。
 */
object DeviceModel {

    data class Profile(
        val vendorKey: String,
        val brandLabel: String,
        val romName: String,
        val deviceType: String,
        val hasGpsFeature: Boolean,
        val isTablet: Boolean,
        val recommendedProfile: InjectionProfile,
        val recommendReason: String,
        val steps: List<String>,
        val shizukuHint: String
    ) {
        /** 一行简报，供体检项 / 报告头部使用 */
        fun brief(): String =
            "$brandLabel · $romName · $deviceType · ${if (hasGpsFeature) "有 GPS 框架" else "无 GPS 硬件"}" +
                " · 推荐「${recommendedProfile.label}」"
    }

    fun detect(ctx: Context): Profile {
        val m = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        val pm = ctx.packageManager
        val hasGps = try { pm.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS) } catch (_: Throwable) { true }
        val hasTelephony = try { pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) } catch (_: Throwable) { false }
        val swDp = try { ctx.resources.configuration.smallestScreenWidthDp } catch (_: Throwable) { 0 }
        val isTablet = swDp >= 600 || !hasTelephony

        val vendorKey: String
        val brand: String
        when {
            m.contains("vivo") || m.contains("iqoo") -> { vendorKey = "vivo"; brand = "vivo / iQOO" }
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> { vendorKey = "xiaomi"; brand = "小米 / Redmi" }
            m.contains("huawei") -> { vendorKey = "huawei"; brand = "华为" }
            m.contains("honor") -> { vendorKey = "honor"; brand = "荣耀" }
            m.contains("oppo") -> { vendorKey = "oppo"; brand = "OPPO" }
            m.contains("oneplus") -> { vendorKey = "oppo"; brand = "一加" }
            m.contains("realme") -> { vendorKey = "oppo"; brand = "realme" }
            m.contains("samsung") -> { vendorKey = "samsung"; brand = "三星" }
            m.contains("lenovo") || m.contains("zuk") || m.contains("zui") -> { vendorKey = "lenovo"; brand = "联想" }
            else -> { vendorKey = "other"; brand = Build.MANUFACTURER.ifBlank { "Android" } }
        }

        val rom = detectRom(vendorKey)
        val deviceType = if (isTablet) "平板 / 车机" else "手机"

        // 推荐原则（按设备能力 + 使用场景）：
        //  - 无 GPS 模块的接收端（只有网络定位可用）：推荐「无 GPS 平板兼容」（network + fused），不依赖 gps 槽位；
        //  - 有 GPS 硬件、要用发送端数据顶替本机定位的接收端：推荐「融合直通优先」（fused + gps，
        //    Android 12 以下系统没有 fused 时自动退回 gps + network），只写 gps 容易被融合/网络定位拉回。
        val (rec, reason) = when {
            !hasGps -> InjectionProfile.NO_GNSS_COMPAT to
                "本机无 GPS 模块（仅网络定位可用）：推荐「无 GPS 平板兼容」（network + fused），不依赖 gps 槽位"
            else -> InjectionProfile.FUSED_PRIORITY to
                "本机有 GPS 硬件且要用发送端数据顶替本机定位：推荐「融合直通优先」（fused + gps，低版本自动退回 gps + network），避免只写 gps 被融合/网络定位拉回"
        }

        val steps = buildSteps(vendorKey, hasGps, isTablet, rom)
        val shizuku = when (vendorKey) {
            "vivo" -> "强烈建议开启 Shizuku 增强：一键自动防冻结、加入白名单并关闭扫描干扰，可显著缓解卡首点"
            "xiaomi" -> "可选：Shizuku 自动授权模拟位置、加入电池白名单并关闭 WLAN/蓝牙扫描"
            "huawei", "honor" -> "可选：Shizuku 代授权模拟位置与自动增强，若地图过滤 isMock 可更换百度/花瓣地图"
            else -> "可选：Shizuku 可自动授权模拟位置、加入电池白名单并关闭扫描干扰"
        }

        return Profile(
            vendorKey = vendorKey,
            brandLabel = brand,
            romName = rom,
            deviceType = deviceType,
            hasGpsFeature = hasGps,
            isTablet = isTablet,
            recommendedProfile = rec,
            recommendReason = reason,
            steps = steps,
            shizukuHint = shizuku
        )
    }

    // ---------------------------------------------------------------- ROM 识别

    private fun prop(key: String): String = try {
        val v = Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
            .invoke(null, key) as? String
        v?.trim().orEmpty()
    } catch (_: Throwable) {
        ""
    }

    private fun firstProp(vararg keys: String): String {
        for (k in keys) {
            val v = prop(k)
            if (v.isNotBlank() && v != "unknown") return v
        }
        return ""
    }

    private fun detectRom(vendorKey: String): String {
        val display = Build.DISPLAY.orEmpty()
        return when (vendorKey) {
            "vivo" -> {
                val name = firstProp("ro.vivo.os.name", "ro.vivo.os.version")
                val ver = firstProp("ro.vivo.os.version")
                when {
                    name.contains("OriginOS", true) || display.contains("OriginOS", true) ->
                        "OriginOS" + if (ver.isNotBlank() && !ver.contains("OriginOS", true)) " $ver" else ""
                    name.isNotBlank() -> "$name" + if (ver.isNotBlank()) " $ver" else ""
                    else -> "FuntouchOS / OriginOS（Android ${Build.VERSION.RELEASE}）"
                }
            }
            "xiaomi" -> {
                val hyper = firstProp("ro.mi.os.version.name", "ro.mi.os.version.incremental")
                val miui = firstProp("ro.miui.ui.version.name")
                when {
                    hyper.isNotBlank() -> "HyperOS $hyper"
                    miui.isNotBlank() -> "MIUI $miui"
                    else -> "MIUI / HyperOS（Android ${Build.VERSION.RELEASE}）"
                }
            }
            "huawei", "honor" -> {
                val magic = firstProp("ro.build.version.magic")
                val emui = firstProp("ro.build.version.emui")
                val harmony = firstProp("ro.build.version.harmony", "hw_sc.build.platform.version")
                when {
                    magic.isNotBlank() -> "MagicOS $magic"
                    harmony.isNotBlank() || display.contains("Harmony", true) -> "HarmonyOS" + if (harmony.isNotBlank()) " $harmony" else ""
                    emui.isNotBlank() -> "EMUI $emui"
                    else -> "EMUI / MagicOS（Android ${Build.VERSION.RELEASE}）"
                }
            }
            "oppo" -> {
                val oplus = firstProp("ro.build.version.oplusrom", "ro.build.version.opporom")
                if (oplus.isNotBlank()) "ColorOS / realme UI $oplus" else "ColorOS（Android ${Build.VERSION.RELEASE}）"
            }
            "samsung" -> {
                val one = firstProp("ro.build.version.oneui", "ro.build.version.sem")
                if (one.isNotBlank()) "One UI $one" else "One UI（Android ${Build.VERSION.RELEASE}）"
            }
            "lenovo" -> {
                val zui = firstProp("ro.build.version.zui", "ro.zui.version")
                if (zui.isNotBlank() && zui != "0") "ZUI $zui" else "ZUI（Android ${Build.VERSION.RELEASE}）"
            }
            else -> "Android ${Build.VERSION.RELEASE}"
        }
    }

    // ---------------------------------------------------------------- 厂商适配步骤

    private fun buildSteps(vendorKey: String, hasGps: Boolean, isTablet: Boolean, rom: String): List<String> {
        val list = ArrayList<String>()
        when (vendorKey) {
            "vivo" -> {
                list.add("电池 → 后台耗电管理 → 本应用设为「允许后台高耗电」")
                list.add("多任务界面下拉锁定本应用卡片")
                list.add("i 管家 → 应用管理 → 权限管理 → 开启「自启动」")
                list.add("设置 → 位置信息 → 关闭「WLAN/蓝牙扫描」")
                list.add("优先使用深度检测推荐的「融合直通优先」档案；可用分屏同开本应用与地图验证是否后台冻结")
            }
            "xiaomi" -> {
                list.add("应用设置 → 省电策略 → 设为「无限制」")
                list.add("开启「自启动」；必要时开启「后台弹出界面」权限")
                list.add("开发者选项 → 打开「USB 调试（安全设置）」，避免应用层注入被系统拦截")
                list.add("设置 → 位置信息 → 关闭「WLAN/蓝牙扫描」")
                list.add("优先用深度检测推荐的「融合直通优先」档案；地图不跟随可换「标准 GNSS」再试")
            }
            "huawei", "honor" -> {
                list.add("应用启动管理 → 改为「手动管理」，允许自启动 / 关联启动 / 后台活动")
                list.add("电池 → 更多电池设置 → 开启「休眠时始终保持网络连接」")
                list.add("设置 → 位置信息 → 关闭「WLAN/蓝牙扫描」")
                list.add("高德若过滤模拟位置可改用百度地图或花瓣地图核对")
                list.add("推荐「融合直通优先」档案（低版本自动退回 gps+network）")
            }
            "oppo" -> {
                list.add("电池 → 应用耗电管理 → 允许「后台运行」并开启「自启动」")
                list.add("最近任务界面锁定本应用卡片")
                list.add("设置 → 位置信息 → 关闭「WLAN/蓝牙扫描」")
                list.add("优先「融合直通优先」；若蓝点被拉回再看深度检测实测推荐")
            }
            "samsung" -> {
                list.add("电池 → 后台使用限制 → 把本应用加入「从不自动休眠的应用」")
                list.add("关闭「自适应电池」对本应用的限制（如已开启）")
                list.add("设置 → 位置信息 → 关闭「WLAN/蓝牙扫描」")
                list.add("推荐「融合直通优先」档案")
            }
            "lenovo" -> {
                list.add("安全中心 → 自启动管理 → 允许本应用自启动")
                list.add("电池 → 后台高耗电 / 不优化本应用")
                list.add("设置 → 位置信息 → 关闭「WLAN/蓝牙扫描」")
            }
            else -> {
                list.add("电池优化设为「不受限制」，允许后台运行与自启动")
                list.add("设置 → 位置信息 → 关闭「WLAN/蓝牙扫描」")
                list.add("优先使用深度检测推荐的档案，不跟随再按实测结果切换")
            }
        }
        if (!hasGps) {
            list.add(0, "本机没有 GPS 模块：请务必使用「无 GPS 平板兼容」档案（network + fused），并搭配手机版地图")
        } else if (isTablet) {
            list.add("平板/车机形态：建议常驻前台或开启「后台保活（悬浮窗 + 常驻通知）」")
        }
        list.add("若以上仍不跟随：安装并启用 Shizuku，打开「启动时自动防冻结与关扫描干扰」与「关闭系统融合定位」（$rom）")
        return list
    }
}
