package top.wxip.gpslink.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.Criteria
import android.location.LocationManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import top.wxip.gpslink.mock.InjectionProfile
import top.wxip.gpslink.mock.MockLocationEngine
import top.wxip.gpslink.mock.ShizukuHelper
import top.wxip.gpslink.ui.OverlayHud
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 设备诊断。
 *
 * 三件事：
 *  1. [inspect]   静态体检：只读探测权限、模拟位置授权、定位服务、定位硬件、系统环境，
 *                 不修改任何系统状态，任何一步失败都降级成一条 Item，绝不抛异常；
 *  2. [slotTest]  动态写入自检：临时 prepare / 注入一帧 / 读回 / release，
 *                 只在接收或发送服务未运行时由界面调用；
 *  3. [format] / [export]：生成可复制、可分享的纯文本报告，并写到应用缓存目录。
 *
 * 所有超出 minSdk 19 的系统 API 都按 [Build.VERSION.SDK_INT] 分支并包在 try/catch 里。
 */
object DeviceDiagnostics {

    enum class Status(val label: String, val mark: String) {
        OK("就绪", "[OK]"),
        WARN("注意", "[!!]"),
        BAD("异常", "[XX]"),
        INFO("信息", "[i]")
    }

    data class Item(
        /** 唯一键，如 "perm.fine" */
        val key: String,
        /** 分组：权限 / 模拟位置 / 定位服务 / 定位硬件 / 系统环境 / 注入实测 */
        val group: String,
        /** 短标题，如 "定位权限" */
        val title: String,
        val status: Status,
        /** 人话描述，非空 */
        val detail: String,
        /** 建议动作，可为空 */
        val action: String = ""
    )

    data class Report(
        val items: List<Item>,
        val okCount: Int,
        val warnCount: Int,
        val badCount: Int,
        /** 一句话结论 */
        val summary: String,
        /** 按厂商生成的省电/后台设置建议 */
        val vendorHint: String,
        val generatedAt: Long
    )

    // ---------------------------------------------------------------- 常量

    private const val G_PERM = "权限"
    private const val G_MOCK = "模拟位置"
    private const val G_LOC = "定位服务"
    private const val G_HW = "定位硬件"
    private const val G_ENV = "系统环境"
    private const val G_SLOT = "注入实测"

    private const val RULE = "----------------------------------------"
    private const val FALLBACK_APP = "GNSS Link"
    private const val UNKNOWN = "未知"

    /** 测试提供者探测用的临时 provider 名，探测完立刻移除 */
    private const val PROBE_PROVIDER = "gpslink_probe"

    /** 常见地图应用：包名 → 展示名 */
    private val MAP_PACKAGES = listOf(
        "com.autonavi.minimap" to "高德地图",
        "com.baidu.BaiduMap" to "百度地图",
        "com.tencent.map" to "腾讯地图",
        "com.google.android.apps.maps" to "Google 地图",
        "com.autonavi.amapauto" to "高德车机版"
    )

    // ---------------------------------------------------------------- 静态体检

    /**
     * 静态体检：只读探测，不修改系统状态。
     *
     * 可在主线程调用：全部是轻量系统查询，且每个探测项都单独 try/catch，
     * 任何失败都降级成一条 Item，不向调用方抛异常。
     */
    fun inspect(ctx: Context): Report {
        return try {
            inspectInternal(ctx)
        } catch (t: Throwable) {
            // 兜底：理论上走不到，走到了也要给出一份可读报告
            val item = Item(
                "inspect.error", G_ENV, "体检执行", Status.BAD,
                "体检过程异常：${t.message ?: t.javaClass.simpleName}",
                "请重试；若持续失败请截图反馈机型与系统版本"
            )
            Report(
                items = listOf(item),
                okCount = 0, warnCount = 0, badCount = 1,
                summary = summaryOf(0, 0, 1),
                vendorHint = vendorHintFor(safeManufacturer()),
                generatedAt = System.currentTimeMillis()
            )
        }
    }

    private fun inspectInternal(ctx: Context): Report {
        val items = ArrayList<Item>(20)

        // 权限
        items += guard("perm.fine", G_PERM, "定位权限") { checkLocationPermission(ctx) }
        items += guard("perm.notify", G_PERM, "通知权限") { checkNotification(ctx) }
        items += guard("perm.overlay", G_PERM, "悬浮窗权限") { checkOverlay(ctx) }
        items += guard("perm.battery", G_PERM, "电池优化") { checkBattery(ctx) }

        // 模拟位置：一次 describe 复用给三条检查
        val access = try {
            MockLocationEngine(ctx).describe()
        } catch (_: Throwable) {
            null
        }
        items += guard("mock.granted", G_MOCK, "模拟位置授权") { mockGrantedItem(access) }
        items += guard("mock.developer", G_MOCK, "开发者选项") { mockDeveloperItem(access) }
        items += guard("mock.settings", G_MOCK, "授权入口") { mockSettingsItem(access) }

        // 定位服务
        items += guard("loc.service", G_LOC, "系统定位开关") { checkLocationService(ctx) }
        items += guard("loc.providers", G_LOC, "可用定位源") { checkProviders(ctx) }
        items += guard("loc.testprovider", G_LOC, "测试提供者能力") { checkTestProvider(ctx) }

        // 定位硬件
        items += guard("hw.gps", G_HW, "GPS 硬件") { checkGpsHardware(ctx) }
        items += guard("hw.gnss", G_HW, "GNSS 硬件信息") { checkGnssHardware(ctx) }
        items += guard("hw.sensors", G_HW, "运动传感器") { checkSensors(ctx) }
        items += guard("hw.ble", G_HW, "蓝牙 BLE") { checkBle(ctx) }

        // 系统环境
        items += guard("env.shizuku", G_ENV, "Shizuku") { checkShizuku() }
        items += guard("env.android", G_ENV, "系统与机型") {
            Item("env.android", G_ENV, "系统与机型", Status.INFO, deviceInfo())
        }
        items += guard("env.maps", G_ENV, "地图应用") { checkMaps(ctx) }

        // 机型检测与厂商适配
        items += guard("device.model", "机型适配", "机型识别") {
            val dm = DeviceModel.detect(ctx)
            Item(
                "device.model", "机型适配", "机型识别", Status.INFO, dm.brief(),
                "推荐档案：${dm.recommendedProfile.label}（${dm.recommendReason}）"
            )
        }
        items += guard("device.adapt", "机型适配", "厂商适配步骤") {
            val dm = DeviceModel.detect(ctx)
            Item(
                "device.adapt", "机型适配", "厂商适配步骤", Status.INFO,
                dm.steps.joinToString("；"),
                dm.shizukuHint
            )
        }

        return buildReport(items)
    }

    /** 每个探测项的异常护栏：任何 Throwable 都变成一条可读的 WARN 条目 */
    private inline fun guard(key: String, group: String, title: String, block: () -> Item): Item {
        return try {
            block()
        } catch (t: Throwable) {
            Item(
                key, group, title, Status.WARN,
                "检测失败：${t.message ?: t.javaClass.simpleName}",
                "可重试；若持续失败请截图反馈机型与系统版本"
            )
        }
    }

    private fun buildReport(items: List<Item>): Report {
        var ok = 0
        var warn = 0
        var bad = 0
        for (i in items) {
            when (i.status) {
                Status.OK -> ok++
                Status.WARN -> warn++
                Status.BAD -> bad++
                Status.INFO -> {}
            }
        }
        return Report(
            items = items,
            okCount = ok,
            warnCount = warn,
            badCount = bad,
            summary = summaryOf(ok, warn, bad),
            vendorHint = vendorHintFor(safeManufacturer()),
            generatedAt = System.currentTimeMillis()
        )
    }

    // ---------------------------------------------------------------- 权限

    private fun checkLocationPermission(ctx: Context): Item {
        val fine = ContextCompat.checkSelfPermission(
            ctx, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            ctx, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return if (fine) {
            val extra = if (coarse) "（粗略定位也已授予）" else "（粗略定位未授予）"
            Item("perm.fine", G_PERM, "定位权限", Status.OK, "已授予精确位置$extra")
        } else {
            val extra = if (coarse) "（当前仅授予了粗略定位）" else ""
            Item(
                "perm.fine", G_PERM, "定位权限", Status.BAD,
                "未授予定位权限，无法采集或注入位置$extra",
                "到「授权」页点「允许定位权限」"
            )
        }
    }

    private fun checkNotification(ctx: Context): Item {
        // Android 13 以下没有通知运行时权限，装了就有
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return Item("perm.notify", G_PERM, "通知权限", Status.OK, "系统无需通知运行时权限")
        }
        // POST_NOTIFICATIONS 是编译期常量字符串，低版本上也不会触发类校验问题
        val granted = ContextCompat.checkSelfPermission(
            ctx, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        return if (granted) {
            Item("perm.notify", G_PERM, "通知权限", Status.OK, "已授予通知权限，常驻通知可正常显示")
        } else {
            Item(
                "perm.notify", G_PERM, "通知权限", Status.WARN,
                "未授予通知权限，常驻通知与保活提示可能不显示",
                "到「授权」页点「允许通知」"
            )
        }
    }

    private fun checkOverlay(ctx: Context): Item {
        // canDraw 内部已处理 Android 6.0 以下恒 true
        val can = OverlayHud.canDraw(ctx)
        return if (can) {
            Item("perm.overlay", G_PERM, "悬浮窗权限", Status.OK, "已允许显示在其他应用上层")
        } else {
            Item(
                "perm.overlay", G_PERM, "悬浮窗权限", Status.WARN,
                "未授予，后台保活只能依赖常驻通知",
                "到「授权」页授予悬浮窗权限"
            )
        }
    }

    private fun checkBattery(ctx: Context): Item {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return Item("perm.battery", G_PERM, "电池优化", Status.INFO, "Android 6.0 以下没有 Doze 电池优化，无需设置")
        }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return Item(
                "perm.battery", G_PERM, "电池优化", Status.WARN,
                "无法读取电池优化状态",
                "到系统设置 → 电池 中把 GNSS Link 设为「不优化」"
            )
        val ignoring = pm.isIgnoringBatteryOptimizations(ctx.packageName)
        return if (ignoring) {
            Item("perm.battery", G_PERM, "电池优化", Status.OK, "已忽略电池优化")
        } else {
            Item(
                "perm.battery", G_PERM, "电池优化", Status.WARN,
                "受电池优化限制，后台可能被系统清理",
                "到「授权」页关闭电池优化"
            )
        }
    }

    // ---------------------------------------------------------------- 模拟位置

    private fun mockGrantedItem(access: MockLocationEngine.Access?): Item {
        if (access == null) {
            return Item(
                "mock.granted", G_MOCK, "模拟位置授权", Status.WARN,
                "无法读取模拟位置授权状态",
                "到「模拟位置」页重新检查，或稍后重试"
            )
        }
        val tierDesc = if (access.tier == MockLocationEngine.Tier.LEGACY) {
            "系统开关方式，Android 5.x 及以下"
        } else {
            "AppOps 方式，Android 6.0 及以上"
        }
        if (access.granted) {
            return Item("mock.granted", G_MOCK, "模拟位置授权", Status.OK, "已授权（$tierDesc）")
        }
        val short = when {
            access.tier == MockLocationEngine.Tier.LEGACY && !access.permission ->
                "应用未声明 ACCESS_MOCK_LOCATION，请重新安装或更新应用"
            access.tier == MockLocationEngine.Tier.LEGACY ->
                "需到 设置 → 开发者选项 勾选「允许模拟位置」"
            !access.devOptions ->
                "需先开启开发者选项，再到「选择模拟位置信息应用」里选择本应用"
            else ->
                "需到 设置 → 开发者选项 → 选择模拟位置信息应用 里选择本应用"
        }
        val why = access.why.ifBlank { "模拟位置授权未通过" }
        return Item(
            "mock.granted", G_MOCK, "模拟位置授权", Status.BAD,
            "$why；$short",
            "${access.steps} 命令行方式：${access.adb}"
        )
    }

    private fun mockDeveloperItem(access: MockLocationEngine.Access?): Item {
        if (access == null) {
            return Item("mock.developer", G_MOCK, "开发者选项", Status.WARN, "无法读取开发者选项状态")
        }
        return if (access.devOptions) {
            Item("mock.developer", G_MOCK, "开发者选项", Status.OK, "已开启")
        } else {
            Item(
                "mock.developer", G_MOCK, "开发者选项", Status.WARN,
                "未开启（无法在系统设置里选择模拟位置应用）",
                "设置 → 关于手机 → 连续点击版本号 7 次，开启开发者选项"
            )
        }
    }

    private fun mockSettingsItem(access: MockLocationEngine.Access?): Item {
        if (access == null) {
            return Item("mock.settings", G_MOCK, "授权入口", Status.WARN, "无法判断开发者选项页面是否存在")
        }
        return if (access.settingsPage) {
            Item("mock.settings", G_MOCK, "授权入口", Status.OK, "系统提供开发者选项页面")
        } else {
            Item(
                "mock.settings", G_MOCK, "授权入口", Status.WARN,
                "当前 ROM 裁掉了开发者选项页面，请用「命令行授权」里的 adb 命令",
                "授权：${access.adb}　校验：${access.adbCheck}"
            )
        }
    }

    // ---------------------------------------------------------------- 定位服务

    private fun checkLocationService(ctx: Context): Item {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return Item(
                "loc.service", G_LOC, "系统定位开关", Status.BAD,
                "系统未提供定位服务（LocationManager 不可用）",
                "确认设备是标准 Android 系统"
            )
        return if (isLocationEnabled(ctx, lm)) {
            Item("loc.service", G_LOC, "系统定位开关", Status.OK, "系统定位已开启")
        } else {
            Item(
                "loc.service", G_LOC, "系统定位开关", Status.BAD,
                "系统定位已关闭，请打开位置信息开关",
                "下拉通知栏打开「位置信息」，或到 系统设置 → 位置信息 开启"
            )
        }
    }

    /** 系统定位总开关：优先 AndroidX 兼容封装，失败再走手写版本分支 */
    @Suppress("DEPRECATION")
    private fun isLocationEnabled(ctx: Context, lm: LocationManager): Boolean {
        // 1) LocationManagerCompat 内部已按 API 28+ / 低版本分支
        try {
            return LocationManagerCompat.isLocationEnabled(lm)
        } catch (_: Throwable) {
            // 个别定制 ROM 会抛 SecurityException，继续走手写分支
        }
        // 2) API 28+ 原生方法
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                return lm.isLocationEnabled
            } catch (_: Throwable) {
            }
        }
        // 3) 低版本读 LOCATION_MODE：0 = 关闭，其它值均为开启
        return try {
            Settings.Secure.getInt(
                ctx.contentResolver,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF
            ) != Settings.Secure.LOCATION_MODE_OFF
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun checkProviders(ctx: Context): Item {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return Item("loc.providers", G_LOC, "可用定位源", Status.WARN, "没有已启用的定位源：系统未提供定位服务")
        val all = try {
            lm.getAllProviders() ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val enabled = ArrayList<String>()
        for (name in all) {
            try {
                if (lm.isProviderEnabled(name)) enabled.add(name)
            } catch (_: Throwable) {
                // 个别 provider 查询需要权限或已损坏，跳过即可
            }
        }
        return if (enabled.isEmpty()) {
            val suffix = if (all.isEmpty()) "" else "（系统提供：${all.joinToString("/")}）"
            Item(
                "loc.providers", G_LOC, "可用定位源", Status.WARN,
                "没有已启用的定位源$suffix",
                "到 系统设置 → 位置信息 打开定位开关；已开启仍为空时尝试切换注入档案"
            )
        } else {
            Item("loc.providers", G_LOC, "可用定位源", Status.OK, "已启用：${enabled.joinToString("/")}")
        }
    }

    @Suppress("DEPRECATION")
    private fun checkTestProvider(ctx: Context): Item {
        val engine = MockLocationEngine(ctx)
        if (!engine.isSelectedAsMockApp()) {
            return Item(
                "loc.testprovider", G_LOC, "测试提供者能力", Status.WARN,
                "未获得模拟位置授权，跳过测试提供者探测",
                "先完成「模拟位置」授权"
            )
        }
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return Item(
                "loc.testprovider", G_LOC, "测试提供者能力", Status.BAD,
                "注册失败：系统未提供定位服务"
            )
        return try {
            // 先清一次，避免上次异常退出残留同名 provider 导致 addTestProvider 抛出"已存在"
            try {
                lm.removeTestProvider(PROBE_PROVIDER)
            } catch (_: Throwable) {
            }
            lm.addTestProvider(
                PROBE_PROVIDER,
                false, false, false, false,
                true, true, true,
                Criteria.POWER_LOW, Criteria.ACCURACY_FINE
            )
            lm.setTestProviderEnabled(PROBE_PROVIDER, true)
            Item("loc.testprovider", G_LOC, "测试提供者能力", Status.OK, "可注册并启用测试提供者")
        } catch (t: Throwable) {
            Item(
                "loc.testprovider", G_LOC, "测试提供者能力", Status.BAD,
                "注册失败：${t.message ?: t.javaClass.simpleName}",
                "部分 ROM 会拦截测试提供者；可尝试切换注入档案，或用 Shizuku 关闭融合定位"
            )
        } finally {
            try {
                lm.removeTestProvider(PROBE_PROVIDER)
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------------------------------------------------------- 定位硬件

    private fun checkGpsHardware(ctx: Context): Item {
        val has = try {
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)
        } catch (_: Throwable) {
            false
        }
        return if (has) {
            Item("hw.gps", G_HW, "GPS 硬件", Status.OK, "设备具备 GPS 硬件")
        } else {
            Item(
                "hw.gps", G_HW, "GPS 硬件", Status.WARN,
                "设备没有 GPS 模块，属无 GPS 平板/车机；建议在「注入档案」里选「无 GPS 平板兼容」",
                "注入档案选择「无 GPS 平板兼容」，只顶替 network 与 fused"
            )
        }
    }

    private fun checkGnssHardware(ctx: Context): Item {
        // gnssYearOfHardware 是 API 29 新增
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val year = try {
                (ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.gnssYearOfHardware ?: 0
            } catch (_: Throwable) {
                0
            }
            if (year > 0) {
                return Item("hw.gnss", G_HW, "GNSS 硬件信息", Status.OK, "GNSS 硬件年份 $year")
            }
        }
        return Item("hw.gnss", G_HW, "GNSS 硬件信息", Status.INFO, "系统未报告 GNSS 硬件年份")
    }

    private fun checkSensors(ctx: Context): Item {
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return Item(
                "hw.sensors", G_HW, "运动传感器", Status.WARN,
                "缺少：加速度计、陀螺仪、磁场传感器（系统未提供传感器服务）"
            )
        val missing = ArrayList<String>()
        fun probe(type: Int, name: String) {
            val exists = try {
                sm.getDefaultSensor(type) != null
            } catch (_: Throwable) {
                false
            }
            if (!exists) missing.add(name)
        }
        probe(Sensor.TYPE_ACCELEROMETER, "加速度计")
        probe(Sensor.TYPE_GYROSCOPE, "陀螺仪")
        probe(Sensor.TYPE_MAGNETIC_FIELD, "磁场传感器")
        return if (missing.isEmpty()) {
            Item("hw.sensors", G_HW, "运动传感器", Status.OK, "加速度计、陀螺仪、磁场传感器齐全")
        } else {
            Item(
                "hw.sensors", G_HW, "运动传感器", Status.WARN,
                "运动传感器不完整，缺少：${missing.joinToString("、")}；可能影响航向与速度推算",
                "部分平板/车机本身没有陀螺仪，可忽略；导航类应用可能无法显示朝向"
            )
        }
    }

    private fun checkBle(ctx: Context): Item {
        val le = try {
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        } catch (_: Throwable) {
            false
        }
        return if (le) {
            Item("hw.ble", G_HW, "蓝牙 BLE", Status.OK, "支持 BLE")
        } else {
            Item("hw.ble", G_HW, "蓝牙 BLE", Status.INFO, "不支持 BLE（仅能用局域网或安卓蓝牙）")
        }
    }

    // ---------------------------------------------------------------- 系统环境

    private fun checkShizuku(): Item {
        val available = ShizukuHelper.isAvailable()
        if (!available) {
            return Item(
                "env.shizuku", G_ENV, "Shizuku", Status.INFO,
                "未安装 Shizuku（可选增强）",
                "需要关闭系统融合定位时再安装 Shizuku（Android 6.0 及以上）"
            )
        }
        val granted = ShizukuHelper.hasPermission()
        if (!granted) {
            return Item(
                "env.shizuku", G_ENV, "Shizuku", Status.WARN,
                "已安装未授权，授权后可关闭系统融合定位",
                "打开 Shizuku 并允许 GNSS Link 使用 Shizuku 权限"
            )
        }
        val fusedOff = try {
            MockLocationEngine.fusedDisabledByUs
        } catch (_: Throwable) {
            false
        }
        val detail = "已授权，可关闭融合定位" + if (fusedOff) "；当前融合定位已关闭（location_mode=1）" else ""
        val action = if (fusedOff) "" else "注入被真实位置覆盖时，可在接收端开启「关闭融合定位」"
        return Item("env.shizuku", G_ENV, "Shizuku", Status.OK, detail, action)
    }

    private fun checkMaps(ctx: Context): Item {
        val pm = ctx.packageManager
        val found = ArrayList<String>()
        for ((pkg, label) in MAP_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0)
                found.add(label)
            } catch (_: Throwable) {
                // 未安装，或受 Android 11+ 包可见性限制看不到
            }
        }
        return if (found.isNotEmpty()) {
            Item("env.maps", G_ENV, "地图应用", Status.OK, "已检测到：${found.joinToString("、")}")
        } else {
            Item(
                "env.maps", G_ENV, "地图应用", Status.INFO,
                "未检测到常见地图应用（Android 11+ 包可见性限制下可能不完整）",
                "可安装高德或百度地图用于核对注入效果"
            )
        }
    }

    // ---------------------------------------------------------------- 动态写入自检

    /**
     * 动态写入自检：会临时 prepare / 注入一帧 / 读回 / release 模拟位置。
     *
     * 调用方必须保证接收/发送服务未在运行，否则会顶替正在工作的测试提供者。
     */
    fun slotTest(ctx: Context, profile: InjectionProfile): List<Item> {
        val items = mutableListOf<Item>()
        var engine: MockLocationEngine? = null
        try {
            val e = MockLocationEngine(ctx)
            engine = e
            if (!e.isSelectedAsMockApp()) {
                return listOf(
                    Item(
                        "slot.auth", G_SLOT, "动态写入自检", Status.BAD,
                        "未获得模拟位置授权，跳过动态写入自检",
                        "先完成「模拟位置」授权"
                    )
                )
            }
            e.prepare(profile)
            val lat = 39.9042
            val lon = 116.4074
            val frame = LocationFrame(lat, lon, 30.0, 5f, 0f, 0f, 5f, 0.5f, 90f, System.currentTimeMillis())
            val injected = e.inject(frame)
            val rb = e.readBack()

            val fallback = if (e.effectiveProfile != profile) {
                "（请求的档案不可用，已回退为「${e.effectiveProfile.label}」）"
            } else {
                ""
            }
            val active = e.activeProviders.joinToString("/").ifEmpty { "无" }
            items += Item(
                "slot.prepare", G_SLOT, "启用提供者", Status.OK,
                "档案「${profile.label}」实际启用：$active$fallback"
            )

            if (!injected) {
                items += Item(
                    "slot.inject", G_SLOT, "写入测试帧", Status.BAD,
                    "写入失败：${e.lastError ?: "未知原因"}",
                    "确认已授予定位权限，并尝试切换注入档案"
                )
            } else {
                items += Item(
                    "slot.inject", G_SLOT, "写入测试帧", Status.OK,
                    "已写入测试坐标 (39.90420, 116.40740)"
                )
            }

            if (rb == null) {
                items += Item(
                    "slot.readback", G_SLOT, "系统回读", Status.BAD,
                    "系统未回读到注入位置，可能被 ROM 拦截",
                    "确认已授予定位权限；部分 ROM 需要先用 Shizuku 关闭融合定位"
                )
            } else {
                val delta = Geo.distanceMeters(lat, lon, rb.lat, rb.lon)
                val inRange = delta <= 80.0
                val mockNote = if (rb.isMock) "" else "（未带 mock 标记，个别 ROM 会省略）"
                val ok = inRange && rb.isMock
                items += Item(
                    "slot.readback", G_SLOT, "系统回读",
                    if (inRange) Status.OK else Status.BAD,
                    "与注入点相差 ${fmt1(delta)} 米 · provider=${rb.provider} · mock=${rb.isMock}$mockNote",
                    if (ok) "" else "检查是否被融合定位覆盖，可尝试切换注入档案或 Shizuku 关闭融合定位"
                )
            }
        } catch (t: Throwable) {
            items += Item(
                "slot.error", G_SLOT, "动态写入自检", Status.BAD,
                "执行失败：${t.message ?: t.javaClass.simpleName}"
            )
        } finally {
            try {
                engine?.release()
            } catch (_: Throwable) {
            }
        }
        return items
    }

    // ---------------------------------------------------------------- 文本报告

    /** 给界面直接渲染用的单行文本，如 "[OK] 定位权限 · 已授予精确位置" */
    fun lineOf(item: Item): String = "${item.status.mark} ${item.title} · ${item.detail}"

    /**
     * 生成可复制/可分享的纯文本报告。
     *
     * 除应用版本与设备型号外不读取任何系统状态，便于单测。
     */
    fun format(
        ctx: Context,
        report: Report,
        status: LinkStatus = LinkStatus(),
        extra: String = ""
    ): String {
        val app = try {
            appInfo(ctx)
        } catch (_: Throwable) {
            "$FALLBACK_APP v$UNKNOWN (versionCode $UNKNOWN)"
        }
        return try {
            formatText(app, deviceInfo(), report, status, extra)
        } catch (t: Throwable) {
            // 极端兜底：至少给出结论，不让调用方拿到空串
            "GNSS Link 设备诊断报告\n生成时间: ${timeText(report.generatedAt)}\n应用: $app\n设备: ${deviceInfo()}\n" +
                "体检结论: ${report.summary}\n厂商建议: ${report.vendorHint}\n"
        }
    }

    /** 纯函数版报告拼装：不碰 Context / Build，单测直接喂数据 */
    internal fun formatText(
        appInfo: String,
        deviceInfo: String,
        report: Report,
        status: LinkStatus = LinkStatus(),
        extra: String = ""
    ): String {
        val sb = StringBuilder(1024)
        sb.append("GNSS Link 设备诊断报告\n")
        sb.append("生成时间: ").append(timeText(report.generatedAt)).append('\n')
        sb.append("应用: ").append(appInfo).append('\n')
        sb.append("设备: ").append(deviceInfo).append('\n')
        sb.append(RULE).append('\n')

        // 按分组聚合，保持条目首次出现的顺序
        val groups = LinkedHashMap<String, MutableList<Item>>()
        for (item in report.items) {
            var list = groups[item.group]
            if (list == null) {
                list = ArrayList()
                groups[item.group] = list
            }
            list.add(item)
        }
        if (groups.isEmpty()) {
            sb.append("（无体检条目）\n")
        }
        for ((group, list) in groups) {
            sb.append('[').append(group).append("]\n")
            for (item in list) {
                sb.append(lineOf(item)).append('\n')
                if (item.action.isNotBlank()) {
                    sb.append("    建议: ").append(item.action.trim()).append('\n')
                }
            }
        }

        sb.append(RULE).append('\n')
        val summary = report.summary.ifBlank { summaryOf(report.okCount, report.warnCount, report.badCount) }
        sb.append("体检结论: ").append(summary).append('\n')
        sb.append("厂商建议: ").append(report.vendorHint.ifBlank { "无" }).append('\n')
        sb.append("[最近运行状态]\n")
        sb.append(runtimeText(status))
        if (extra.isNotBlank()) {
            sb.append("[补充]\n")
            sb.append(extra.trim()).append('\n')
        }
        return sb.toString()
    }

    /** [最近运行状态] 段落 */
    internal fun runtimeText(s: LinkStatus): String {
        val sb = StringBuilder(256)
        sb.append("角色: ").append(roleText(s.role)).append('\n')
        sb.append("运行: ").append(yn(s.running)).append(" · 注入档案: ")
            .append(s.injectProfile.ifBlank { "默认" }).append('\n')
        val pair = s.peer.ifBlank { "无" }
        val rtt = if (s.rttMs < 0L) "RTT 未知" else "RTT ${s.rttMs} ms"
        sb.append("链路: 对端 ").append(pair)
            .append(" · 在线 ").append(yn(s.online))
            .append(" · ").append(rtt)
            .append(" · 丢包 ").append(String.format(Locale.US, "%.1f%%", s.lossPercent)).append('\n')
        if (s.fixCount <= 0L && s.lat == 0.0 && s.lon == 0.0) {
            sb.append("定位: 尚无定位数据 · 帧数 ").append(s.fixCount).append('\n')
        } else {
            val acc = if (s.accuracy > 0f) String.format(Locale.US, "±%.0f m", s.accuracy) else UNKNOWN
            val age = if (s.fixAgeMs < 0L) UNKNOWN else String.format(Locale.US, "%.1f s", s.fixAgeMs / 1000.0)
            sb.append("定位: ")
                .append(String.format(Locale.US, "%.5f", s.lat)).append(", ")
                .append(String.format(Locale.US, "%.5f", s.lon))
                .append(" · 精度 ").append(acc)
                .append(" · 帧数 ").append(s.fixCount)
                .append(" · ").append(String.format(Locale.US, "%.1f Hz", s.rateHz))
                .append(" · 源点年龄 ").append(age)
                .append(" · 断链保持 ").append(yn(s.bridging)).append('\n')
        }
        if (s.fixedName.isNotBlank()) {
            sb.append("固定点: ").append(s.fixedName)
                .append(if (s.fixedOverride) "（接收已暂停）" else "").append('\n')
        }
        if (s.verifyAvailable) {
            val delta = if (s.verifyDeltaM >= 0.0) String.format(Locale.US, "%.1f m", s.verifyDeltaM) else UNKNOWN
            sb.append("注入校验: 回读偏差 ").append(delta)
                .append(" · mock ").append(yn(s.verifyMock))
                .append(" · provider ").append(s.verifyProvider.ifBlank { "无" }).append('\n')
        } else {
            sb.append("注入校验: 未进行（暂无系统回读数据）\n")
        }
        if (s.nmeaPort <= 0) {
            sb.append("NMEA: 未开启\n")
        } else {
            sb.append("NMEA: 端口 ").append(s.nmeaPort)
                .append(" · 客户端 ").append(s.nmeaClients).append('\n')
        }
        return sb.toString()
    }

    /**
     * 把报告写到 ctx.cacheDir/diagnostics/gnsslink-diag-<yyyyMMdd-HHmmss>.txt，返回文件；失败返回 null。
     */
    fun export(ctx: Context, text: String): File? {
        return try {
            val dir = File(ctx.cacheDir, "diagnostics")
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                return null
            }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "gnsslink-diag-$stamp.txt")
            file.writeText(text, Charsets.UTF_8)
            if (file.isFile && file.length() > 0L) file else null
        } catch (_: Throwable) {
            null
        }
    }

    // ---------------------------------------------------------------- 纯函数工具

    /** 结论一句话：按 异常 → 注意 → 全通过 的优先级 */
    internal fun summaryOf(okCount: Int, warnCount: Int, badCount: Int): String = when {
        badCount > 0 -> "发现 ${badCount} 项异常、${warnCount} 项需注意"
        warnCount > 0 -> "${warnCount} 项需注意，其余 ${okCount} 项就绪"
        else -> "全部 ${okCount} 项检查通过"
    }

    /** 按厂商给省电/后台设置建议（不依赖 Context，入参为 Build.MANUFACTURER） */
    internal fun vendorHintFor(manufacturer: String?): String {
        val m = (manufacturer ?: "").trim().lowercase(Locale.ROOT)
        return when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ->
                "小米/红米（MIUI、HyperOS）：设置 → 应用设置 → 授权管理 → 自启动，允许 GNSS Link 自启动；" +
                    "设置 → 省电与电池 → 应用智能省电 → GNSS Link 选「无限制」，并在最近任务里锁定本应用。"
            m.contains("huawei") || m.contains("honor") || m.contains("harmony") ->
                "华为/荣耀（EMUI、HarmonyOS、MagicOS）：设置 → 电池 → 应用启动管理 → GNSS Link 关闭「自动管理」，" +
                    "改为手动管理，并允许自启动、关联启动、后台活动。"
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") || m.contains("heytap") ->
                "OPPO/一加/真我（ColorOS、realme UI）：设置 → 电池 → 更多设置 → 应用耗电管理 → GNSS Link " +
                    "打开「允许后台运行」并关闭智能省电；再到 设置 → 应用管理 → 自启动 里允许 GNSS Link。"
            m.contains("vivo") || m.contains("iqoo") ->
                "vivo/iQOO（OriginOS、FuntouchOS）：设置 → 电池 → 后台耗电管理 → GNSS Link 选「允许后台高耗电」；" +
                    "再到 设置 → 应用与权限 → 权限管理 → 自启动 里允许 GNSS Link。"
            m.contains("samsung") ->
                "三星（One UI）：设置 → 电池 → 后台使用限制 → 把 GNSS Link 加入「从不休眠的应用」；" +
                    "设置 → 电池 → 应用耗电管理 → GNSS Link 设为「不受限制」。"
            else ->
                "通用建议：到 设置 → 电池（或省电管理）把 GNSS Link 的后台策略设为「不受限制 / 不优化」，" +
                    "并允许应用自启动与后台运行，避免息屏后服务被系统清理。"
        }
    }

    private fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)

    private fun yn(b: Boolean): String = if (b) "是" else "否"

    private fun roleText(role: Role): String = when (role) {
        Role.SENDER -> "发送端"
        Role.RECEIVER -> "接收端"
        else -> "未开始"
    }

    private fun timeText(ms: Long): String = try {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))
    } catch (_: Throwable) {
        "-"
    }

    private fun safeManufacturer(): String = try {
        Build.MANUFACTURER ?: ""
    } catch (_: Throwable) {
        ""
    }

    /** 设备行：如 "Xiaomi 23127PN0CC · Android 14 (API 34)" */
    private fun deviceInfo(): String {
        return try {
            val m = Build.MANUFACTURER?.trim().orEmpty().ifEmpty { UNKNOWN }
            val model = Build.MODEL?.trim().orEmpty().ifEmpty { UNKNOWN }
            val rel = Build.VERSION.RELEASE?.trim().orEmpty().ifEmpty { UNKNOWN }
            "$m $model · Android $rel (API ${Build.VERSION.SDK_INT})"
        } catch (_: Throwable) {
            "$UNKNOWN · Android API ${Build.VERSION.SDK_INT}"
        }
    }

    /** 应用行：如 "GNSS Link v1.4.0 (versionCode 38)" */
    private fun appInfo(ctx: Context): String {
        val label = try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(ctx.packageName, 0)).toString()
        } catch (_: Throwable) {
            FALLBACK_APP
        }.ifBlank { FALLBACK_APP }
        return try {
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val name = info.versionName?.takeIf { it.isNotBlank() } ?: UNKNOWN
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                val legacy = info.versionCode
                legacy.toLong()
            }
            "$label v$name (versionCode $code)"
        } catch (_: Throwable) {
            "$label v$UNKNOWN (versionCode $UNKNOWN)"
        }
    }
}
