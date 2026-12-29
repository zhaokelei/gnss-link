package top.wxip.gpslink.core

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.Criteria
import android.location.LocationManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import top.wxip.gpslink.ui.OverlayHud

/**
 * 深度检测的完整文本报告（对齐竞品的 11 节结构）：
 *  1 设备与系统  2 系统能力声明  3 Provider 清单  4 授权与后台保活  5 槽位写入测试
 *  6 GNSS 硬件痕迹  7 传感器与惯导  8 已安装地图  9 实时定位与卫星实测
 *  10 动态轨迹与多策略实测  11 Shizuku 透视与厂商建议
 *
 * 全部探测项都包 try/catch：普通应用读不到的系统属性 / vendor 文件按「未检出 / 未获取」记录，绝不抛异常。
 */
object DeepReport {

    private fun safe(block: () -> String): String = try {
        block()
    } catch (t: Throwable) {
        "读取失败（${t.javaClass.simpleName}）"
    }

    private fun yesNo(b: Boolean): String = if (b) "有" else "无"

    private fun list2str(v: String?): String = if (v.isNullOrBlank()) "(null)" else v

    private fun prop(key: String): String = try {
        val cls = Class.forName("android.os.SystemProperties")
        val m = cls.getMethod("get", String::class.java)
        val v = m.invoke(null, key) as? String
        if (v.isNullOrBlank()) "(空)" else v
    } catch (_: Throwable) {
        "(读取失败)"
    }

    private fun versionOf(ctx: Context, pkg: String): String? = try {
        ctx.packageManager.getPackageInfo(pkg, 0).versionName
    } catch (_: Throwable) {
        null
    }

    private fun hasFeature(ctx: Context, f: String): Boolean = try {
        ctx.packageManager.hasSystemFeature(f)
    } catch (_: Throwable) {
        false
    }

    fun build(
        ctx: Context,
        strategies: List<DeepNavTest.StrategyResult>,
        conclusion: String,
        recommendedKey: String?,
        mockGranted: Boolean,
        locOn: Boolean,
        advice: String
    ): String {
        val sb = StringBuilder()
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val pm = ctx.packageManager
        val tf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        val loc = java.util.Locale.US

        // ---------- 顶部结论 ----------
        sb.append("════════ 结论 ════════\n")
        sb.append("检测时间              : ${tf.format(java.util.Date())}\n")
        sb.append("原生 gps provider     : ${safe { if (hasProvider(lm, LocationManager.GPS_PROVIDER)) "存在" else "不存在" }}\n")
        sb.append("gps 测试通道可创建    : ${if (mockGranted) safe { if (canAddTestProvider(lm)) "是" else "否" } else "否（未授权模拟位置）"}\n")
        sb.append("GNSS 框架             : ${if (hasFeature(ctx, "android.hardware.location.gps")) "有" else "无"}\n")
        sb.append("network provider 槽位 : ${safe { if (hasProvider(lm, LocationManager.NETWORK_PROVIDER)) "存在" else "不存在" }}\n")
        val fusedSlot = safe { if (hasProvider(lm, "fused")) "存在" else "无" }
        sb.append("fused 槽位直写        : ${if (mockGranted) "${fusedSlot} / 已测试" else "$fusedSlot / 未测试"}\n")
        sb.append("模拟位置授权          : ${if (mockGranted) "已授权" else "未授权"}\n")
        sb.append("定位运行时权限        : ${if (hasPerm(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) "已授予" else "未授予"}\n")
        val lastFix = lastFixSummary(ctx)
        sb.append("实测定位结果          : $lastFix\n")
        sb.append("融合通道（gps→fused） : ${if (mockGranted) fusedFollowSummary(strategies) else "未测试（缺少模拟位置授权）"}\n")
        val ranAny = strategies.any { it.state != DeepNavTest.StrategyState.SKIPPED }
        sb.append("连续轨迹移动实测      : ${if (ranAny) ranSummary(strategies) else "未运行"}\n")
        sb.append("Shizuku 增强          : ${shizukuShort(ctx)}\n\n")
        sb.append("判定（${if (ranAny) "完整实测" else "仅完成只读检测"}）：\n")
        sb.append("  ℹ️ $conclusion\n")
        if (recommendedKey != null) sb.append("     → 推荐注入档案：$recommendedKey\n")
        sb.append("═══════════════════════\n\n")

        val model = try { DeviceModel.detect(ctx) } catch (_: Throwable) { null }

        // ---------- 一、设备与系统 ----------
        sb.append("一、设备与系统\n")
        sb.append("  品牌 / 型号                    : ${Build.MANUFACTURER} / ${Build.MODEL}（${Build.BRAND}）\n")
        sb.append("  设备代号                       : ${Build.DEVICE}（${Build.PRODUCT}）\n")
        val rom = safe {
            val fields = listOf("ro.build.version.rom", "ro.build.version.opporom", "ro.build.version.emui",
                "ro.miui.ui.version.name", "ro.build.display.id")
            fields.mapNotNull { k ->
                val v = try {
                    Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, k) as? String
                } catch (_: Throwable) { null }
                if (v.isNullOrBlank()) null else "$k=$v"
            }.joinToString(" / ").ifBlank { "${Build.DISPLAY}（${Build.VERSION.INCREMENTAL}）" }
        }
        sb.append("  系统 / ROM                     : ${Build.VERSION.RELEASE} · $rom\n")
        val patch = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Build.VERSION.SECURITY_PATCH else "-"
        sb.append("  Android 版本                   : ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}，安全补丁 $patch）\n")
        sb.append("  系统构建类型                   : ${Build.TYPE} / tags=${Build.TAGS} / ro.debuggable=${prop("ro.debuggable")}\n")
        val abis = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) Build.SUPPORTED_ABIS.joinToString(", ")
            else @Suppress("DEPRECATION") listOf(Build.CPU_ABI, Build.CPU_ABI2).filter { it.isNotBlank() }.joinToString(", ")
        } catch (_: Throwable) { "未知" }
        sb.append("  CPU 架构                       : $abis\n")
        sb.append("  系统指纹                       : ${Build.FINGERPRINT}\n")
        val verName = safe { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "未知" }
        val verCode = safe {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode.toString()
            else @Suppress("DEPRECATION") pi.versionCode.toString()
        }
        sb.append("  应用包名 / 版本                : ${ctx.packageName}（$verName / $verCode）\n")
        if (model != null) {
            sb.append("  机型识别                       : ${model.brandLabel} · ${model.romName} · ${model.deviceType} · ${if (model.hasGpsFeature) "有 GPS 框架" else "无 GPS 硬件"}\n")
            sb.append("  推荐注入档案（机型适配）       : ${model.recommendedProfile.label}（${model.recommendReason}）\n")
        }
        sb.append("\n")

        // ---------- 二、系统能力声明 ----------
        sb.append("二、系统能力声明（PackageManager）\n")
        val features = listOf(
            "android.hardware.location" to "定位",
            "android.hardware.location.gps" to "GPS",
            "android.hardware.location.network" to "网络定位",
            "android.hardware.location.geofencing" to "地理围栏",
            "android.hardware.sensor.accelerometer" to "加速度计",
            "android.hardware.sensor.compass" to "指南针",
            "android.hardware.sensor.gyroscope" to "陀螺仪",
            "android.hardware.sensor.barometer" to "气压计",
            "android.hardware.telephony" to "蜂窝通信",
            "android.hardware.wifi" to "Wi-Fi",
            "android.hardware.bluetooth_le" to "蓝牙 BLE"
        )
        features.forEach { (f, label) ->
            sb.append("  $label".padEnd(38, ' ')).append(" : ${yesNo(hasFeature(ctx, f))}\n")
        }
        val totalFeat = safe { "${pm.systemAvailableFeatures.size}" }
        sb.append("  系统声明能力总数: $totalFeat\n\n")

        // ---------- 三、Provider 清单 ----------
        sb.append("三、定位 Provider 清单（只读）\n")
        val all = safe { @Suppress("DEPRECATION") lm.allProviders?.toList().orEmpty().joinToString(", ") }
        sb.append("  全部 provider                  : ${all.ifBlank { "(空)" }}\n")
        val enabled = safe {
            @Suppress("DEPRECATION")
            lm.allProviders.orEmpty().filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
                .joinToString(", ")
        }
        sb.append("  已启用的 provider              : ${enabled.ifBlank { "(空)" }}\n\n")
        sb.append("  逐个详情：\n")
        val names = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, "fused", "passive")
        for (name in names) {
            if (!safe { if (hasProvider(lm, name)) "1" else "" }.equals("1")) continue
            val line = safe {
                @Suppress("DEPRECATION")
                val p = lm.getProvider(name)
                if (p == null) "getProvider=null" else
                    "requiresSatellite=${p.requiresSatellite()} requiresNetwork=${p.requiresNetwork()} " +
                        "requiresCell=${p.requiresCell()} power=${p.powerRequirement} accuracy=${p.accuracy} " +
                        "enabled=${runCatching { if (lm.isProviderEnabled(name)) "是" else "否" }.getOrDefault("?")}"
            }
            sb.append("    ${name.padEnd(10)} $line\n")
        }
        sb.append("\n  关键槽位直查：\n")
        for (name in names) {
            val inList = safe { if (hasProvider(lm, name)) "是" else "否" }
            val provider = safe { @Suppress("DEPRECATION") if (lm.getProvider(name) != null) "是" else "否" }
            val enabledOne = safe { if (lm.isProviderEnabled(name)) "是" else "否" }
            sb.append("    ${name.padEnd(10)} 出现在列表=${inList}  getProvider!=null=${provider}  enabled=$enabledOne\n")
        }
        sb.append("  location_providers_allowed     : ${safe { list2str(Settings.Secure.getString(ctx.contentResolver, Settings.Secure.LOCATION_PROVIDERS_ALLOWED)) }}\n")
        val modeVal = safe { Settings.Secure.getInt(ctx.contentResolver, Settings.Secure.LOCATION_MODE, -1).toString() }
        sb.append("  Settings LOCATION_MODE         : $modeVal（${locModeLabel(modeVal)}）\n")
        sb.append("  isLocationEnabled()            : ${if (locOn) "是" else "否"}\n")
        sb.append("  全局 WLAN 扫描                 : ${scanState(ctx, "wifi_scan_always_enabled")}\n")
        sb.append("  全局蓝牙扫描                   : ${scanState(ctx, "ble_scan_always_enabled")}\n\n")

        // ---------- 四、授权与后台保活状态 ----------
        sb.append("四、授权与后台保活状态\n")
        sb.append("  AppOps OP_MOCK_LOCATION        : ${safe { appOpsMockMode(ctx) }}\n")
        sb.append("  是否已授权模拟位置             : ${if (mockGranted) "已授权" else "未授权"}\n")
        sb.append("  开发者选项                     : ${safe { if (Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1) "已开启" else "未开启" }}\n")
        sb.append("  精确定位权限 (FINE)            : ${if (hasPerm(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) "已授予" else "未授予"}\n")
        sb.append("  粗略定位权限 (COARSE)          : ${if (hasPerm(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)) "已授予" else "未授予"}\n")
        val bg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            (if (hasPerm(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)) "已授予" else "未授予（仅前台）")
        else "系统无需单独授予"
        sb.append("  后台定位权限 (BACKGROUND)      : $bg\n")
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            (if (hasPerm(ctx, "android.permission.POST_NOTIFICATIONS")) "已授予" else "未授予")
        else "系统无需运行时通知权限"
        sb.append("  通知权限                       : $notif\n")
        sb.append("  悬浮窗权限                     : ${safe { if (OverlayHud.canDraw(ctx)) "已授予" else "未授予" }}\n")
        val battery = safe {
            val pmw = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (pmw.isIgnoringBatteryOptimizations(ctx.packageName)) "已加白（不受限制）" else "未加白"
            } else "系统无需电池优化白名单"
        }
        sb.append("  电池优化白名单                 : $battery\n")
        val powerSave = safe {
            val pmw = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pmw.isPowerSaveMode) "开启" else "关闭"
        }
        sb.append("  系统省电模式                   : $powerSave\n\n")

        // ---------- 五、槽位写入测试 ----------
        sb.append("五、槽位写入测试（addTestProvider → 回读 → 写坐标 → 回读 → 清理）\n")
        if (!mockGranted) {
            for (name in names) {
                sb.append("  [$name]\n     状态        : 已跳过（未授权模拟位置）\n")
            }
        } else {
            for (name in names) {
                if (!hasProvider(lm, name)) continue
                sb.append("  [$name]\n")
                sb.append(slotWriteTest(ctx, lm, name))
            }
        }
        sb.append("\n")

        // ---------- 六、GNSS 硬件痕迹 ----------
        sb.append("六、GNSS 硬件痕迹\n")
        val year = safe {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "${lm.gnssYearOfHardware}" else "系统版本低于 Android 10，无法读取"
        }
        sb.append("  getGnssYearOfHardware()        : $year\n")
        val hwName = safe {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                val v = lm.gnssHardwareModelName
                if (v.isNullOrBlank()) "(空)" else v
            } else "系统版本低于 Android 10，无法读取"
        }
        sb.append("  getGnssHardwareModelName()     : $hwName\n\n")
        sb.append("  相关系统属性：\n")
        for (k in listOf("ro.allow.mock.location", "ro.gnss.sv.status", "persist.sys.gps.lpp")) {
            sb.append("    [$k]: [${prop(k)}]\n")
        }
        sb.append("\n  HAL / 驱动文件（普通应用只能探测是否存在）：\n")
        val halPaths = listOf(
            "/vendor/lib64/hw/android.hardware.gnss@2.1-impl.so",
            "/vendor/lib64/hw/android.hardware.gnss@2.0-impl.so",
            "/vendor/lib64/hw/android.hardware.gnss@1.1-impl.so",
            "/vendor/bin/hw/android.hardware.gnss@2.1-service",
            "/vendor/bin/hw/android.hardware.gnss-service",
            "/vendor/etc/gnss"
        )
        for (path in halPaths) {
            val exists = try { java.io.File(path).exists() } catch (_: Throwable) { false }
            sb.append("    ${if (exists) "是" else "否"}  $path\n")
        }
        sb.append("\n")

        // ---------- 七、传感器与惯导 ----------
        sb.append("七、传感器与导航方向/惯导辅助\n")
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sAll = try { sm?.getSensorList(Sensor.TYPE_ALL)?.size ?: 0 } catch (_: Throwable) { 0 }
        sb.append("  传感器总数                     : $sAll\n")
        fun sensorDesc(type: Int): String = try {
            val s = sm?.getDefaultSensor(type)
            if (s == null) "无" else "${s.name}（${s.vendor}）"
        } catch (_: Throwable) { "读取失败" }
        val accel = sensorDesc(Sensor.TYPE_ACCELEROMETER)
        val mag = sensorDesc(Sensor.TYPE_MAGNETIC_FIELD)
        val gyro = sensorDesc(Sensor.TYPE_GYROSCOPE)
        val baro = sensorDesc(Sensor.TYPE_PRESSURE)
        val rot = sensorDesc(Sensor.TYPE_ROTATION_VECTOR)
        val grot = sensorDesc(Sensor.TYPE_GAME_ROTATION_VECTOR)
        sb.append("  加速度计                       : $accel\n")
        sb.append("  磁力计（罗盘）                 : $mag\n")
        sb.append("  陀螺仪                         : $gyro\n")
        sb.append("  气压计                         : $baro\n")
        sb.append("  旋转矢量                       : $rot\n")
        sb.append("  游戏旋转矢量                   : $grot\n")
        val hasImu = accel != "无" && gyro != "无" && mag != "无"
        sb.append("  静止车头罗盘指向               : ${if (mag != "无" && accel != "无") "支持" else "不支持（缺磁力计/加速度计）"}\n")
        sb.append("  隧道/转向惯导平滑              : ${if (hasImu) "支持（三轴惯导完整）" else "部分支持（三轴惯导不完整）"}\n\n")

        // ---------- 八、地图应用 ----------
        sb.append("八、已安装的地图 / 导航应用与适配提醒\n")
        val maps = listOf(
            Triple("com.autonavi.minimap", "高德地图（手机版）", "优先适配 `gps`/`fused`，无真实卫星也可跟随，平板首选"),
            Triple("com.autonavi.amapauto", "高德地图（车机版）", "车机版常检查真实卫星数或系统融合，易提示搜星中"),
            Triple("com.baidu.BaiduMap", "百度地图", "兼容系统定位与网络定位；建议关闭系统 WLAN 扫描防拉回"),
            Triple("com.tencent.map", "腾讯地图", "兼容系统定位，建议搭配纯 GPS 透传或标准 GNSS"),
            Triple("com.huawei.maps.app", "花瓣地图", "兼容系统定位，可作为替代地图核对蓝点"),
            Triple("com.google.android.apps.maps", "Google 地图", "使用融合定位通道，需保证 fused 槽位写入正常")
        )
        for ((pkg, label, tip) in maps) {
            val v = versionOf(ctx, pkg)
            if (v != null) sb.append("  ${label.padEnd(22, ' ')} : 已安装（$v）· $tip\n")
            else sb.append("  ${label.padEnd(22, ' ')} : 未安装\n")
        }
        sb.append("\n")

        // ---------- 九、实时定位与卫星实测 ----------
        sb.append("九、实时定位与卫星实测\n")
        sb.append("  provider 最近定位：\n")
        val fixLines = probeProviders(ctx, lm)
        if (fixLines.isEmpty()) sb.append("    未读取到任何 provider 的定位结果（可能未授予定位权限或无缓存定位）\n")
        else fixLines.forEach { sb.append("    $it\n") }
        val sats = collectSatellites(ctx)
        sb.append("  本机卫星状态                   : 可见卫星 ${sats.first} 颗，参与定位 ${sats.second} 颗\n")
        val scanAll = scanState(ctx, "wifi_scan_always_enabled").contains("开启") || scanState(ctx, "ble_scan_always_enabled").contains("开启")
        if (scanAll) sb.append("  提醒                           : 全局 WLAN/蓝牙扫描处于开启状态，室内环境可能把位置拉回真实位置，建议关闭。\n")
        sb.append("\n")

        // ---------- 十、动态轨迹与多策略实测 ----------
        sb.append("十、动态轨迹连续回调与多档案实测（专查「改了首点却不实时动」）\n")
        if (!ranAny) {
            sb.append("  未执行（原因：${if (!mockGranted) "未获得模拟位置授权" else "系统定位总开关关闭"}）\n\n")
        } else {
            sb.append("  方法：4 种注入策略各注入 6 步连续移动（约 8 米/步），判定阈值 ${35} 米\n")
            for (r in strategies) {
                sb.append("  · ${r.profile.label}: ${r.state.label} · 首点${if (r.firstFollow) "生效" else "未生效"} · 跟随 ${r.followSteps}/${r.totalSteps}")
                if (r.maxOffsetM >= 0) sb.append(" · 最大偏差 ${"%.1f".format(loc, r.maxOffsetM)}m")
                sb.append("\n      说明: ${r.note}\n")
            }
            sb.append("  动态实测结论                   : $conclusion\n")
            if (recommendedKey != null) sb.append("  推荐注入档案                   : $recommendedKey\n")
            sb.append("\n")
        }

        // ---------- 十一、Shizuku 透视与厂商建议 ----------
        sb.append("十一、Shizuku 透视与厂商排障建议\n")
        sb.append("  Shizuku 状态                   : ${shizukuShort(ctx)}\n")
        val dump = try {
            if (top.wxip.gpslink.mock.ShizukuHelper.isAvailable() && top.wxip.gpslink.mock.ShizukuHelper.hasPermission()) {
                val r = top.wxip.gpslink.mock.ShizukuHelper.runShell("dumpsys location | head -n 24")
                val text = r?.second.orEmpty().trim()
                if (text.isBlank()) "未获取到输出" else "\n" + text.lineSequence().take(12).joinToString("\n      ") { it.take(110) }
            } else "未获取（需要安装并授权 Shizuku；普通应用无 DUMP 权限属正常）"
        } catch (_: Throwable) {
            "未获取"
        }
        sb.append("  dumpsys location               : $dump\n\n")
        sb.append(vendorAdvice(ctx, model, scanAll))
        sb.append("\n")
        sb.append("针对性建议：\n$advice\n")
        sb.append("\n──────── 报告结束 ────────\n")
        sb.append("如需人工判读，请把整份报告原样转发（含顶部结论段）。\n")
        return sb.toString()
    }

    // ---------------------------------------------------------------- 辅助探测

    private fun hasPerm(ctx: Context, p: String): Boolean = try {
        ctx.checkCallingOrSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun hasProvider(lm: LocationManager, name: String): Boolean = try {
        @Suppress("DEPRECATION")
        lm.allProviders.orEmpty().contains(name)
    } catch (_: Throwable) {
        false
    }

    private fun locModeLabel(v: String): String = when (v) {
        "0" -> "已关闭"
        "1" -> "仅设备（GPS）"
        "2" -> "仅网络（省电）"
        "3" -> "高精度"
        else -> "未知"
    }

    private fun scanState(ctx: Context, key: String): String = try {
        val v = Settings.Global.getInt(ctx.contentResolver, key, -1)
        when (v) {
            1 -> "开启（建议关闭，防 Wi-Fi/蓝牙拉回）"
            0 -> "已关闭"
            else -> "(未配置 / 系统未提供)"
        }
    } catch (_: Throwable) {
        "(读取失败)"
    }

    private fun appOpsMockMode(ctx: Context): String = try {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), ctx.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), ctx.packageName)
        }
        val name = when (mode) {
            AppOpsManager.MODE_ALLOWED -> "MODE_ALLOWED（已授予）"
            AppOpsManager.MODE_IGNORED -> "MODE_IGNORED（已忽略）"
            AppOpsManager.MODE_ERRORED -> "MODE_ERRORED（未授予）"
            AppOpsManager.MODE_DEFAULT -> "MODE_DEFAULT（跟随默认）"
            else -> "MODE_$mode"
        }
        "$name"
    } catch (t: Throwable) {
        "无法读取（${t.javaClass.simpleName}）"
    }

    private fun canAddTestProvider(lm: LocationManager): Boolean {
        return try {
            @Suppress("DEPRECATION")
            lm.addTestProvider("gpslink_probe", false, false, false, false, true, true, true,
                Criteria.POWER_LOW, Criteria.ACCURACY_FINE)
            @Suppress("DEPRECATION")
            lm.removeTestProvider("gpslink_probe")
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun lastFixSummary(ctx: Context): String = try {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!hasPerm(ctx, Manifest.permission.ACCESS_FINE_LOCATION) && !hasPerm(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)) {
            "未授予定位权限，无法读取"
        } else {
            var count = 0
            var src = ""
            @Suppress("DEPRECATION")
            for (p in lm.allProviders.orEmpty()) {
                val loc = try { lm.getLastKnownLocation(p) } catch (_: Throwable) { null }
                if (loc != null) {
                    count++
                    if (src.isBlank()) src = p
                }
            }
            if (count == 0) "暂无缓存定位结果" else "有定位结果（$count 个来源，如 $src）"
        }
    } catch (_: Throwable) {
        "读取失败"
    }

    private fun fusedFollowSummary(strategies: List<DeepNavTest.StrategyResult>): String {
        val fused = strategies.firstOrNull { it.profile == top.wxip.gpslink.mock.InjectionProfile.FUSED_PRIORITY }
            ?: return "未测试"
        return when (fused.state) {
            DeepNavTest.StrategyState.OK -> "fused 已跟随（${fused.followSteps}/${fused.totalSteps} 步）"
            DeepNavTest.StrategyState.PARTIAL -> "fused 部分跟随（${fused.followSteps}/${fused.totalSteps} 步）"
            DeepNavTest.StrategyState.FAIL -> "fused 未跟随或回读失败"
            DeepNavTest.StrategyState.SKIPPED -> "未测试"
        }
    }

    private fun ranSummary(strategies: List<DeepNavTest.StrategyResult>): String {
        val ok = strategies.count { it.state == DeepNavTest.StrategyState.OK }
        val partial = strategies.count { it.state == DeepNavTest.StrategyState.PARTIAL }
        val fail = strategies.count { it.state == DeepNavTest.StrategyState.FAIL }
        return "已实测 ${strategies.size} 种策略：正常 $ok · 部分 $partial · 未通过 $fail"
    }

    private fun shizukuShort(ctx: Context): String {
        val installed = top.wxip.gpslink.mock.ShizukuHelper.isInstalled(ctx)
        val available = top.wxip.gpslink.mock.ShizukuHelper.isAvailable()
        val granted = available && top.wxip.gpslink.mock.ShizukuHelper.hasPermission()
        return when {
            granted && Prefs.loadShizukuEnabled(ctx) -> "已授权并启用"
            granted -> "已授权（未启用）"
            available -> "待授权"
            installed -> "已安装但服务未启动"
            else -> "未安装"
        }
    }

    /** 逐个 provider 读取最近定位（只读，不注册监听） */
    private fun probeProviders(ctx: Context, lm: LocationManager): List<String> {
        val out = ArrayList<String>()
        if (!hasPerm(ctx, Manifest.permission.ACCESS_FINE_LOCATION) && !hasPerm(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)) {
            return out
        }
        try {
            @Suppress("DEPRECATION")
            for (name in lm.allProviders.orEmpty()) {
                val loc = try { lm.getLastKnownLocation(name) } catch (_: Throwable) { null } ?: continue
                val isMock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) loc.isMock else @Suppress("DEPRECATION") loc.isFromMockProvider
                val df = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                out.add(
                    "provider=${name.padEnd(9)} 坐标=${"%.6f".format(java.util.Locale.US, loc.latitude)},${"%.6f".format(java.util.Locale.US, loc.longitude)} " +
                        "精度=${"%.1f".format(java.util.Locale.US, loc.accuracy)}m 时间=${df.format(java.util.Date(loc.time))} 是否模拟=${if (isMock) "是" else "否"}"
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /** 短暂监听 GNSS 状态（最多 1.5 秒），统计可见/参与定位卫星数 */
    private fun collectSatellites(ctx: Context): Pair<Int, Int> {
        var visible = 0
        var used = 0
        try {
            val latch = java.util.concurrent.CountDownLatch(1)
            val monitor = SatelliteMonitor(ctx) { list ->
                if (list.isNotEmpty()) {
                    visible = list.size
                    used = list.count { it.usedInFix }
                    latch.countDown()
                }
            }
            monitor.start()
            try {
                latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
            monitor.stop()
        } catch (_: Throwable) {
        }
        return visible to used
    }

    /** 单个槽位写入测试：注册 → 回读注册 → 写坐标 → 回读 → 清理 */
    private fun slotWriteTest(ctx: Context, lm: LocationManager, name: String): String {
        val sb = StringBuilder()
        val lat = 39.9042
        val lon = 116.4074
        @Suppress("DEPRECATION")
        try {
            try {
                lm.addTestProvider(name, false, false, false, false, true, true, true,
                    Criteria.POWER_LOW, Criteria.ACCURACY_FINE)
            } catch (_: IllegalArgumentException) {
                // 已存在则复用
            }
            lm.setTestProviderEnabled(name, true)
            val reg = try { lm.getProvider(name) != null } catch (_: Throwable) { false }
            sb.append("     注册        : ${if (reg) "成功" else "失败"}\n")
            val locObj = android.location.Location(name).apply {
                latitude = lat
                longitude = lon
                accuracy = 5f
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    verticalAccuracyMeters = 5f
                }
            }
            lm.setTestProviderLocation(name, locObj)
            var readErr: Throwable? = null
            val rb = try { lm.getLastKnownLocation(name) } catch (t: Throwable) { readErr = t; null }
            if (readErr != null) {
                // 回读异常多为 ROM 限制（如「Failed to decode …」），统一翻成中文原因
                sb.append("     回读        : 受限（${slotWriteFailureReason(readErr as Throwable)}）\n")
            } else if (rb == null) {
                sb.append("     回读        : 未读到（写入可能未生效）\n")
            } else {
                val d = Geo.distanceMeters(lat, lon, rb.latitude, rb.longitude)
                sb.append("     回读        : 一致（偏差 ${"%.1f".format(java.util.Locale.US, d)} 米）\n")
            }
        } catch (t: Throwable) {
            sb.append("     状态        : 未完成（${slotWriteFailureReason(t)}）\n")
        } finally {
            try {
                lm.setTestProviderEnabled(name, false)
            } catch (_: Throwable) {
            }
            try {
                @Suppress("DEPRECATION")
                lm.removeTestProvider(name)
            } catch (_: Throwable) {
            }
        }
        return sb.toString()
    }

    /** 厂商针对性建议：直接用机型检测 + 厂商适配步骤生成，覆盖 vivo/OriginOS 等 ROM 的排障文案 */
    private fun vendorAdvice(ctx: Context, model: DeviceModel.Profile?, scanOn: Boolean): String {
        val sb = StringBuilder()
        val m = Build.MANUFACTURER.lowercase()
        val brand = when {
            model != null -> "${model.brandLabel}（${model.romName}）"
            m.contains("vivo") || m.contains("iqoo") -> "vivo / iQOO（OriginOS）"
            m.contains("xiaomi") || m.contains("redmi") -> "小米 / Redmi（HyperOS / MIUI）"
            m.contains("huawei") || m.contains("honor") -> "华为 / 荣耀"
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") -> "OPPO / 一加 / realme"
            else -> "${Build.MANUFACTURER}（Android ${Build.VERSION.RELEASE}）"
        }
        sb.append("  [$brand 针对性建议]\n")
        if (model != null) {
            model.steps.forEach { sb.append("    · $it\n") }
            sb.append("    · Shizuku 建议：${model.shizukuHint}\n")
        } else {
            sb.append("    · 电池优化设为不受限制，允许后台运行与自启动；关闭位置信息里的 WLAN/蓝牙扫描。\n")
        }
        if (scanOn) {
            sb.append("    · 全局 WLAN/蓝牙扫描当前为开启状态：室内或城市环境极易把蓝点拉回真实位置，建议关闭（或用 Shizuku 增强一键关闭）。\n")
        }
        sb.append("    · 验证后台冻结的小技巧：分屏同时显示本应用和地图，若分屏时正常跟随、全屏切地图就不走，即可确定是系统后台冻结引起。\n")
        return sb.toString()
    }
}
