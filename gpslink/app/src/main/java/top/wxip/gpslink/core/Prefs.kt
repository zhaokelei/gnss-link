package top.wxip.gpslink.core

import android.content.Context

/** 极简偏好存储：服务被系统重启后要能恢复参数 */
object Prefs {

    private const val FILE = "gpslink"

    private const val K_HOST = "send_host"
    private const val K_PORT = "port"
    private const val K_SID = "sid"
    private const val K_RATE = "sample_interval"
    private const val K_INJECT = "inject_interval"
    private const val K_USE_BT = "use_bt"
    private const val K_BT_MAC = "bt_mac"
    private const val K_AUTO_START = "auto_start"
    private const val K_AUTO_LAUNCH = "auto_launch"
    private const val K_AUTO_ROLE = "auto_role"
    private const val K_LAST_ROLE = "last_role"
    private const val K_TRACK_ENABLED = "track_enabled"
    private const val K_NMEA_ENABLED = "nmea_enabled"
    private const val K_NMEA_PORT = "nmea_port"
    private const val K_ORIENTATION = "orientation"
    private const val K_THEME = "theme"
    private const val K_KEEP_ALIVE = "keep_alive"
    private const val K_LINK = "link_kind"
    private const val K_INJECT_PROFILE = "inject_profile"
    private const val K_AUTO_RECONNECT = "auto_reconnect"
    private const val K_LAST_SENDER = "last_sender"
    private const val K_LAST_RECEIVER = "last_receiver"
    private const val K_ASKED_LOCATION = "asked_location"
    private const val K_ASKED_OVERLAY = "asked_overlay"
    private const val K_PREDICT_ENABLED = "predict_enabled"
    private const val K_BRIDGE_ENABLED = "bridge_enabled"
    private const val K_VERBOSE_UNTIL = "verbose_until"
    private const val K_RECENT_HOSTS = "recent_hosts"
    private const val K_LAUNCH_COUNT = "launch_count"

    /** App 冷启动计数（用于每 10 次启动提示一次赞赏支持作者） */
    fun bumpLaunchCount(ctx: Context): Int {
        val prefs = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val n = prefs.getInt(K_LAUNCH_COUNT, 0) + 1
        prefs.edit().putInt(K_LAUNCH_COUNT, n).apply()
        return n
    }

    fun loadLaunchCount(ctx: Context): Int =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(K_LAUNCH_COUNT, 0)

    /** 详细诊断日志截止时间戳（毫秒）；<= now 表示未开启 */
    fun setVerboseUntil(ctx: Context, untilMs: Long) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putLong(K_VERBOSE_UNTIL, untilMs)
            .apply()
    }

    fun verboseUntil(ctx: Context): Long =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getLong(K_VERBOSE_UNTIL, 0L)

    fun isVerbose(ctx: Context): Boolean = System.currentTimeMillis() < verboseUntil(ctx)

    /** 历史设备（最近成功连接过的对端 IP，最多 4 个，新的在前） */
    fun addRecentHost(ctx: Context, host: String) {
        val h = host.trim()
        if (h.isBlank()) return
        val list = loadRecentHosts(ctx).toMutableList()
        list.remove(h)
        list.add(0, h)
        while (list.size > 4) list.removeAt(list.size - 1)
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_RECENT_HOSTS, list.joinToString(","))
            .apply()
    }

    fun loadRecentHosts(ctx: Context): List<String> =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(K_RECENT_HOSTS, "")
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotBlank() }

    /** 有界预测（≤1.5s 线性外推 + 残差平滑），关闭后直接按帧注入 */
    fun savePredictEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_PREDICT_ENABLED, enabled)
            .apply()
    }

    fun loadPredictEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_PREDICT_ENABLED, true)

    /** 断链桥接（中断 5s 内保持最后位置并继续注入） */
    fun saveBridgeEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_BRIDGE_ENABLED, enabled)
            .apply()
    }

    fun loadBridgeEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_BRIDGE_ENABLED, true)

    /** 发送端记住上一次握手成功的接收端 IP，下次启动优先单播给它 */
    fun saveLastReceiver(ctx: Context, host: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_LAST_RECEIVER, host)
            .apply()
    }

    fun loadLastReceiver(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(K_LAST_RECEIVER, "") ?: ""

    /** 注入档案：auto / gps_only / standard / no_gnss / fused */
    fun saveInjectProfile(ctx: Context, key: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_INJECT_PROFILE, key)
            .apply()
    }

    fun loadInjectProfile(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(K_INJECT_PROFILE, "auto") ?: "auto"

    /** 接收端启动时自动连接上一次的发送端 */
    fun saveAutoReconnect(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_AUTO_RECONNECT, enabled)
            .apply()
    }

    fun loadAutoReconnect(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_AUTO_RECONNECT, true)

    /** 上一次成功握手过的发送端 IP，auto_reconnect 打开时优先单播给它 */
    fun saveLastSender(ctx: Context, host: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_LAST_SENDER, host)
            .apply()
    }

    fun loadLastSender(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(K_LAST_SENDER, "") ?: ""

    /** 是否已经在首次启动时主动申请过定位权限（避免每次进应用都弹） */
    fun setLocationAsked(ctx: Context, asked: Boolean = true) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ASKED_LOCATION, asked)
            .apply()
    }

    fun wasLocationAsked(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_ASKED_LOCATION, false)

    /** 是否已经在首次启动引导过悬浮窗权限（避免每次启动都打断用户） */
    fun setOverlayAsked(ctx: Context, asked: Boolean = true) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ASKED_OVERLAY, asked)
            .apply()
    }

    fun wasOverlayAsked(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_ASKED_OVERLAY, false)

    /** NMEA over TCP 输出 */
    fun saveNmea(ctx: Context, enabled: Boolean, port: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_NMEA_ENABLED, enabled)
            .putInt(K_NMEA_PORT, port)
            .apply()
    }

    fun loadNmeaEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_NMEA_ENABLED, false)

    fun loadNmeaPort(ctx: Context): Int =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getInt(K_NMEA_PORT, Protocol.DEFAULT_NMEA_PORT)

    /** 开机自启：下次开机按上次角色自动拉起服务 */
    fun saveAutoStart(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_AUTO_START, enabled)
            .apply()
    }

    fun loadAutoStart(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_AUTO_START, false)

    /** 启动 App 后自动运行（独立于开机自启） */
    fun saveAutoLaunch(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_AUTO_LAUNCH, enabled)
            .apply()
    }

    fun loadAutoLaunch(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_AUTO_LAUNCH, false)

    /** 自动运行角色：receiver=自动开始接收，sender=自动开始发送（开机自启与启动后自动运行共用） */
    fun saveAutoRole(ctx: Context, role: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_AUTO_ROLE, if (role == "sender") "sender" else "receiver")
            .apply()
    }

    fun loadAutoRole(ctx: Context): String {
        val sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = sp.getString(K_AUTO_ROLE, "") ?: ""
        if (v == "receiver" || v == "sender") return v
        // 旧版本没有显式设置：按上次使用的角色兜底，再退回接收
        return when (sp.getString(K_LAST_ROLE, "")) {
            "SENDER" -> "sender"
            "RECEIVER" -> "receiver"
            else -> "receiver"
        }
    }

    /** 最近一次运行的角色，供开机自启使用 */
    fun saveLastRole(ctx: Context, role: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_LAST_ROLE, role)
            .apply()
    }

    fun loadLastRole(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(K_LAST_ROLE, "") ?: ""

    /** 收到定位帧时是否自动落盘为轨迹 */
    fun saveTrackEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_TRACK_ENABLED, enabled)
            .apply()
    }

    fun loadTrackEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_TRACK_ENABLED, false)

    /** 传输方式 */
    fun saveUseBt(ctx: Context, useBt: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_USE_BT, useBt)
            .apply()
    }

    fun loadUseBt(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_USE_BT, false)

    /**
     * 接收端的链路类型：udp / rfcomm / ble。
     *
     * 从 1.3.8 起取代单一的 useBt 开关：RFCOMM 只能在 Android 之间用，
     * BLE 才能让 iPhone 连进来，两者必须区分。旧配置没有这个键时按 useBt 推断。
     */
    fun saveLink(ctx: Context, kind: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_LINK, kind)
            .apply()
    }

    fun loadLink(ctx: Context): String {
        val sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return sp.getString(K_LINK, "").orEmpty().ifBlank {
            if (sp.getBoolean(K_USE_BT, false)) "rfcomm" else "udp"
        }
    }

    /**
     * 后台保活：开启后应用退到后台时用悬浮窗 + 常驻通知维持进程优先级。
     * 默认关闭，保持原有行为。
     */
    fun saveKeepAlive(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_KEEP_ALIVE, enabled)
            .apply()
    }

    fun loadKeepAlive(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(K_KEEP_ALIVE, false)

    /** 屏幕方向：auto 跟随系统，landscape / portrait 强制指定，车机常需要手动锁横屏 */
    fun saveOrientation(ctx: Context, value: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_ORIENTATION, value)
            .apply()
    }

    fun loadOrientation(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(K_ORIENTATION, "auto") ?: "auto"

    /** 主题：system 跟随系统，light / dark 强制指定 */
    fun saveTheme(ctx: Context, value: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_THEME, value)
            .apply()
    }

    fun loadTheme(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(K_THEME, "system") ?: "system"

    fun saveBtMac(ctx: Context, mac: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_BT_MAC, mac)
            .apply()
    }

    fun loadBtMac(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_BT_MAC, "") ?: ""

    data class SendConfig(
        val host: String,
        val port: Int,
        val sid: String,
        val intervalMs: Int
    )

    fun saveSend(ctx: Context, host: String, port: Int, sid: String, intervalMs: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_HOST, host)
            .putInt(K_PORT, port)
            .putString(K_SID, sid)
            .putInt(K_RATE, intervalMs)
            .apply()
    }

    fun saveInterval(ctx: Context, intervalMs: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(K_RATE, intervalMs)
            .apply()
    }

    fun saveInject(ctx: Context, intervalMs: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(K_INJECT, intervalMs)
            .apply()
    }

    fun loadInject(ctx: Context): Int =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getInt(K_INJECT, Protocol.DEFAULT_INJECT_MS)

    fun loadSend(ctx: Context): SendConfig {
        val sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return SendConfig(
            host = sp.getString(K_HOST, "") ?: "",
            port = sp.getInt(K_PORT, Protocol.DEFAULT_PORT),
            sid = sp.getString(K_SID, "8888") ?: "8888",
            intervalMs = sp.getInt(K_RATE, Protocol.DEFAULT_INTERVAL_MS)
        )
    }

    fun saveReceive(ctx: Context, port: Int, sid: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(K_PORT, port)
            .putString(K_SID, sid)
            .apply()
    }

    private const val K_SHIZUKU_ENABLED = "shizuku_enabled"
    private const val K_SHIZUKU_BOOST = "shizuku_boost"
    private const val K_SHIZUKU_FUSED_OFF = "shizuku_fused_off"
    private const val K_SHIZUKU_FALLBACK = "shizuku_shell_fallback"
    private const val K_SHIZUKU_SCANS_SAVED = "shizuku_scans_saved"
    private const val K_SHIZUKU_WIFI_PREV = "shizuku_wifi_prev"
    private const val K_SHIZUKU_BLE_PREV = "shizuku_ble_prev"

    fun saveShizukuEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(K_SHIZUKU_ENABLED, on).apply()
    fun loadShizukuEnabled(ctx: Context): Boolean = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_SHIZUKU_ENABLED, false)

    fun saveShizukuBoost(ctx: Context, on: Boolean) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(K_SHIZUKU_BOOST, on).apply()
    fun loadShizukuBoost(ctx: Context): Boolean = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_SHIZUKU_BOOST, false)

    fun saveShizukuFusedOff(ctx: Context, on: Boolean) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(K_SHIZUKU_FUSED_OFF, on).apply()
    fun loadShizukuFusedOff(ctx: Context): Boolean = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_SHIZUKU_FUSED_OFF, false)

    fun saveShizukuFallback(ctx: Context, on: Boolean) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(K_SHIZUKU_FALLBACK, on).apply()
    fun loadShizukuFallback(ctx: Context): Boolean = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_SHIZUKU_FALLBACK, false)

    fun saveShizukuScanBackup(ctx: Context, wifi: String, ble: String, saved: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_SHIZUKU_WIFI_PREV, wifi)
            .putString(K_SHIZUKU_BLE_PREV, ble)
            .putBoolean(K_SHIZUKU_SCANS_SAVED, saved)
            .apply()
    }
    fun loadShizukuScansSaved(ctx: Context): Boolean = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_SHIZUKU_SCANS_SAVED, false)
    fun loadShizukuWifiScanBackup(ctx: Context): String = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_SHIZUKU_WIFI_PREV, "") ?: ""
    fun loadShizukuBleScanBackup(ctx: Context): String = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_SHIZUKU_BLE_PREV, "") ?: ""

    // ---- Root 注入（接收端）----
    private const val K_ROOT_ENABLED = "root_enabled"
    private const val K_ROOT_FUSED_OFF = "root_fused_off"
    private const val K_ONBOARD_DONE = "onboard_done"
    private const val K_PAGE_HINT = "page_hint_"

    /** 首次启动 3 步向导是否已完成（完成或跳过都置位，不再打扰） */
    fun onboardDone(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_ONBOARD_DONE, false)

    fun setOnboardDone(ctx: Context, done: Boolean = true) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ONBOARD_DONE, done)
            .apply()
    }

    /** 各页签首次进入的一次性气泡提示是否已看过 */
    fun pageHintSeen(ctx: Context, key: String): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_PAGE_HINT + key, false)

    fun markPageHintSeen(ctx: Context, key: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(K_PAGE_HINT + key, true)
            .apply()
    }

    fun saveRootEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(K_ROOT_ENABLED, on).apply()
    fun loadRootEnabled(ctx: Context): Boolean = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_ROOT_ENABLED, false)

    fun saveRootFusedOff(ctx: Context, on: Boolean) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(K_ROOT_FUSED_OFF, on).apply()
    /** 默认开启：Root 注入时屏蔽网络/融合定位，避免设备自带 GPS 之外的真实定位把蓝点拉回 */
    fun loadRootFusedOff(ctx: Context): Boolean = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(K_ROOT_FUSED_OFF, true)
}
