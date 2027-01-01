package top.wxip.gpslink

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import top.wxip.gpslink.ui.CompassView
import top.wxip.gpslink.ui.SatelliteBarsView
import top.wxip.gpslink.ui.SatelliteSkyView
import top.wxip.gpslink.ui.SpeedGaugeView
import top.wxip.gpslink.ui.UiFx
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import top.wxip.gpslink.core.*
import top.wxip.gpslink.mock.InjectionProfile
import top.wxip.gpslink.mock.InjectionProfiles
import top.wxip.gpslink.mock.MockLocationEngine
import top.wxip.gpslink.mock.RootHelper
import top.wxip.gpslink.mock.RootOps
import top.wxip.gpslink.mock.ShizukuHelper
import top.wxip.gpslink.mock.ShizukuOps
import top.wxip.gpslink.service.ReceiveService
import top.wxip.gpslink.service.SendService
import top.wxip.gpslink.service.UpdateCheckReceiver
import top.wxip.gpslink.transport.BleServer
import top.wxip.gpslink.ui.OverlayHud
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Local-only presentation host. Location and transport remain in foreground services. */
class MainActivity : AppCompatActivity(), LinkBus.Observer {
    private val engine by lazy { MockLocationEngine(this) }
    private val rateProbe by lazy { RateProbe(this) }
    private val satMonitor by lazy { SatelliteMonitor(this) { localSats = it; publishSatellites() } }
    private var localSats: List<SatInfo> = emptyList()
    private var remoteSats: List<SatInfo> = emptyList()
    private var remoteFrom = ""
    private var remoteAt = 0L
    private var ready = false
    private var resumed = false
    /** Root 授权检测/申请是否进行中（避免重复弹 root 管理器授权窗） */
    private var rootBusy = false
    private var useBt = false
    private var btMac = ""
    /** 后台保活开关，进后台时据此决定是否挂悬浮窗 */
    private var keepAlive = false
    private var pendingAction: (() -> Unit)? = null
    private val logLines = ArrayDeque<String>()

    /** 运行日志展开状态：false = 折叠（只显示最新几条），true = 展开（显示缓冲区内全部日志） */
    private var logExpanded = false
    private val remoteExpiry = Runnable { publishSatellites() }

    // 自更新：保留最新安装包的文件名与已落盘 APK，供前端按需触发
    private var lastApkName = ""
    private var lastApkSize = 0L
    private val updatePrefs by lazy { getSharedPreferences("update", Context.MODE_PRIVATE) }
    private val currentVersion: String by lazy {
        try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.2.6" }
        catch (_: Throwable) { "1.2.6" }
    }
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        firstLaunchRequestInFlight = false
        val btDenied = result.filter { (perm, granted) ->
            !granted && perm.startsWith("android.permission.BLUETOOTH")
        }.keys
        if (hasLocationPermission()) {
            if (resumed) satMonitor.start()
            val action = pendingAction
            pendingAction = null
            if (btDenied.isEmpty() && btPermissionsGranted()) {
                action?.invoke()
            } else {
                // 蓝牙权限被拒时不能把用户刚才的点击静默吞掉：明确弹窗引导去设置开启
                showBtPermissionDialog()
            }
            publishChecks()
        } else {
            // 未授权不能让界面卡住或崩溃：只提示并显示引导条，用户仍可浏览所有页面
            pendingAction = null
            if (locationPermanentlyDenied()) {
                toast("定位权限已被系统禁止弹窗，请在应用设置中开启")
            } else {
                toast("未授予定位权限：可正常浏览界面，但无法共享或接收定位")
            }
            publishChecks()
            renderPermissionBanner()
            if (btDenied.isNotEmpty()) showBtPermissionDialog()
        }
        // 运行时权限结果回来后，若悬浮窗权限未授予，继续引导用户去开启悬浮窗
        maybePromptOverlayPermission()
    }

    /** 当前配置的蓝牙链路所需权限（Android 12+ 的 CONNECT / SCAN / ADVERTISE）是否都已授予 */
    private fun btPermissionsGranted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val link = currentLink()
        val saved = Prefs.loadLink(this)
        val need = ArrayList<String>()
        if (link != "udp" || saved != "udp") {
            need.add(Manifest.permission.BLUETOOTH_CONNECT)
            need.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (link == "ble" || saved == "ble") need.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        return need.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    /** 蓝牙权限被拒后的引导：说明用途并提供应用设置入口 */
    private fun showBtPermissionDialog() {
        if (isFinishing || isDestroyed) return
        try {
            AlertDialog.Builder(this)
                .setTitle("需要蓝牙权限")
                .setMessage("蓝牙配对与蓝牙收发需要「附近设备」权限。若系统已不再弹授权框，请在应用设置 → 权限里手动开启「附近设备」。")
                .setPositiveButton("去设置") { _, _ -> openAppSettings() }
                .setNegativeButton("取消", null)
                .show()
        } catch (t: Throwable) {
            Log.w(TAG, "bt permission dialog failed", t)
            toast("蓝牙连接需要附近设备权限，请在应用设置中开启")
        }
    }

    /** 接收端缺少模拟位置授权时的引导：说明原因 + 一键跳开发者选项里的模拟位置设置 */
    private fun showMockRequiredDialog() {
        if (isFinishing || isDestroyed) return
        val steps = engine.describe().steps.ifBlank {
            "请在开发者选项 → 选择模拟位置信息应用 → 选择本应用。"
        }
        try {
            AlertDialog.Builder(this)
                .setTitle("还需要「模拟位置」授权")
                .setMessage("接收端需要先把自己设为模拟位置信息应用，才能把收到的定位写入系统。\n\n$steps")
                .setPositiveButton("去设置") { _, _ ->
                    if (!engine.openMockSettings()) {
                        toast("本机没有可用的设置页，请用「授权」页的命令行授权")
                    }
                }
                .setNegativeButton("稍后", null)
                .show()
        } catch (t: Throwable) {
            Log.w(TAG, "mock required dialog failed", t)
            toast("请在「授权」页完成模拟位置授权")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 主题必须在 super.onCreate 之前定下来：这里设定后，Resources 会直接按
        // values-night 加载，不需要先画一遍再重建
        delegate.localNightMode = nightModeOf(Prefs.loadTheme(this))
        super.onCreate(savedInstanceState)
        useBt = Prefs.loadUseBt(this)
        keepAlive = Prefs.loadKeepAlive(this)
        btMac = Prefs.loadBtMac(this)
        // 原生界面：布局由 res/layout 提供，所有状态通过 render() 直接写控件
        applyOrientation(Prefs.loadOrientation(this))
        setContentView(R.layout.activity_main)
        uiRole = savedInstanceState?.getString(KEY_ROLE) ?: restoreLastRole()
        bindUi()
        buildProfileList()
        // 初始角色单选不触发切换监听（避免冷启动服务仍在跑时误弹「请先停止接收」提示）
        uiBinding = true
        try {
            findViewById<RadioGroup>(R.id.role).check(
                if (uiRole == "receiver") R.id.role_receive else R.id.role_send
            )
        } finally {
            uiBinding = false
        }
        ready = true
        LinkBus.add(this)
        // 原生界面没有 ready 握手，这里主动推一次首屏数据
        publishConfig()
        publishChecks()
        publishTracks()
        publishBtLabel()
        onStatus(LinkBus.status)
        publishSatellites()
        emitLog()
        // Shizuku 的 binder 就绪/授权结果都是跨进程异步回调，注册一次即可覆盖整个页面生命周期
        ShizukuHelper.startObserving { uiHandler.post { refreshShizukuUi() } }
        // 本地卫星镜像随界面打开就启动：LSPosed 模块一加载（哪怕只注入 GNSS Link 自身）即可接入，
        // Root 卡片能立刻显示模块状态正常 / 主按钮识别 Root + 模块注入
        startSatMirror()
        // 旋转会重建 Activity，页签要回到用户原来那一页
        showPage(savedInstanceState?.getString(KEY_PAGE) ?: uiPage)
        // 首次打开主动申请定位权限；拒绝了也能正常浏览界面，只显示引导条
        maybeRequestLocationOnFirstLaunch()
        // 首次启动 3 步向导：选角色 → 按角色串联必做授权 → 选连接方式（完成或跳过后不再出现）
        if (savedInstanceState == null && !Prefs.onboardDone(this)) maybeShowOnboarding()
        // 自更新：每次启动自动检测（后台线程）+ 登记后台每小时定时检查（发现新版本发系统通知）
        UpdateCheckReceiver.schedule(this)
        val openUpdate = intent?.getBooleanExtra(UpdateCheckReceiver.EXTRA_OPEN_UPDATE, false) == true
        if (openUpdate) intent?.removeExtra(UpdateCheckReceiver.EXTRA_OPEN_UPDATE)
        if (savedInstanceState == null) {
            uiHandler.postDelayed({
                if (!isFinishing && !isDestroyed) checkUpdate(auto = true)
            }, if (openUpdate) 600L else 1200L)
        }
        // 启动 App 后自动运行（独立开关）：只冷启动触发一次，等界面配置加载完再启动
        if (savedInstanceState == null && Prefs.loadAutoLaunch(this)) {
            uiHandler.postDelayed({ if (!isFinishing && !isDestroyed) maybeAutoStartOnLaunch() }, 800L)
        }
        // 每 5 次冷启动弹出一次作者赞赏码（用户可跳过；只在真正冷启动时计数，主题切换 recreate 不重复计）
        if (savedInstanceState == null) {
            val launches = Prefs.bumpLaunchCount(this)
            if (launches > 0 && launches % SPONSOR_EVERY == 0) {
                uiHandler.postDelayed({ if (!isFinishing && !isDestroyed) showSponsorDialog() }, 800L)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PAGE, uiPage)
        outState.putString(KEY_ROLE, uiRole)
    }

    /** 点击「发现新版本」系统通知回到界面：自动检查并弹更新对话框 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(UpdateCheckReceiver.EXTRA_OPEN_UPDATE, false)) {
            intent.removeExtra(UpdateCheckReceiver.EXTRA_OPEN_UPDATE)
            uiHandler.postDelayed({
                if (!isFinishing && !isDestroyed) checkUpdate(auto = true)
            }, 500L)
        }
    }

    // ---------------------------------------------------------------- 原生界面

    private var uiRole = "sender"
    private var uiPage = "link"
    private var uiBinding = false
    private var lastSatList: List<SatInfo> = emptyList()
    private val uiHandler = Handler(Looper.getMainLooper())
    private var uiFirstTrack = ""
    private val uiTrackPaths = ArrayList<String>()

    /** 预设区上一次渲染时的状态指纹，用来跳过 10Hz 状态流里的重复刷新 */
    private var presetSig = ""

    /** 本机自测（发→127.0.0.1→本机接收端）是否由这个按钮拉起 */
    private var localLoopRunning = false

    /** 诊断报告缓存：复制 / 分享时直接复用最近一次体检结果 */
    private var lastDiagReport: DeviceDiagnostics.Report? = null
    private var lastDiagText = ""
    private var diagRunning = false

    /** 注入档案列表上次渲染的状态指纹，避免 10Hz 状态流里重复刷控件 */
    private var profileSig = ""

    /** 上次发送端文案指纹，避免状态流里反复 setText */
    private var lastSenderShown = ""

    /** 本机局域网地址列表上次渲染的指纹（地址变化才重建行） */
    private var lanSig = ""

    /** 开始前检查卡片：null=自动（三项全完成即折叠），true/false=用户手动折叠/展开 */
    private var stepUserCollapsed: Boolean? = null
    private var lastStepAllOk = false

    /** 关于页版本号连点计数（连点 7 次打开开发者选项） */
    private var versionTapCount = 0
    private var versionTapFirstAt = 0L

    /** 详细诊断日志到点自动关闭 */
    private var verboseScheduled = false
    private val verboseExpire = Runnable {
        verboseScheduled = false
        if (isFinishing || isDestroyed) return@Runnable
        if (!Prefs.isVerbose(this)) {
            LinkBus.log("详细诊断已达时限，已自动关闭")
            uiBinding = true
            try {
                setSwitch(R.id.diag_log_toggle, false)
            } finally {
                uiBinding = false
            }
        }
        renderVerboseUi()
    }

    /** 赞赏码面板是否展开 */
    private var rewardOpen = false

    // ---- 蓝牙搜索与配对（经典蓝牙 RFCOMM 选择设备用） ----
    private data class BtItem(var mac: String, var name: String, var rssi: Int, var bonded: Boolean)
    private val btFound = LinkedHashMap<String, BtItem>()
    private val btOrder = ArrayList<String>()
    private var btAdapter: BluetoothAdapter? = null
    private var btReceiver: BroadcastReceiver? = null
    private var btDialog: AlertDialog? = null
    private var btLabels: ArrayAdapter<String>? = null
    private var btPendingBond = ""
    private var btScanning = false

    /** 界面事件入口：按钮、开关、扫码回调都落到这里，直接在主线程执行业务动作 */
    private fun act(action: String, data: JSONObject = JSONObject()) {
        if (isFinishing || isDestroyed) return
        try {
            when (action) {
                "start" -> if (!LinkBus.status.running) {
                    configure(data)
                    withPermission { start(data.optString("role")) }
                }
                "stop" -> {
                    SendService.stop(this)
                    ReceiveService.stop(this)
                    stopLocalLoopServices()
                    LinkBus.reset()
                }
                "local-loop" -> if (localLoopRunning) act("stop") else startLocalLoop()
                "keepalive" -> setKeepAlive(data.optBoolean("enabled"))
                "overlay-permission" -> requestOverlayPermission()
                "mock" -> if (!engine.openMockSettings())
                    toast("本机没有可用的设置页，请用「命令行授权」里的 adb 命令授权")
                "battery" -> requestIgnoreBattery()
                "background" -> openAppSettings()
                "permissions" -> withPermission { publishChecks() }
                "recheck" -> publishChecks()
                "pick-bt" -> withPermission { startBtScan() }
                "shizuku-refresh" -> {
                    refreshShizukuUi()
                    publishChecks()
                    toast("已重新检测 Shizuku 状态")
                }
                "shizuku-enabled" -> setShizukuEnabled(data.optBoolean("enabled"))
                "shizuku-boost" -> setShizukuBoost(data.optBoolean("enabled"))
                "shizuku-fused" -> setShizukuFusedOff(data.optBoolean("enabled"))
                "shizuku-fallback" -> setShizukuFallback(data.optBoolean("enabled"))
                "root-enabled" -> setRootEnabled(data.optBoolean("enabled"))
                "root-fused" -> setRootFusedOff(data.optBoolean("enabled"))
                "copy-coord" -> copyCoord()
                "open-map" -> openInMap()
                "probe" -> runProbe()
                "theme" -> applyThemeMode(data.optString("value", "system"))
                "autostart" -> {
                    val on = data.optBoolean("enabled")
                    Prefs.saveAutoStart(this, on)
                    val roleTxt = autoRoleText()
                    LinkBus.log(if (on) "已开启开机自启：设备开机后自动开始$roleTxt" else "已关闭开机自启")
                    renderAutoRunHint()
                    publishConfig()
                }
                "autolaunch" -> {
                    val on = data.optBoolean("enabled")
                    Prefs.saveAutoLaunch(this, on)
                    val roleTxt = autoRoleText()
                    LinkBus.log(if (on) "已开启启动后自动运行：打开 App 后自动开始$roleTxt" else "已关闭启动后自动运行")
                    renderAutoRunHint()
                    publishConfig()
                }
                "auto-role" -> {
                    val role = if (data.optString("value") == "sender") "sender" else "receiver"
                    Prefs.saveAutoRole(this, role)
                    val roleTxt = if (role == "receiver") "接收" else "发送"
                    LinkBus.log("自动运行角色已设为：自动开始$roleTxt（开机自启 / 启动 App 后自动运行共用）")
                    toast("自动运行角色：自动开始$roleTxt")
                    renderAutoRunHint()
                    publishConfig()
                }
                "copy" -> copyText(data.optString("text"))
                "track-toggle" -> toggleTrack(data.optBoolean("enabled"))
                "tracks" -> publishTracks()
                "track-play" -> playTrack(data.optString("path"))
                "track-delete" -> deleteTrack(data.optString("path"), data.optBoolean("silent"))
                "inject-fixed" -> injectFixed(data.optString("key"))
                "scan" -> startScan()
                "scan-result" -> handleScanResult(data.optString("raw"))
                "nmea" -> configureNmea(data.optBoolean("enabled"), data.optInt("port"))
                "orientation" -> {
                    val value = data.optString("value", "auto")
                    Prefs.saveOrientation(this, value)
                    applyOrientation(value)
                    publishConfig()
                }
                // 自更新
                "check-update" -> checkUpdate()
                "download-update" -> downloadUpdate()
                "skip-version" -> skipVersion(data.optString("tag"))
                "fetch-log" -> fetchUpdateLog()
                "open-url" -> openExternalUrl(data.optString("url"))
                // 自动重连上次发送端
                "auto-reconnect" -> {
                    val on = data.optBoolean("enabled")
                    Prefs.saveAutoReconnect(this, on)
                    LinkBus.log(if (on) "已开启自动重连上次发送端" else "已关闭自动重连上次发送端")
                    lastSenderShown = ""
                    renderAutoReconnect(true)
                    publishConfig()
                }
                "clear-last-sender" -> {
                    Prefs.saveLastSender(this, "")
                    LinkBus.log("已清除上次发送端记录")
                    lastSenderShown = ""
                    renderAutoReconnect(true)
                }
                // 注入档案
                "profile" -> selectProfile(data.optString("key", "auto"))
                // 高级参数
                "predict" -> {
                    val on = data.optBoolean("enabled", true)
                    Prefs.savePredictEnabled(this, on)
                    LinkBus.log(if (on) "已开启有界预测（重新开始接收后生效）" else "已关闭有界预测，按收到的帧直接注入（重新开始接收后生效）")
                    toast(if (on) "已开启有界预测" else "已关闭有界预测")
                }
                "bridge" -> {
                    val on = data.optBoolean("enabled", true)
                    Prefs.saveBridgeEnabled(this, on)
                    LinkBus.log(if (on) "已开启断链桥接：中断 5 秒内保持最后位置（重新开始接收后生效）" else "已关闭断链桥接（重新开始接收后生效）")
                    toast(if (on) "已开启断链桥接" else "已关闭断链桥接")
                }
                "restore-location" -> restoreLocation()
                // 悬浮窗快捷开关：已开启则关闭保活，未开启则打开保活（没权限时自动去授权页）
                "overlay-quick" -> {
                    val on = !keepAlive
                    setKeepAlive(on)
                    toast(if (on) "已开启后台悬浮窗保活" else "已关闭后台悬浮窗保活")
                }
                // 随机 6 位配对码（对齐竞品的 6 位配对码习惯，原有房间码仍兼容）
                "gen-sid" -> generateSid()
                // 详细诊断日志（限时 15 分钟）
                "verbose-log" -> setVerboseLog(data.optBoolean("enabled"))
                // 连接页 · 连接信息与日志
                "copy-pair" -> copyPairInfo()
                "clear-log" -> {
                    logLines.clear()
                    emitLog()
                    toast("已清除日志")
                }
                // 设备体检
                "diag-run" -> runDiagnostics()
                "diag-copy" -> if (lastDiagText.isBlank()) toast("请先点击「开始体检」") else copyText(lastDiagText)
                "diag-share" -> shareDiagReport()
            }
        } catch (e: Exception) {
            toast("操作未完成：${e.message}")
        }
    }

    private fun bindUi() {
        // Android 4.4 单行 ellipsize 窄宽越界闪退防护（每次布局加载/横竖屏重排都会走这里）
        UiFx.protectKitKatFromEllipsize(findViewById(android.R.id.content))
        // 底部导航
        mapOf(
            "link" to R.id.dock_link,
            "sat" to R.id.dock_sat,
            "access" to R.id.dock_access,
            "settings" to R.id.dock_settings,
            "about" to R.id.dock_about
        ).forEach { (key, id) ->
            val dock = findViewById<LinearLayout>(id)
            dock.setOnClickListener { showPage(key) }
            UiFx.attachPress(dock)
        }

        // 连接页
        findViewById<RadioGroup>(R.id.role).setOnCheckedChangeListener { _, id ->
            if (uiBinding) return@setOnCheckedChangeListener
            val target = if (id == R.id.role_receive) "receiver" else "sender"
            val s = LinkBus.status
            if (s.running) {
                // 发送/接收运行中禁止切换角色：恢复为实际在跑的角色并明确提示先停止
                val actual = if (s.role == Role.RECEIVER) "receiver" else "sender"
                val actualId = if (actual == "receiver") R.id.role_receive else R.id.role_send
                uiBinding = true
                try {
                    findViewById<RadioGroup>(R.id.role).check(actualId)
                } finally {
                    uiBinding = false
                }
                toast(
                    if (actual == "receiver") "正在接收定位，请先停止接收再切换为共享定位"
                    else "正在共享定位，请先停止共享再切换为接收定位"
                )
                return@setOnCheckedChangeListener
            }
            uiRole = target
            // 记住上次选择：重启 App 后自动恢复「接收定位 / 共享定位」，不再强制回到发送端
            Prefs.saveLastRole(this, if (target == "receiver") Role.RECEIVER.name else Role.SENDER.name)
            refreshRoleUi()
        }
        // start 的点击行为由 renderRunState 统一接管（未运行时启动、运行中则停止）
        renderRunState(LinkBus.status.running, LinkBus.status.role.name)
        findViewById<Button>(R.id.stop).setOnClickListener { act("stop") }
        // 本机自测：同一个按钮既启动也停止，文案跟着状态走
        findViewById<Button>(R.id.local_loop).apply {
            text = if (localLoopRunning) "停止自测" else "本机自测"
            setOnClickListener { act("local-loop") }
        }
        findViewById<Button>(R.id.btn_scan).setOnClickListener { startScan() }

        // 授权页
        findViewById<Button>(R.id.btn_permissions).setOnClickListener { act("permissions") }
        findViewById<Button>(R.id.btn_mock).setOnClickListener { act("mock") }
        findViewById<Button>(R.id.btn_background).setOnClickListener { act("background") }
        findViewById<Button>(R.id.btn_battery).setOnClickListener { act("battery") }
        findViewById<Button>(R.id.btn_recheck).setOnClickListener { act("recheck") }
        findViewById<Button>(R.id.btn_shizuku).setOnClickListener { onShizukuClick() }
        findViewById<Button>(R.id.btn_copy_adb).setOnClickListener {
            act("copy", JSONObject().put("text", findViewById<TextView>(R.id.adb_cmd).text.toString()))
        }
        buildPresetList()

        // 设置页
        findViewById<RadioGroup>(R.id.mode).setOnCheckedChangeListener { _, id ->
            if (uiBinding) return@setOnCheckedChangeListener
            val link = when (id) {
                R.id.mode_bt -> "rfcomm"
                R.id.mode_ble -> "ble"
                else -> "udp"
            }
            // 选完传输方式立即保存，重启后保持（原来只在点「开始」时才写盘）
            Prefs.saveLink(this, link)
            useBt = link != "udp"
            Prefs.saveUseBt(this, useBt)
            applyModeUi(link)
        }
        // 发送采样频率：改动即持久化（原来只在点「开始」时才写盘，直接重启会回到默认 1Hz）
        findViewById<RadioGroup>(R.id.sample).setOnCheckedChangeListener { _, id ->
            if (uiBinding) return@setOnCheckedChangeListener
            val ms = when (id) {
                R.id.sample_500 -> 500
                R.id.sample_200 -> 200
                R.id.sample_100 -> 100
                else -> 1000
            }
            Prefs.saveInterval(this, ms)
            if (LinkBus.status.running && LinkBus.status.role == Role.SENDER) {
                SendService.setInterval(this, ms)
            }
        }
        // 接收注入频率：同样改动即持久化，运行中立即生效
        findViewById<RadioGroup>(R.id.inject).setOnCheckedChangeListener { _, id ->
            if (uiBinding) return@setOnCheckedChangeListener
            val ms = when (id) {
                R.id.inject_1000 -> 1000
                R.id.inject_200 -> 200
                else -> 100
            }
            Prefs.saveInject(this, ms)
            if (LinkBus.status.running && LinkBus.status.role == Role.RECEIVER) {
                ReceiveService.setInjectInterval(this, ms)
            }
        }
        findViewById<Button>(R.id.btn_pick_bt).setOnClickListener { act("pick-bt") }
        findViewById<Button>(R.id.btn_track_play).setOnClickListener {
            if (uiFirstTrack.isBlank()) toast("暂无可回放的轨迹")
            else act("track-play", JSONObject().put("path", uiFirstTrack))
        }
        findViewById<Button>(R.id.btn_track_delete).setOnClickListener { confirmDeleteTracks() }

        // 设置页 · 界面
        findViewById<RadioGroup>(R.id.orientation).setOnCheckedChangeListener { _, id ->
            if (uiBinding) return@setOnCheckedChangeListener
            act("orientation", JSONObject().put("value", orientationValueOf(id)))
        }
        findViewById<RadioGroup>(R.id.theme).setOnCheckedChangeListener { _, id ->
            if (uiBinding) return@setOnCheckedChangeListener
            act("theme", JSONObject().put("value", themeValueOf(id)))
        }
        findViewById<Button>(R.id.btn_probe).setOnClickListener { act("probe") }
        findViewById<SwitchCompat>(R.id.keepalive).setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("keepalive", JSONObject().put("enabled", on))
        }
        findViewById<Button>(R.id.btn_overlay).setOnClickListener { act("overlay-permission") }
        findViewById<SwitchCompat>(R.id.autostart).setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("autostart", JSONObject().put("enabled", on))
        }
        findViewById<SwitchCompat>(R.id.autolaunch)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("autolaunch", JSONObject().put("enabled", on))
        }
        findViewById<RadioGroup>(R.id.auto_role)?.setOnCheckedChangeListener { _, id ->
            if (!uiBinding) act(
                "auto-role",
                JSONObject().put("value", if (id == R.id.auto_role_send) "sender" else "receiver")
            )
        }
        findViewById<SwitchCompat>(R.id.track_toggle).setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("track-toggle", JSONObject().put("enabled", on))
        }
        findViewById<SwitchCompat>(R.id.nmea).setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act(
                "nmea",
                JSONObject().put("enabled", on)
                    .put("port", findViewById<EditText>(R.id.nmea_port).text.toString().toIntOrNull() ?: 10110)
            )
        }

        // 关于页
        findViewById<Button>(R.id.btn_check_update).setOnClickListener { v ->
            val btn = v as Button
            if (!btn.isEnabled) return@setOnClickListener
            btn.isEnabled = false
            btn.text = "检查中…"
            act("check-update")
        }
        findViewById<Button>(R.id.btn_view_log).setOnClickListener { act("fetch-log") }
        findViewById<Button>(R.id.btn_github).setOnClickListener {
            act("open-url", JSONObject().put("url", "https://github.com/zhaokelei/gnss-link"))
        }
        findViewById<Button>(R.id.btn_home).setOnClickListener {
            act("open-url", JSONObject().put("url", "https://www.iqiq.cn"))
        }

        // 连接页 · 权限引导条与「开始前检查」步骤
        findViewById<Button>(R.id.perm_banner_btn)?.setOnClickListener { onPermissionBannerClick() }
        findViewById<Button>(R.id.step_perm_btn)?.setOnClickListener { onPermissionBannerClick() }
        findViewById<Button>(R.id.step_mock_btn)?.setOnClickListener { act("mock") }
        findViewById<Button>(R.id.step_keep_btn)?.setOnClickListener { onKeepAliveStepClick() }
        findViewById<Button>(R.id.btn_step_fix)?.setOnClickListener { runStepFix() }
        findViewById<LinearLayout>(R.id.step_header)?.setOnClickListener { toggleStepCard() }
        findViewById<LinearLayout>(R.id.step_header)?.let { UiFx.attachPress(it) }

        // 设置页 · 自动重连 / 注入档案 / 设备诊断
        findViewById<SwitchCompat>(R.id.auto_reconnect)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("auto-reconnect", JSONObject().put("enabled", on))
        }
        findViewById<Button>(R.id.btn_clear_last_sender)?.setOnClickListener { act("clear-last-sender") }
        findViewById<Button>(R.id.btn_diag_run)?.setOnClickListener { act("diag-run") }
        findViewById<Button>(R.id.btn_deep_test)?.setOnClickListener {
            try {
                startActivity(Intent(this, DeepTestActivity::class.java))
            } catch (t: Throwable) {
                toast("无法打开深度检测页：${t.message}")
            }
        }
        findViewById<Button>(R.id.btn_diag_copy)?.setOnClickListener { act("diag-copy") }
        findViewById<Button>(R.id.btn_diag_share)?.setOnClickListener { act("diag-share") }
        // 诊断报告可能很长（超过 maxHeight），必须挂滚动方法才能上下翻看
        findViewById<TextView>(R.id.diag_detail)?.movementMethod = ScrollingMovementMethod.getInstance()

        // 连接页 · 本机局域网地址刷新
        findViewById<Button>(R.id.btn_lan_refresh)?.setOnClickListener { renderLanAddrs(true) }

        // 卫星页 · 复制当前坐标；连接页坐标瓦片点一下也能复制
        findViewById<Button>(R.id.btn_copy_coord)?.setOnClickListener { act("copy-coord") }
        findViewById<Button>(R.id.btn_open_map)?.setOnClickListener { act("open-map") }
        findViewById<TextView>(R.id.fix_coord)?.setOnClickListener { copyCoord() }

        // 授权页 · Shizuku 刷新与开关组
        findViewById<Button>(R.id.btn_shizuku_refresh)?.setOnClickListener { act("shizuku-refresh") }
        findViewById<SwitchCompat>(R.id.shizuku_enabled)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("shizuku-enabled", JSONObject().put("enabled", on))
        }
        findViewById<SwitchCompat>(R.id.shizuku_boost)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("shizuku-boost", JSONObject().put("enabled", on))
        }
        findViewById<SwitchCompat>(R.id.shizuku_fused_off)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("shizuku-fused", JSONObject().put("enabled", on))
        }
        findViewById<SwitchCompat>(R.id.shizuku_shell_fallback)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("shizuku-fallback", JSONObject().put("enabled", on))
        }

        // 授权页 · Root 注入（检测授权 / 启用 / 关闭融合 / Root 自检）
        findViewById<Button>(R.id.btn_root)?.setOnClickListener { onRootClick() }
        findViewById<Button>(R.id.btn_selftest_root)?.setOnClickListener { startRootSelfTest(module = false) }
        findViewById<Button>(R.id.btn_selftest_module)?.setOnClickListener { startRootSelfTest(module = true) }
        findViewById<Button>(R.id.btn_move_normal)?.setOnClickListener { startMoveSelfTest("normal") }
        findViewById<Button>(R.id.btn_move_root)?.setOnClickListener { startMoveSelfTest("root") }
        findViewById<Button>(R.id.btn_move_module)?.setOnClickListener { startMoveSelfTest("module") }
        findViewById<SwitchCompat>(R.id.root_enabled)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("root-enabled", JSONObject().put("enabled", on))
        }
        findViewById<SwitchCompat>(R.id.root_fused_off)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("root-fused", JSONObject().put("enabled", on))
        }
        // 点 LSPosed 提示行：装了 LSPosed 管理器就直接打开它
        findViewById<TextView>(R.id.root_lsposed_hint)?.setOnClickListener { openLsposedManager() }

        // 关于页 · 赞赏码展开/收起与放大查看
        findViewById<LinearLayout>(R.id.reward_row)?.setOnClickListener { toggleReward() }
        findViewById<LinearLayout>(R.id.reward_row)?.let { UiFx.attachPress(it) }
        findViewById<ImageView>(R.id.reward_qr)?.setOnClickListener { showRewardDialog() }
        // 关于页 · 彩蛋：连点版本号 7 次直达开发者选项
        findViewById<TextView>(R.id.about_version)?.setOnClickListener { onVersionTap() }

        // 连接页 · 主卡连接信息复制、清除日志、「查看信号与卫星详情」入口
        findViewById<Button>(R.id.btn_copy_pair)?.setOnClickListener { act("copy-pair") }
        findViewById<Button>(R.id.btn_clear_log)?.setOnClickListener { act("clear-log") }
        findViewById<Button>(R.id.btn_log_toggle)?.setOnClickListener { toggleLogExpanded() }
        findViewById<LinearLayout>(R.id.log_header)?.setOnClickListener { toggleLogExpanded() }
        findViewById<TextView>(R.id.logs)?.movementMethod = ScrollingMovementMethod.getInstance()
        applyLogBoxHeight()
        findViewById<Button>(R.id.btn_open_sat)?.setOnClickListener { showPage("sat") }

        // 连接页 · 悬浮窗快捷开关
        findViewById<Button>(R.id.btn_overlay_quick)?.setOnClickListener { act("overlay-quick") }

        // 设置页 · 配对码随机生成 / 剪贴板粘贴连接信息 / 详细诊断日志开关
        findViewById<Button>(R.id.btn_gen_sid)?.setOnClickListener { act("gen-sid") }
        findViewById<Button>(R.id.btn_paste_host)?.setOnClickListener { pastePairFromClipboard() }
        findViewById<SwitchCompat>(R.id.diag_log_toggle)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("verbose-log", JSONObject().put("enabled", on))
        }

        // 设置页 · 高级参数（预测 / 桥接开关与恢复本机定位）
        findViewById<SwitchCompat>(R.id.predict_toggle)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("predict", JSONObject().put("enabled", on))
        }
        findViewById<SwitchCompat>(R.id.bridge_toggle)?.setOnCheckedChangeListener { _, on ->
            if (!uiBinding) act("bridge", JSONObject().put("enabled", on))
        }
        findViewById<Button>(R.id.btn_restore_loc)?.setOnClickListener { act("restore-location") }
        // 二维码卡片折叠/展开（标题行与右侧按钮都可点）
        findViewById<LinearLayout>(R.id.qr_header)?.setOnClickListener { toggleQrCollapsed() }
        findViewById<Button>(R.id.btn_qr_toggle)?.setOnClickListener { toggleQrCollapsed() }

        // 设置页分组折叠（缩短长页面；默认折叠低频的数据记录、诊断与维护）
        setupSettingsGroups()

        // 页面内卡片折叠（默认折叠注入自检 / Shizuku / 命令行授权 / 信号链路 / 采样能力 / 本机局域网地址）
        setupCollapsibleCards()

        // 卡片 / 分组标题的矢量图标统一着品牌紫（XML 用 app:drawableStartCompat 设图标，低版本由 AppCompat 加载）
        setupCardIcons()

        // 给整棵视图树里的按钮 / 可点击文本统一挂上按压回弹反馈
        UiFx.bindPressFeedback(window.decorView)
    }

    /** 给卡片标题 / 设置分组标题的矢量图标统一着品牌紫（随主题深浅切换） */
    private fun setupCardIcons() {
        val color = ContextCompat.getColor(this, R.color.brand)
        fun walk(v: View) {
            if (v is TextView) {
                val icons = v.compoundDrawablesRelative
                val start = if (icons.isNotEmpty()) icons[0] else null
                if (start != null) {
                    val tinted = DrawableCompat.wrap(start.mutate())
                    DrawableCompat.setTint(tinted, color)
                    v.setCompoundDrawablesRelativeWithIntrinsicBounds(tinted, null, null, null)
                }
            } else if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        findViewById<View>(android.R.id.content)?.let { walk(it) }
    }

    // ---------------------------------------------------------------- 页面卡片折叠
    /**
     * 默认折叠的低频卡片：
     * - 首页：连接参数 / 本机局域网地址
     * - 授权页：Shizuku 增强 / Root 注入 / 命令行授权（自检中心默认展开，方便第一次就找到自检）
     * - 设置页：注入档案（高级选项，默认智能适配）
     */
    private val collapsedCards = mutableSetOf("conn", "shizuku", "root", "profile", "adb", "sat_link", "probe", "lan")
    private val collapsibleCards = ArrayList<CollapsibleCard>()

    private class CollapsibleCard(
        val key: String,
        val arrow: TextView?,
        val body: List<View>
    )

    /**
     * 卡片折叠：卡片根用 android:tag="card_xxx" 标记，头部行用 "card_xxx_hdr" 标记；
     * 折叠时隐藏卡片内除头部外的所有直接子节点，展开时恢复。
     */
    private fun setupCollapsibleCards() {
        collapsibleCards.clear()
        val root = findViewById<View>(android.R.id.content) ?: return
        val defs = listOf(
            Triple("conn", R.id.conn_arrow, "card_conn"),
            Triple("preset", R.id.preset_arrow, "card_preset"),
            Triple("shizuku", R.id.shizuku_arrow, "card_shizuku"),
            Triple("root", R.id.root_arrow, "card_root"),
            Triple("adb", R.id.adb_arrow, "card_adb"),
            Triple("profile", R.id.profile_arrow, "card_profile"),
            Triple("sat_link", R.id.sat_link_arrow, "card_sat_link"),
            Triple("probe", R.id.probe_arrow, "card_probe"),
            Triple("lan", R.id.lan_arrow, "card_lan")
        )
        for ((key, arrowId, cardTag) in defs) {
            val card = findViewByTag(root, cardTag) ?: continue
            val header = if (card is android.view.ViewGroup) {
                (0 until card.childCount).map { card.getChildAt(it) }
                    .firstOrNull { it.tag == "${cardTag}_hdr" } ?: card
            } else card
            val body = if (card is android.view.ViewGroup) {
                (0 until card.childCount).map { card.getChildAt(it) }.filter { it !== header }
            } else emptyList()
            collapsibleCards.add(CollapsibleCard(key, findViewById<TextView>(arrowId), body))
            header.setOnClickListener { toggleCardCollapsed(key) }
        }
        applyCollapsibleCards()
    }

    private fun toggleCardCollapsed(key: String) {
        if (!collapsedCards.add(key)) collapsedCards.remove(key)
        applyCollapsibleCards()
    }

    private fun applyCollapsibleCards() {
        for (c in collapsibleCards) {
            val collapsed = c.key in collapsedCards
            c.arrow?.let { a ->
                val label = if (collapsed) "▸" else "▾"
                if (a.text.toString() != label) a.text = label
            }
            for (v in c.body) {
                val target = if (collapsed) View.GONE else View.VISIBLE
                if (v.visibility != target) v.visibility = target
            }
        }
    }

    /** 递归按 android:tag 查找视图（折叠卡片用字符串 tag 标记，横竖屏布局通用、不新增 id） */
    private fun findViewByTag(v: View, tag: String): View? {
        if (v.tag == tag) return v
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                findViewByTag(v.getChildAt(i), tag)?.let { return it }
            }
        }
        return null
    }

    // ---------------------------------------------------------------- 设置页分组折叠
    private fun setupSettingsGroups() {
        for ((id, key) in settingsGroupIds) {
            val title = findViewById<TextView>(id) ?: continue
            title.setOnClickListener {
                if (!collapsedGroups.add(key)) collapsedGroups.remove(key)
                applySettingsGroups()
            }
        }
        applySettingsGroups()
    }

    /** 应用分组折叠/展开：标题后追加 ▸/▾ 提示，同组卡片按 android:tag 切换可见性 */
    private fun applySettingsGroups() {
        val root = findViewById<View>(R.id.page_settings) ?: return
        for ((id, key) in settingsGroupIds) {
            val title = findViewById<TextView>(id) ?: continue
            val collapsed = key in collapsedGroups
            val base = title.text.toString().removeSuffix("  ▸").removeSuffix("  ▾")
            val wanted = base + if (collapsed) "  ▸" else "  ▾"
            if (title.text.toString() != wanted) title.text = wanted
            setGroupVisible(root, key, !collapsed)
        }
        // 分组折叠后再按角色裁剪：收起的分组里不显示、展开时才恢复
        applyRoleVisibility()
    }

    /**
     * 按角色裁剪界面（P0）：
     * - 发送端只负责采集发布：隐藏「注入档案 / 高级参数 / 接收注入频率 / 系统回读」；
     * - 接收端只负责注入：隐藏「NMEA 输出 / 发送采样频率」；
     * - 自检中心与授权项两端都保留（自检对发送端也可用来确认注入通道）。
     */
    private fun applyRoleVisibility() {
        val receive = uiRole == "receiver"
        // 首页：系统回读校验只对接收端有意义
        findViewById<View>(R.id.verify_line)?.visibility = if (receive) View.VISIBLE else View.GONE
        // 设置页：注入档案 / 高级参数只在接收端显示（仍需尊重所属分组的折叠状态）
        val injectOpen = "group_inject" !in collapsedGroups
        val dataOpen = "group_data" !in collapsedGroups
        findViewById<View>(R.id.card_profile)?.visibility =
            if (receive && injectOpen) View.VISIBLE else View.GONE
        findViewById<View>(R.id.card_advanced)?.visibility =
            if (receive && injectOpen) View.VISIBLE else View.GONE
        findViewById<View>(R.id.card_nmea)?.visibility =
            if (!receive && dataOpen) View.VISIBLE else View.GONE
        // 定位频率：发送端只显示「发送采样」，接收端只显示「接收注入」
        for (id in intArrayOf(R.id.sample_label, R.id.sample_hint, R.id.sample)) {
            findViewById<View>(id)?.visibility = if (receive) View.GONE else View.VISIBLE
        }
        for (id in intArrayOf(R.id.inject_label, R.id.inject)) {
            findViewById<View>(id)?.visibility = if (receive) View.VISIBLE else View.GONE
        }
    }

    private fun setGroupVisible(v: View, tag: String, visible: Boolean) {
        if (v.tag == tag) v.visibility = if (visible) View.VISIBLE else View.GONE
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) setGroupVisible(v.getChildAt(i), tag, visible)
        }
    }

    private fun showPage(key: String) {
        val changed = uiPage != key
        uiPage = key
        val pages = mapOf(
            "link" to R.id.page_link,
            "sat" to R.id.page_sat,
            "access" to R.id.page_access,
            "settings" to R.id.page_settings,
            "about" to R.id.page_about
        )
        val docks = mapOf(
            "link" to R.id.dock_link,
            "sat" to R.id.dock_sat,
            "access" to R.id.dock_access,
            "settings" to R.id.dock_settings,
            "about" to R.id.dock_about
        )
        pages.forEach { (k, id) ->
            findViewById<View>(id).visibility = if (k == key) View.VISIBLE else View.GONE
        }
        docks.forEach { (k, id) -> findViewById<LinearLayout>(id).isSelected = k == key }
        pages[key]?.let { id ->
            val page = findViewById<View>(id) ?: return@let
            // 切页时播放入场动画：整页淡入上移 + 卡片依次入场；底部导航同步轻弹反馈
            if (changed) UiFx.animatePageIn(page)
        }
        docks[key]?.let { id -> findViewById<LinearLayout>(id)?.let { if (changed) UiFx.bounce(it) } }
        if (changed) maybeShowPageHint(key)
    }

    /**
     * 各页签首次进入的一次性说明（P2）：只在向导完成后提示，每页只显示一次。
     * 用轻量 Toast 而不是常驻条，避免老用户每次都被占位置。
     */
    private fun maybeShowPageHint(key: String) {
        if (!Prefs.onboardDone(this)) return
        if (Prefs.pageHintSeen(this, key)) return
        val msg = when (key) {
            "sat" -> "卫星页：看本机与对端的卫星信号；没有数据说明发送端还没连上"
            "access" -> "授权页：① 必需授权在最上面；② 增强与 ③ 自检中心按需展开"
            "settings" -> "设置页：定位频率与外观；注入档案等低频项已折叠，点标题展开"
            "about" -> "关于页：这里有名 3 步上手与发送端 / 接收端功能地图"
            else -> return
        }
        Prefs.markPageHintSeen(this, key)
        toast(msg)
    }

    private fun setSwitch(id: Int, on: Boolean) {
        findViewById<SwitchCompat>(id).isChecked = on
    }

    /**
     * 「开始」按钮的运行态。
     *
     * 原来运行后直接 isEnabled=false，按钮变成一块灰，用户看不出服务到底起没起。
     * 现在运行中换成绿色实心 + 「共享中/接收中」文案，并且保持可点击——
     * 再点一次等同于停止，减少一次「先找停止按钮」的操作。
     */
    private fun renderRunState(running: Boolean, role: String) {
        val receive = role == "RECEIVER" || uiRole == "receiver"
        val prevState = lastRunState
        lastRunState = running
        // 开始/停止合并到同一个主按钮：独立 stop 按钮隐藏，不再并排占用位置
        findViewById<Button>(R.id.stop)?.visibility = View.GONE
        val startBtn = findViewById<Button>(R.id.start)
        startBtn.apply {
            if (running) {
                setBackgroundResource(R.drawable.bg_btn_danger)
                setTextColor(ContextCompat.getColor(context, R.color.hero_text))
                text = if (receive) {
                    InjectSource.runningButtonText(
                        "RECEIVER",
                        Prefs.loadRootEnabled(context),
                        RootHelper.isGranted(),
                        SatMirrorServer.isModuleOnline()
                    )
                } else "停止共享"
                isEnabled = true
                setOnClickListener { act("stop") }
            } else {
                setBackgroundResource(R.drawable.bg_hero_btn)
                setTextColor(ContextCompat.getColor(context, R.color.hero_text_dark))
                text = if (receive) "开始接收" else "开始共享"
                isEnabled = true
                setOnClickListener {
                    if (!LinkBus.status.running) act("start", currentConfig())
                }
            }
        }
        // 运行态切换反馈（开始 ↔ 停止）：主按钮轻弹一次，给明确的状态切换提示
        if (prevState != null && prevState != running) UiFx.pulse(startBtn)
        // 运行中锁定连接参数输入（房间码/端口/对端 IP/传输方式）：服务启动后不再读取新值，
        // 避免改了输入框不生效、二维码显示与实际监听端口不一致
        applyConnInputsEnabled(running)
    }

    private fun applyConnInputsEnabled(running: Boolean) {
        val alpha = if (running) 0.6f else 1f
        for (id in intArrayOf(R.id.sid, R.id.port, R.id.host)) {
            findViewById<EditText>(id)?.apply {
                isEnabled = !running
                this.alpha = alpha
            }
        }
        findViewById<RadioGroup>(R.id.mode)?.apply {
            for (i in 0 until childCount) getChildAt(i).isEnabled = !running
            this.alpha = alpha
        }
    }

    // ---------------------------------------------------------------- 主卡实时指标
    /**
     * 首页主卡上的实时指标与连接信息（对齐竞品首页主视觉）：
     * 当前车速 km/h、精度、卫星 used/visible，以及「IP:端口 · 房间码」一键复制。
     */
    private fun renderHeroMetrics(d: JSONObject) {
        val loc = java.util.Locale.US
        val speedKmh = d.optDouble("speed", 0.0) * 3.6
        val acc = d.optDouble("accuracy", 0.0)
        val used = lastSatList.count { it.usedInFix }
        val total = lastSatList.size
        setTextIfChanged(R.id.hero_speed, "%.0f".format(loc, speedKmh.coerceAtLeast(0.0)))
        setTextIfChanged(R.id.hero_acc, if (acc > 0.0) "±%.1f m".format(loc, acc) else "—")
        setTextIfChanged(R.id.hero_sats, if (total > 0) "$used/$total" else "—")
        updateHeroPair()
    }

    /** 配对码文案：sid 为 6 位数字时按竞品习惯显示「配对码 569 148」，否则显示「房间码 xxxx」 */
    private fun pairCodeLabel(sid: String): String =
        if (sid.matches(Regex("\\d{6}"))) "配对码 ${sid.substring(0, 3)} ${sid.substring(3)}" else "房间码 $sid"

    private fun pairSummary(ip: String, port: Int, sid: String): String {
        val code = pairCodeLabel(sid)
        return if (ip.isBlank()) "未连接局域网 · 仅蓝牙可用 · $code" else "$ip:$port · $code"
    }

    private fun updateHeroPair() {
        val ip = NetInfo.localIpv4()
        val cfg = Prefs.loadSend(this)
        val port = (findViewById<EditText>(R.id.port)?.text?.toString()?.toIntOrNull()) ?: cfg.port
        val sid = findViewById<EditText>(R.id.sid)?.text?.toString()?.trim()?.ifBlank { "8888" } ?: cfg.sid
        setTextIfChanged(R.id.hero_pair, pairSummary(ip, port, sid))
    }

    private fun copyPairInfo() {
        val ip = NetInfo.localIpv4()
        val cfg = Prefs.loadSend(this)
        val port = (findViewById<EditText>(R.id.port)?.text?.toString()?.toIntOrNull()) ?: cfg.port
        val sid = findViewById<EditText>(R.id.sid)?.text?.toString()?.trim()?.ifBlank { "8888" } ?: cfg.sid
        val code = pairCodeLabel(sid)
        copyText(if (ip.isBlank()) code else "$ip:$port  $code")
    }

    // ---------------------------------------------------------------- 配对码 / 粘贴 / 详细日志
    /** 随机生成 6 位数字配对码写入房间码输入框 */
    private fun generateSid() {
        val n = (100000 + java.util.Random().nextInt(900000)).toString()
        findViewById<EditText>(R.id.sid)?.setText(n)
        if (!LinkBus.status.running) {
            val cfg = Prefs.loadSend(this)
            val port = findViewById<EditText>(R.id.port)?.text?.toString()?.toIntOrNull() ?: cfg.port
            val host = findViewById<EditText>(R.id.host)?.text?.toString()?.trim().orEmpty()
            Prefs.saveSend(this, host, port, n, cfg.intervalMs)
        }
        val label = "配对码 ${n.substring(0, 3)} ${n.substring(3)}"
        LinkBus.log("已生成随机 6 位配对码：$label")
        toast("已生成 $label")
        updateHeroPair()
    }

    /**
     * 从剪贴板一键填入连接信息（对齐竞品「一键粘贴手机端连接信息」）：
     * 支持 gpslink:// 连接串、`IP:端口`、`IP:端口  房间码/配对码 xxx` 等格式。
     */
    private fun pastePairFromClipboard() {
        val text = try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (text.isBlank()) {
            toast("剪贴板为空，请先复制连接信息")
            return
        }
        val code = ConnectCode.decode(text.trim())
        var ip = code?.ip.orEmpty()
        var port = code?.port ?: Protocol.DEFAULT_PORT
        var sid = code?.sid.orEmpty()
        if (ip.isBlank()) {
            val m = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3})(?::(\\d{2,5}))?").find(text)
            if (m != null) {
                ip = m.groupValues[1]
                port = m.groupValues[2].toIntOrNull()?.takeIf { it in 1024..65535 } ?: port
            }
        }
        if (sid.isBlank() || sid == "8888") {
            val m2 = Regex("(?:房间码|配对码)\\s*[:：]?\\s*([0-9A-Za-z]{3,4}\\s?[0-9A-Za-z]{2,4}|[0-9A-Za-z]{3,8})").find(text)
            if (m2 != null) sid = m2.groupValues[1].replace(" ", "")
        }
        if (ip.isBlank()) {
            toast("剪贴板未识别到连接信息（需要类似 192.168.1.5:7007）")
            return
        }
        findViewById<EditText>(R.id.host)?.setText(ip)
        findViewById<EditText>(R.id.port)?.setText(port.toString())
        if (sid.isNotBlank()) findViewById<EditText>(R.id.sid)?.setText(sid)
        val cfg = Prefs.loadSend(this)
        Prefs.saveSend(this, ip, port, sid.ifBlank { cfg.sid }, cfg.intervalMs)
        toast("已填入连接信息：$ip:$port" + if (sid.isNotBlank()) " · ${pairCodeLabel(sid)}" else "")
        updateHeroPair()
    }

    private fun setVerboseLog(on: Boolean) {
        if (on) {
            val until = System.currentTimeMillis() + 15 * 60_000L
            Prefs.setVerboseUntil(this, until)
            LinkBus.log("已开启详细诊断日志（限时 15 分钟）")
            scheduleVerboseExpire()
            toast("详细诊断日志已开启，限时 15 分钟")
        } else {
            Prefs.setVerboseUntil(this, 0L)
            uiHandler.removeCallbacks(verboseExpire)
            verboseScheduled = false
            LinkBus.log("详细诊断日志已关闭")
            toast("详细诊断日志已关闭")
        }
        renderVerboseUi()
    }

    private fun scheduleVerboseExpire() {
        val left = Prefs.verboseUntil(this) - System.currentTimeMillis()
        if (left <= 0) return
        uiHandler.removeCallbacks(verboseExpire)
        uiHandler.postDelayed(verboseExpire, left.coerceAtLeast(1000L))
        verboseScheduled = true
    }

    private fun renderVerboseUi() {
        val hint = findViewById<TextView>(R.id.diag_log_hint) ?: return
        val leftMs = Prefs.verboseUntil(this) - System.currentTimeMillis()
        val text = if (leftMs > 0) {
            val leftMin = ((leftMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
            "详细诊断日志运行中：逐秒记录帧率/丢包/桥接/回执，约剩 $leftMin 分钟后自动关闭。"
        } else {
            "开启后逐秒记录帧率/丢包/桥接/回执等细节，到时自动关闭。"
        }
        if (hint.text.toString() != text) hint.text = text
    }

    /**
     * 清除注入残留并恢复本机定位：
     * 撤销所有测试 provider、恢复系统定位模式（若曾被 Shizuku / Root 切成仅 GPS）。
     * 运行中不允许执行，避免把正在用的通道拆掉。
     */
    private fun restoreLocation() {
        if (LinkBus.status.running) {
            toast("请先在「连接」页停止当前任务，再恢复本机定位")
            return
        }
        LinkBus.log("正在清除注入残留并恢复本机定位…")
        thread {
            var released = false
            try {
                engine.release()
                released = true
            } catch (t: Throwable) {
                LinkBus.log("清理测试 provider 失败：${t.message}")
            }
            var modeRestored = false
            try {
                if (MockLocationEngine.fusedDisabledByUs) {
                    modeRestored = engine.restoreFusedLocationAny() == true
                }
            } catch (_: Throwable) {
            }
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                val msg = buildString {
                    append(if (released) "已清除测试 provider 残留" else "清理测试 provider 失败")
                    if (modeRestored) append("，已恢复系统高精度定位")
                }
                LinkBus.log(msg)
                toast(msg)
                publishChecks()
            }
        }
    }

    /** 在系统默认地图里打开当前注入坐标，方便核对蓝点落位（对应竞品的「地图验证」） */
    private fun openInMap() {
        val s = LinkBus.status
        if (s.lat == 0.0 && s.lon == 0.0) {
            toast("暂无可查看的坐标：先开始共享/接收或注入固定点")
            return
        }
        val loc = java.util.Locale.US
        val lat = "%.6f".format(loc, s.lat)
        val lon = "%.6f".format(loc, s.lon)
        val uri = Uri.parse("geo:$lat,$lon?q=$lat,$lon")
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
            } else {
                copyText("$lat, $lon")
                toast("未找到地图应用，已复制坐标")
            }
        } catch (t: Throwable) {
            copyText("$lat, $lon")
            toast("无法打开地图应用，已复制坐标")
        }
    }

    /** 关于页彩蛋：连续点击版本号 7 次打开开发者选项（部分车机没有设置入口） */
    private fun onVersionTap() {
        val now = SystemClock.elapsedRealtime()
        if (now - versionTapFirstAt > 4000L) {
            versionTapCount = 0
            versionTapFirstAt = now
        }
        versionTapCount++
        val left = 7 - versionTapCount
        when {
            left in 1..3 -> toast("再点 $left 次打开开发者选项")
            left <= 0 -> {
                versionTapCount = 0
                versionTapFirstAt = 0
                LinkBus.log("已通过版本号入口打开开发者选项")
                if (!engine.openMockSettings()) {
                    toast("本机没有开发者选项页面，请用「命令行授权」里的 adb 命令")
                }
            }
        }
    }

    // ---------------------------------------------------------------- 本机局域网地址
    /**
     * 列出当前获取到的所有本机局域网地址（排除蜂窝与 169.254 链路本地）。
     *
     * 多网卡是常态：手机可能同时开着 Wi-Fi 和热点，车机可能同时有 Wi-Fi 与有线。
     * 对方连的是哪个网，就填哪个地址；第一项是系统推荐（也是二维码里写的那个）。
     */
    private fun renderLanAddrs(force: Boolean = false) {
        val list = NetInfo.allIpv4()
        val primary = NetInfo.localIpv4()
        val sig = list.joinToString("|") { "${it.ifName}:${it.ip}" } + "#" + primary
        if (!force && sig == lanSig) return
        lanSig = sig
        val host = findViewById<LinearLayout>(R.id.lan_addr_list) ?: return
        host.removeAllViews()
        val dp = resources.displayMetrics.density
        if (list.isEmpty()) {
            host.addView(TextView(this).apply {
                text = "暂未检测到局域网地址：请先连接 Wi-Fi 或打开热点"
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            })
            return
        }
        list.forEach { addr ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((12 * dp).toInt(), (9 * dp).toInt(), (8 * dp).toInt(), (9 * dp).toInt())
                setBackgroundResource(R.drawable.bg_tile)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (6 * dp).toInt() }
            }
            val label = TextView(this).apply {
                val tag = if (addr.ip == primary) " · 推荐" else ""
                text = "${NetInfo.ifLabel(addr.ifName)}  ${addr.ip}$tag"
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, if (addr.ip == primary) R.color.brand else R.color.text_primary))
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val sub = TextView(this).apply {
                text = addr.ifName
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                setPadding((6 * dp).toInt(), 0, (6 * dp).toInt(), 0)
            }
            val copy = Button(this).apply {
                text = "复制"
                textSize = 12f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                setBackgroundResource(R.drawable.bg_step_btn)
                setTextColor(ContextCompat.getColor(context, R.color.brand))
                setOnClickListener { copyText(addr.ip) }
            }
            row.addView(label)
            row.addView(sub)
            row.addView(copy)
            row.setOnClickListener { copyText(addr.ip) }
            UiFx.attachPress(row)
            host.addView(row)
        }
    }

    // ---------------------------------------------------------------- 赞赏码
    private fun toggleReward() {
        rewardOpen = !rewardOpen
        applyRewardUi()
    }

    private fun applyRewardUi() {
        val panel = findViewById<LinearLayout>(R.id.reward_panel) ?: return
        UiFx.expand(panel, rewardOpen)
        findViewById<TextView>(R.id.reward_arrow)?.text = if (rewardOpen) "收起 ▴" else "展开 ▾"
    }

    private fun showRewardDialog() {
        if (isFinishing || isDestroyed) return
        val dp = resources.displayMetrics.density
        val iv = ImageView(this).apply {
            setImageResource(R.drawable.ic_reward_code)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.WHITE)
            val pad = (10 * dp).toInt()
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (300 * dp).toInt()
            )
        }
        AlertDialog.Builder(this)
            .setTitle("赞赏支持作者")
            .setView(iv)
            .setMessage("微信扫码赞赏，软件开发不易，感谢支持。\n有问题可联系微信：andy_xiaolei")
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 每 10 次启动提示一次「支持作者」：展示赞赏码，用户可跳过 */
    private fun showSponsorDialog() {
        if (isFinishing || isDestroyed) return
        try {
            val dp = resources.displayMetrics.density
            // 横屏时屏幕高度只有 360~420dp：固定 220dp 的图 + 标题 + 按钮会超出对话框可用高度被裁掉，
            // 所以按屏幕高度取一个上限，竖屏保持 220dp，横屏自动缩小，再套一层 ScrollView 兜底。
            val maxByHeight = (resources.displayMetrics.heightPixels * 0.36f).toInt()
            val side = minOf((220 * dp).toInt(), maxByHeight).coerceAtLeast((104 * dp).toInt())
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                val pad = (16 * dp).toInt()
                setPadding(pad, pad / 2, pad, 0)
            }
            box.addView(ImageView(this).apply {
                tag = "sponsor_qr"
                setImageResource(R.drawable.ic_reward_code)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(android.graphics.Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(side, side)
                val pad = (8 * dp).toInt()
                setPadding(pad, pad, pad, pad)
            })
            box.addView(TextView(this).apply {
                text = "如果 GNSS Link 帮到了你，欢迎微信扫码赞赏支持作者；也可以直接跳过。\n有问题可联系微信：andy_xiaolei"
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                setPadding(0, (10 * dp).toInt(), 0, 0)
                setLineSpacing((2 * dp), 1f)
            })
            AlertDialog.Builder(this)
                .setTitle("支持作者 GNSS Link")
                .setView(android.widget.ScrollView(this).apply {
                    isFillViewport = false
                    addView(box, android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
                    ))
                })
                .setPositiveButton("跳过", null)
                .setNegativeButton("去关于页看看") { _, _ ->
                    showPage("about")
                    if (!rewardOpen) {
                        rewardOpen = true
                        applyRewardUi()
                    }
                }
                .show()
        } catch (t: Throwable) {
            Log.w(TAG, "sponsor dialog failed", t)
        }
    }

    private fun copyCoord() {
        val s = LinkBus.status
        if (s.lat == 0.0 && s.lon == 0.0) {
            toast("暂无可复制的坐标：定位尚未就绪")
            return
        }
        copyText("%.6f, %.6f".format(java.util.Locale.US, s.lat, s.lon))
    }


    // ---------------------------------------------------------------- 蓝牙搜索与配对
    /**
     * 打开蓝牙设备搜索对话框（经典蓝牙，RFCOMM 用）。
     *
     * 以前只列已配对设备，需要用户自己去系统设置里配对；现在在应用内直接搜索、
     * 点击未配对设备会自动 createBond()，配对成功即选中并关闭对话框。
     * 调用前已经由 withPermission 拿到 BLUETOOTH_SCAN/CONNECT（Android 12+）。
     */
    @SuppressLint("MissingPermission")
    private fun startBtScan() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) {
            toast("本机不支持蓝牙")
            return
        }
        val enabled = try {
            adapter.isEnabled
        } catch (t: Throwable) {
            // Android 12+ 未授予 BLUETOOTH_CONNECT 时读取 isEnabled 会抛 SecurityException
            toast("缺少蓝牙权限，请在系统设置中允许「附近设备」")
            return
        }
        if (!enabled) {
            toast("请先打开蓝牙")
            try {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Throwable) {
            }
            return
        }
        stopBtScan()
        btAdapter = adapter
        btFound.clear()
        btOrder.clear()
        btPendingBond = ""
        // 已配对设备先放进来
        try {
            adapter.bondedDevices?.forEach { d ->
                val mac = try { d.address } catch (_: Throwable) { null } ?: return@forEach
                btFound[mac] = BtItem(mac, safeBtName(d), 0, true)
                btOrder.add(mac)
            }
        } catch (_: Throwable) {
        }

        val labelAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
        btLabels = labelAdapter

        val dlg = AlertDialog.Builder(this)
            .setTitle("蓝牙设备 · 正在搜索…")
            .setAdapter(labelAdapter) { _, which ->
                val mac = btOrder.getOrNull(which) ?: return@setAdapter
                onBtItemClick(mac)
            }
            .setNeutralButton("重新搜索", null)
            .setNegativeButton("关闭", null)
            .create()
        dlg.setOnShowListener {
            // 覆盖 neutral 默认行为：重新发起一轮搜索而不是关闭对话框
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { restartBtDiscovery() }
        }
        dlg.setOnDismissListener { stopBtScan() }
        btDialog = dlg
        dlg.show()

        // 发现设备 / 搜索结束 / 配对状态变化
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = btDeviceExtra(intent) ?: return
                        val mac = try { device.address } catch (_: Throwable) { null } ?: return
                        val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                        val existing = btFound[mac]
                        val bonded = try {
                            device.bondState == BluetoothDevice.BOND_BONDED
                        } catch (_: Throwable) {
                            existing?.bonded ?: false
                        }
                        val name = safeBtName(device).ifBlank { existing?.name ?: "未知设备" }
                        btFound[mac] = BtItem(mac, name, rssi, bonded)
                        if (!btOrder.contains(mac)) btOrder.add(mac)
                        refreshBtDialog()
                    }

                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        btScanning = false
                        btDialog?.setTitle("蓝牙设备 · 点击配对并选择")
                    }

                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        val device = btDeviceExtra(intent) ?: return
                        val mac = try { device.address } catch (_: Throwable) { null } ?: return
                        val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                        val prev = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
                        if (state == BluetoothDevice.BOND_BONDED) {
                            btFound[mac]?.bonded = true
                            if (mac == btPendingBond) {
                                btPendingBond = ""
                                selectBtDevice(mac, safeBtName(device))
                            } else {
                                refreshBtDialog()
                            }
                        } else if (state == BluetoothDevice.BOND_NONE && prev == BluetoothDevice.BOND_BONDING) {
                            if (mac == btPendingBond) {
                                btPendingBond = ""
                                toast("配对失败或被取消，可重试或在系统蓝牙设置中配对")
                            }
                            btFound[mac]?.bonded = false
                            refreshBtDialog()
                        }
                    }
                }
            }
        }
        btReceiver = receiver
        try {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (_: Throwable) {
            // 个别 ROM 对 registerReceiver 标志位敏感，退回旧接口再试一次
            try {
                @Suppress("DEPRECATION")
                registerReceiver(receiver, filter)
            } catch (_: Throwable) {
            }
        }
        refreshBtDialog()
        restartBtDiscovery()
    }

    /** 兼容读取 ACTION_FOUND / ACTION_BOND_STATE_CHANGED 里的 BluetoothDevice（Android 13 起旧的 getParcelableExtra 被废弃） */
    private fun btDeviceExtra(intent: Intent): BluetoothDevice? = try {
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    } catch (_: Throwable) {
        null
    }

    private fun restartBtDiscovery() {
        val adapter = btAdapter ?: return
        try {
            if (adapter.isDiscovering) adapter.cancelDiscovery()
            btScanning = adapter.startDiscovery()
            btDialog?.setTitle(if (btScanning) "蓝牙设备 · 正在搜索…" else "蓝牙设备 · 点击配对并选择")
            if (!btScanning) toast("无法开始搜索：请检查蓝牙与「附近设备」权限")
        } catch (t: Throwable) {
            toast("搜索失败：${t.message ?: "缺少蓝牙权限"}")
        }
    }

    private fun safeBtName(d: BluetoothDevice?): String = try {
        d?.name?.takeIf { it.isNotBlank() } ?: d?.address ?: "未知设备"
    } catch (_: Throwable) {
        try {
            d?.address ?: "未知设备"
        } catch (_: Throwable) {
            "未知设备"
        }
    }

    /** 生成列表标签并同步 btOrder 顺序（已配对优先、信号强的靠前），保证点击下标一致 */
    private fun buildBtLabelList(): List<String> {
        btOrder.sortWith(
            compareByDescending<String> { btFound[it]?.bonded == true }
                .thenByDescending { btFound[it]?.rssi ?: Int.MIN_VALUE }
        )
        val labels = ArrayList<String>()
        for (mac in btOrder) {
            val item = btFound[mac] ?: continue
            val state = if (item.bonded) "已配对" else "未配对"
            val signal = if (item.rssi > -127 && !item.bonded) " · 信号 ${item.rssi}dBm" else ""
            labels.add("${item.name}\n$mac · $state$signal")
        }
        return labels
    }

    private fun refreshBtDialog() {
        val adapter = btLabels ?: return
        val labels = buildBtLabelList()
        adapter.clear()
        adapter.addAll(labels)
        adapter.notifyDataSetChanged()
        if (labels.isEmpty()) {
            btDialog?.setTitle(if (btScanning) "蓝牙设备 · 正在搜索…" else "蓝牙设备 · 未发现设备（可点重新搜索）")
        }
    }

    @SuppressLint("MissingPermission")
    private fun onBtItemClick(mac: String) {
        val item = btFound[mac] ?: return
        if (item.bonded) {
            selectBtDevice(mac, item.name)
            return
        }
        val adapter = btAdapter ?: return
        try {
            // 搜索过程中配对容易失败，先停掉搜索
            if (adapter.isDiscovering) adapter.cancelDiscovery()
            btScanning = false
            val device = adapter.getRemoteDevice(mac)
            if (device.bondState == BluetoothDevice.BOND_BONDED) {
                selectBtDevice(mac, item.name)
                return
            }
            btPendingBond = mac
            btDialog?.setTitle("正在配对 ${item.name}…")
            toast("正在配对 ${item.name}，请在弹窗里确认配对码")
            if (!device.createBond()) {
                btPendingBond = ""
                toast("无法发起配对：请在系统蓝牙设置里手动配对")
                openBtSettings()
                btDialog?.setTitle("蓝牙设备 · 点击配对并选择")
            }
        } catch (t: Throwable) {
            btPendingBond = ""
            toast("配对失败：${t.message ?: "缺少蓝牙权限"}")
        }
    }

    private fun selectBtDevice(mac: String, name: String) {
        btMac = mac
        Prefs.saveBtMac(this, btMac)
        publishBtLabel()
        toast("已选择 $name")
        try {
            btDialog?.dismiss()
        } catch (_: Throwable) {
        }
    }

    private fun openBtSettings() {
        try {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (t: Throwable) {
            toast("无法打开蓝牙设置：${t.message}")
        }
    }

    /** 关闭搜索、注销广播、释放对话框引用；对话框消失或页面销毁时都要调用 */
    private fun stopBtScan() {
        try {
            if (btAdapter?.isDiscovering == true) btAdapter?.cancelDiscovery()
        } catch (_: Throwable) {
        }
        btScanning = false
        btReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        btReceiver = null
        btDialog = null
        btLabels = null
        btAdapter = null
        btPendingBond = ""
    }

    private fun orientationValueOf(id: Int): String = when (id) {
        R.id.orientation_landscape -> "landscape"
        R.id.orientation_portrait -> "portrait"
        else -> "auto"
    }

    private fun orientationIdOf(value: String): Int = when (value) {
        "landscape" -> R.id.orientation_landscape
        "portrait" -> R.id.orientation_portrait
        else -> R.id.orientation_auto
    }

    private fun themeValueOf(id: Int): String = when (id) {
        R.id.theme_light -> "light"
        R.id.theme_dark -> "dark"
        else -> "system"
    }

    private fun themeIdOf(value: String): Int = when (value) {
        "light" -> R.id.theme_light
        "dark" -> R.id.theme_dark
        else -> R.id.theme_system
    }

    /** 轨迹是全量删除，误触代价高，先问一句 */
    private fun confirmDeleteTracks() {
        if (uiTrackPaths.isEmpty()) return toast("暂无轨迹")
        AlertDialog.Builder(this)
            .setTitle("删除全部轨迹")
            .setMessage("共 ${uiTrackPaths.size} 条轨迹将被永久删除，无法恢复。")
            .setPositiveButton("删除") { _, _ ->
                val count = uiTrackPaths.size
                uiTrackPaths.toList().forEach {
                    act("track-delete", JSONObject().put("path", it).put("silent", true))
                }
                toast("已删除 $count 条轨迹")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------------------------------------------------------- 日志折叠/展开
    /**
     * 日志框高度按屏幕尺寸计算并设固定值：
     * - 折叠态：约 140dp（小屏/横屏不超过屏高 22%），只显示最新几条；
     * - 展开态：约 340dp（不超过屏高 42%），内部滚动查看全部日志。
     * 固定高度 + 内部滚动，日志再多也不会把页面撑变形或顶出屏幕。
     */
    private fun applyLogBoxHeight() {
        val tv = findViewById<TextView>(R.id.logs) ?: return
        val dm = resources.displayMetrics
        // 日志一律自动换行、不横向裁剪，也不设 maxLines 截断（否则长日志折行后会把最新几条截掉）；
        // 行距略微放宽，中英文混排换行后不会互相挤压遮挡。
        tv.setHorizontallyScrolling(false)
        tv.maxLines = Int.MAX_VALUE
        tv.setLineSpacing(0f, 1.12f)
        // 横屏矮屏（如屏高 360dp）下上限可能小于常规最小值，不能用 coerceIn(min, max) 硬夹，
        // 之前因此抛 IllegalArgumentException(Cannot coerce value to an empty range) 导致横屏闪退。
        // 这里全部用 minOf/maxOf 保证任何屏幕比例都有合法正值且单调。
        val h = dm.heightPixels.coerceAtLeast(1)
        val density = dm.density
        val collapsedPx = minOf(
            (180f * density).toInt(),
            maxOf((96f * density).toInt(), (h * 0.22f).toInt())
        )
        val expandedPx = maxOf(
            collapsedPx,
            minOf((360f * density).toInt(), maxOf((160f * density).toInt(), (h * 0.40f).toInt()))
        )
        val target = if (logExpanded) expandedPx else collapsedPx
        if (tv.layoutParams.height != target) {
            tv.layoutParams = tv.layoutParams.apply { height = target }
            tv.requestLayout()
        }
        findViewById<Button>(R.id.btn_log_toggle)?.text = if (logExpanded) "收起 ▴" else "展开 ▾"
        scrollLogsToBottom(tv)
    }

    private fun toggleLogExpanded() {
        logExpanded = !logExpanded
        applyLogBoxHeight()
        emitLog()
    }

    /** 把日志框滚到最底部，保证最新一行始终可见 */
    private fun scrollLogsToBottom(tv: TextView) {
        tv.post {
            if (isFinishing || isDestroyed) return@post
            val layout = tv.layout ?: return@post
            if (layout.lineCount == 0) return@post
            val visibleH = (tv.height - tv.paddingTop - tv.paddingBottom).coerceAtLeast(1)
            val y = layout.getLineBottom(layout.lineCount - 1) - visibleH
            tv.scrollTo(0, if (y > 0) y else 0)
        }
    }

    private fun currentConfig(): JSONObject = JSONObject()
        .put("sid", findViewById<EditText>(R.id.sid).text.toString().trim().ifBlank { "8888" })
        .put("port", findViewById<EditText>(R.id.port).text.toString().toIntOrNull() ?: Protocol.DEFAULT_PORT)
        .put("host", findViewById<EditText>(R.id.host).text.toString().trim())
        .put("useBt", findViewById<RadioGroup>(R.id.mode).checkedRadioButtonId == R.id.mode_bt)
        .put(
            "intervalMs",
            when (findViewById<RadioGroup>(R.id.sample).checkedRadioButtonId) {
                R.id.sample_500 -> 500
                R.id.sample_200 -> 200
                R.id.sample_100 -> 100
                else -> 1000
            }
        )
        .put(
            "injectMs",
            when (findViewById<RadioGroup>(R.id.inject).checkedRadioButtonId) {
                R.id.inject_1000 -> 1000
                R.id.inject_200 -> 200
                else -> 100
            }
        )
        .put("link", currentLink())
        .put("role", uiRole)

    private fun refreshRoleUi() {
        val receive = uiRole == "receiver"
        findViewById<TextView>(R.id.action_title).text =
            if (receive) "接收另一台手机的定位" else "共享此设备的位置"
        findViewById<TextView>(R.id.action_hint).text = if (receive)
            "三步开始：① 在下方「开始前检查」完成模拟位置授权（已 Root 可在「授权」页免开发者选项）→ ② 与发送端连同一 Wi-Fi / 热点 → ③ 点「开始接收」。"
        else
            "三步开始：① 与接收端连同一 Wi-Fi / 热点 → ② 在「连接参数」确认房间码一致 → ③ 点「开始发送」。"
        // 切换角色时主标题淡入，给一个柔和的「内容已切换」反馈
        findViewById<TextView>(R.id.action_title)?.apply {
            animate().cancel()
            alpha = 0.35f
            animate().alpha(1f).setDuration(180L).start()
        }
        // 运行中由 renderRunState 接管文案与配色，这里不要去覆盖
        if (!LinkBus.status.running) {
            renderRunState(false, uiRole)
        }
        findViewById<Button>(R.id.stop).text = if (receive) "停止接收" else "停止共享"
        // 未连接时的占位文案统一为「未连接」，实际地址由 onStatus 填充
        findViewById<TextView>(R.id.link_peer).text = "未连接"
        // 扫码方向：车机多是接收端且没有摄像头，所以由发送端（手机）扫接收端（车机）屏幕上的二维码；
        // 没有摄像头的设备直接把按钮置灰并说明该怎么做，避免用户点了没反应
        val camera = hasCamera()
        findViewById<Button>(R.id.btn_scan)?.apply {
            text = when {
                camera && receive -> "扫码连接发送端"
                camera -> "扫码连接接收端"
                receive -> "本机无摄像头 · 请用发送端扫上方二维码"
                else -> "本机无摄像头 · 请用接收端扫上方二维码"
            }
            // 左侧扫码图标：让「扫码连接…」一眼可辨（用代码设置，兼容 android.widget.Button 与 Android 4.4）
            val scan = AppCompatResources.getDrawable(this@MainActivity, R.drawable.ic_c_scan)?.mutate()
            if (scan != null) {
                val tinted = DrawableCompat.wrap(scan)
                DrawableCompat.setTint(tinted, ContextCompat.getColor(this@MainActivity, R.color.brand))
                setCompoundDrawablesRelativeWithIntrinsicBounds(tinted, null, null, null)
                compoundDrawablePadding = (6 * resources.displayMetrics.density).toInt()
            }
            isEnabled = camera
            alpha = if (camera) 1f else 0.6f
        }
        applyModeUi(currentLink())
        applyRoleVisibility()
        renderStepCard()
        renderHeroSteps()
        // 角色/运行态变化后同步一次锁定状态（运行中禁用发送/接收切换）
        applyRoleLock(LinkBus.status.running)
    }

    /**
     * 运行中锁定角色切换：
     * - 发送或接收运行期间，把分段控件禁用并降到 0.55 透明度；
     * - 同时把界面角色与 LinkBus 里真正在跑的角色对齐，避免界面显示「接收」而实际在发送；
     * - 停止后自动解锁。
     * @return 是否因为对齐实际角色而刷新了界面
     */
    private fun applyRoleLock(running: Boolean): Boolean {
        val group = findViewById<RadioGroup>(R.id.role) ?: return false
        val s = LinkBus.status
        var roleChanged = false
        if (running) {
            val actual = if (s.role == Role.RECEIVER) "receiver" else "sender"
            if (uiRole != actual) {
                uiRole = actual
                roleChanged = true
            }
            val targetId = if (actual == "receiver") R.id.role_receive else R.id.role_send
            if (group.checkedRadioButtonId != targetId) {
                uiBinding = true
                try {
                    group.check(targetId)
                } finally {
                    uiBinding = false
                }
            }
        }
        group.alpha = if (running) 0.7f else 1f
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i) ?: continue
            child.isEnabled = !running
            child.isClickable = !running
        }
        if (roleChanged) refreshRoleUi()
        return roleChanged
    }

    // ---------------------------------------------------------------- 首次启动 3 步向导
    /** 向导弹窗仍在显示时的刷新回调（授权状态变化后重建当前步骤） */
    private var onboardingRefresh: (() -> Unit)? = null

    /** 首次启动弹出 3 步向导；完成或跳过后写入标记，不再出现 */
    private fun maybeShowOnboarding() {
        if (isFinishing || isDestroyed) return
        if (Prefs.onboardDone(this)) return
        try {
            showOnboardingDialog()
        } catch (t: Throwable) {
            Log.w(TAG, "onboarding dialog failed", t)
        }
    }

    /**
     * 3 步向导：
     * 1) 选角色（发送端 / 接收端）；
     * 2) 按角色串联必做授权（定位权限 → 接收端的模拟位置授权，可改用 Root）；
     * 3) 选连接方式（局域网推荐 / 安卓蓝牙 / 通用蓝牙 BLE）。
     */
    private fun showOnboardingDialog() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        var step = 1
        var chosenRole = if (restoreLastRole() == "receiver") "receiver" else "sender"
        var chosenLink = Prefs.loadLink(this).ifBlank { "udp" }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(16), px(20), px(8))
        }
        val scroll = android.widget.ScrollView(this).apply { addView(container) }

        lateinit var dialog: AlertDialog

        fun heading(text: String) {
            container.addView(TextView(this).apply {
                this.text = text
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setPadding(0, px(8), 0, px(2))
            })
        }

        fun para(text: String, warn: Boolean = false) {
            container.addView(TextView(this).apply {
                this.text = text
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, if (warn) R.color.warn else R.color.text_secondary))
                setLineSpacing(px(2).toFloat(), 1f)
                setPadding(0, px(4), 0, px(4))
            })
        }

        fun optionRow(title: String, desc: String, selected: Boolean, onClick: () -> Unit): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(14), px(12), px(14), px(12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(10) }
                setBackgroundResource(if (selected) R.drawable.bg_option_selected else R.drawable.bg_option_normal)
                isClickable = true
                setOnClickListener { onClick() }
            }
            UiFx.attachPress(row)
            row.addView(TextView(this).apply {
                text = title
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, if (selected) R.color.brand else R.color.text_primary))
            })
            row.addView(TextView(this).apply {
                text = desc
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                setPadding(0, px(4), 0, 0)
                setLineSpacing(px(2).toFloat(), 1f)
            })
            return row
        }

        fun render() {
            container.removeAllViews()
            container.addView(TextView(this).apply {
                text = "新手引导 · 第 $step / 3 步"
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.brand))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            when (step) {
                1 -> {
                    heading("这台设备是哪一端？")
                    para("选好后界面只显示这一端需要的东西，另一端的设置会自动收起，随时可在首页顶部切换。")
                    container.addView(optionRow(
                        "发送端（手机有 GPS）", "把这台设备的位置发出去，给接收端注入使用",
                        chosenRole == "sender"
                    ) { chosenRole = "sender"; render() })
                    container.addView(optionRow(
                        "接收端（车机 / 平板）", "接收另一台设备的定位，注入给导航 / 地图使用",
                        chosenRole == "receiver"
                    ) { chosenRole = "receiver"; render() })
                }
                2 -> {
                    heading("完成必需的授权")
                    para("授权完成后回到本向导状态会自动刷新；也可以稍后在首页「开始前检查」里一键修复。")
                    val permOk = hasLocationPermission()
                    container.addView(optionRow(
                        if (permOk) "① 精确定位权限 · 已完成" else "① 精确定位权限 · 待授权",
                        if (permOk) "已获得精确定位权限"
                        else "发送与接收都需要精确定位；点这里弹出系统授权框",
                        permOk
                    ) {
                        if (!permOk) withPermission { onboardingRefresh?.invoke() }
                    })
                    if (chosenRole == "receiver") {
                        val mockOk = mockAccessOk()
                        container.addView(optionRow(
                            if (mockOk) "② 模拟位置授权 · 已完成" else "② 模拟位置授权 · 待授权",
                            if (mockOk) "本应用已是模拟位置信息应用"
                            else "点这里跳到开发者选项 → 选择模拟位置信息应用（已 Root 可稍后在「授权」页用 Root 注入免开发者选项）",
                            mockOk
                        ) {
                            if (!mockOk) act("mock")
                        })
                    } else {
                        container.addView(optionRow(
                            "② 无需模拟位置授权", "发送端只负责采集并发送位置，不需要开发者选项",
                            true
                        ) {})
                    }
                }
                else -> {
                    heading("两台设备怎么连接？")
                    para("两端选同一种连接方式。局域网最简单：连同一个 Wi-Fi 或热点即可。")
                    container.addView(optionRow(
                        "局域网（推荐）", "同一 Wi-Fi 或热点，两端填相同房间码；跨设备最稳",
                        chosenLink == "udp"
                    ) { chosenLink = "udp"; render() })
                    container.addView(optionRow(
                        "安卓蓝牙", "两台都是安卓，配对后直连，不需要网络",
                        chosenLink == "rfcomm"
                    ) { chosenLink = "rfcomm"; render() })
                    container.addView(optionRow(
                        "通用蓝牙 BLE", "iPhone / 鸿蒙等作为发送端时选它（安卓接收端选此项）",
                        chosenLink == "ble"
                    ) { chosenLink = "ble"; render() })
                    para("完成后会保存角色与连接方式，进入首页按提示即可开始。", warn = false)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).text = if (step == 3) "完成" else "下一步"
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).text = if (step == 3) "跳过" else "跳过引导"
        }

        dialog = AlertDialog.Builder(this)
            .setView(scroll)
            .setCancelable(false)
            .setPositiveButton("下一步", null)
            .setNegativeButton("跳过引导") { _, _ ->
                Prefs.setOnboardDone(this, true)
                toast("可随时在首页「开始前检查」与「授权」页完成设置")
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (step < 3) {
                    step += 1
                    render()
                } else {
                    finishOnboarding(chosenRole, chosenLink, dialog)
                }
            }
            render()
        }
        onboardingRefresh = {
            if (dialog.isShowing) {
                try { render() } catch (_: Throwable) {}
            }
        }
        dialog.setOnDismissListener { onboardingRefresh = null }
        dialog.show()
    }

    /** 向导完成：保存角色与连接方式并立即反映到主界面 */
    private fun finishOnboarding(role: String, link: String, dialog: AlertDialog) {
        Prefs.setOnboardDone(this, true)
        uiRole = role
        Prefs.saveLastRole(this, if (role == "receiver") Role.RECEIVER.name else Role.SENDER.name)
        uiBinding = true
        try {
            findViewById<RadioGroup>(R.id.role).check(if (role == "receiver") R.id.role_receive else R.id.role_send)
            findViewById<RadioGroup>(R.id.mode).check(
                when (link) {
                    "rfcomm" -> R.id.mode_bt
                    "ble" -> R.id.mode_ble
                    else -> R.id.mode_lan
                }
            )
        } finally {
            uiBinding = false
        }
        Prefs.saveLink(this, link)
        useBt = link != "udp"
        Prefs.saveUseBt(this, useBt)
        applyModeUi(link)
        refreshRoleUi()
        publishConfig()
        try { dialog.dismiss() } catch (_: Throwable) {}
        toast(if (role == "receiver") "已设为接收端：按首页提示完成检查即可开始接收" else "已设为发送端：按首页提示即可开始发送")
    }

    // ---------------------------------------------------------------- 权限引导
    /**
     * 首次打开主动申请定位权限。
     *
     * 只主动弹一次（Prefs 记标记）：用户拒绝后不再每次冷启动都弹窗打断，
     * 改为由首页的权限引导条 + 待办步骤按需再次申请。Android 6.0 以下定位权限
     * 是安装时授予，不会走到这里。
     */
    /**
     * 首次打开一次性把需要的权限申请到位：
     *  1) 先弹系统运行时权限框：精确定位 + 粗略定位（Android 13+ 一并申请通知权限，用于保活通知）；
     *  2) 权限弹窗回来后（permLauncher 回调）或本就有定位权限时，若悬浮窗权限未授予，再弹说明引导去系统页开启悬浮窗。
     *
     * 只主动引导一轮（Prefs 记标记）：之后不每次启动打扰，缺权限时由首页引导条提醒。
     */
    private fun maybeRequestLocationOnFirstLaunch() {
        renderPermissionBanner()
        val firstLocation = !Prefs.wasLocationAsked(this)
        if (firstLocation) {
            Prefs.setLocationAsked(this, true)
            // 同步置位：onResume 的状态刷新先于下面的 post 执行，提前标记「正在发起首次权限请求」，
            // 避免此时被误判成「被系统永久禁止弹窗」而闪出横幅
            val needLoc = !hasLocationPermission()
            val needNotif = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            if (needLoc || needNotif) firstLaunchRequestInFlight = true
            window.decorView.post {
                if (isFinishing || isDestroyed) return@post
                val list = ArrayList<String>()
                if (needLoc) {
                    list.add(Manifest.permission.ACCESS_FINE_LOCATION)
                    list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
                }
                if (needNotif) list.add(Manifest.permission.POST_NOTIFICATIONS)
                if (list.isNotEmpty()) {
                    pendingAction = null
                    firstLaunchRequestInFlight = true
                    permLauncher.launch(list.toTypedArray())
                } else {
                    // 定位与通知都已具备（例如安装时授予），直接走悬浮窗引导
                    firstLaunchRequestInFlight = false
                    maybePromptOverlayPermission()
                }
            }
            return
        }
        renderPermissionBanner()
    }

    /** 首次/引导链里提示用户授予悬浮窗权限（悬浮窗权限不能用运行时弹窗授予，必须跳系统设置页） */
    private fun maybePromptOverlayPermission() {
        renderPermissionBanner()
        if (OverlayHud.canDraw(this) || Prefs.wasOverlayAsked(this)) return
        if (isFinishing || isDestroyed) return
        Prefs.setOverlayAsked(this, true)
        try {
            AlertDialog.Builder(this)
                .setTitle("开启悬浮窗保活权限")
                .setMessage("定位和通知权限已处理。为了退到后台后仍能持续定位并显示保活悬浮窗，还需要开启「显示在其他应用上层」（悬浮窗）权限。\n\n点「去开启」跳转到系统设置，找到本应用并允许即可。")
                .setPositiveButton("去开启") { _, _ ->
                    try {
                        requestOverlayPermission()
                    } catch (_: Throwable) {
                        toast("请在系统设置 → 应用 → 特殊权限里允许悬浮窗")
                    }
                }
                .setNegativeButton("暂不开启", null)
                .show()
        } catch (t: Throwable) {
            // 弹窗失败兜底：只通过顶部引导条提示，不影响使用
            Log.w(TAG, "overlay prompt dialog failed", t)
        }
    }

    /** 悬浮窗权限引导说明（供测试或内部直接调用跳系统页） */
    private fun openOverlaySettings() {
        requestOverlayPermission()
    }

    /** 用户点了「不再询问 / 禁止」：系统不会再弹框，只能引导去应用设置里手动开启 */
    private fun locationPermanentlyDenied(): Boolean =
        !hasLocationPermission() && Prefs.wasLocationAsked(this) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !ActivityCompat.shouldShowRequestPermissionRationale(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            )

    private fun onPermissionBannerClick() {
        if (!hasLocationPermission()) {
            if (locationPermanentlyDenied()) {
                toast("请在应用设置 → 权限 → 位置信息里选择「允许」")
                openAppSettings()
            } else {
                withPermission { publishChecks() }
            }
            return
        }
        // 定位已具备但悬浮窗未授予：引导去开启悬浮窗
        if (!OverlayHud.canDraw(this)) {
            Prefs.setOverlayAsked(this, true)
            requestOverlayPermission()
            return
        }
        publishChecks()
    }

    /**
     * 首页权限引导条：普通未授权统一由「开始前检查」第 1 项引导（点击直接弹系统权限框），
     * 不再重复挂横幅；只有定位权限被系统「不再询问」永久拒绝、必须去系统设置手动开启时，
     * 才显示这条醒目的横幅。
     */
    private fun renderPermissionBanner() {
        val banner = findViewById<LinearLayout>(R.id.perm_banner) ?: return
        val show = !hasLocationPermission() && !firstLaunchRequestInFlight && locationPermanentlyDenied()
        banner.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        findViewById<TextView>(R.id.perm_banner_text)?.text =
            "定位权限已被系统禁止弹窗：可浏览界面，但共享和接收都需要它。请点右侧到应用设置里开启。"
        findViewById<Button>(R.id.perm_banner_btn)?.text = "去设置"
    }

    /** 保活所需的后台权限是否已就绪：电池优化白名单 + 后台定位（低版本无此两项要求时恒就绪） */
    private fun keepPermissionsReady(): Boolean =
        isIgnoringBattery() && hasBackgroundLocation()

    /**
     * 「开始前检查」三行：
     *  1 定位权限、2 模拟位置授权（接收端必需）为必选项；3 后台保活为可选项。
     *  折叠与「还差 N 项」只看必选项：权限给齐后不再因保活开关没开而卡住折叠或显示「去开启」。
     */
    private fun renderStepCard() {
        val receiver = uiRole == "receiver"
        val permOk = hasLocationPermission()
        val mockOk = mockAccessOk()
        val envOk = keepPermissionsReady()
        renderStep(
            R.id.step_perm_dot, R.id.step_perm_hint, R.id.step_perm_btn,
            ok = permOk, optional = false, number = "1",
            done = "已授权", todo = "去授权",
            hint = if (permOk) "已获得精确定位权限" else "共享与接收都需要精确定位权限"
        )
        renderStep(
            R.id.step_mock_dot, R.id.step_mock_hint, R.id.step_mock_btn,
            ok = mockOk, optional = !receiver, number = "2",
            done = "已授权",
            todo = if (receiver) "去设置" else "可跳过",
            hint = when {
                mockOk && Prefs.loadRootEnabled(this) && RootHelper.isGranted() -> "已授权（Root 注入模式，无需开发者选项）"
                mockOk -> "本应用已是模拟位置信息应用"
                receiver -> "接收端必需：在开发者选项里选择本应用为模拟位置应用"
                else -> "仅接收端必需；只做发送端可跳过"
            },
            // 发送端未授权时不给出可点的「去设置」按钮，避免误导发送端用户去开模拟位置
            btnEnabled = !mockOk && receiver
        )
        // 后台保活三态：已开开关 / 权限已就绪但开关未开（可直接一键开启） / 权限未就绪
        renderStep(
            R.id.step_keep_dot, R.id.step_keep_hint, R.id.step_keep_btn,
            ok = keepAlive || envOk, optional = true, number = "3",
            done = if (keepAlive) "已开启" else "开启保活", todo = "去开启",
            hint = when {
                keepAlive -> "后台保活已开启" + if (OverlayHud.canDraw(this)) "（退后台显示悬浮窗）" else "（未授悬浮窗权限，仅靠通知保活）"
                envOk -> "保活权限已就绪（后台定位与电池白名单已允许），可一键开启保活"
                else -> "可选：需允许后台定位并关闭电池优化，防息屏后被清理"
            },
            btnEnabled = if (keepAlive) false else true
        )

        // 必选完成判定：只含定位权限 +（接收端时）模拟位置
        val requiredOk = permOk && (!receiver || mockOk)
        val pending = (if (permOk) 0 else 1) + (if (receiver && !mockOk) 1 else 0)
        if (requiredOk && !lastStepAllOk) stepUserCollapsed = null
        lastStepAllOk = requiredOk
        applyStepCardState(requiredOk, pending, keepAlive)
        updateStepFixUi()
    }

    /** 「一键修复」当前待执行的动作：未完成项变化时重新计算 */
    private var stepFixAction: (() -> Unit)? = null

    /**
     * 开始前检查的「一键修复」：
     * - 明确写出当前卡住的原因（缺定位权限 / 缺模拟位置授权）；
     * - 右侧只给一个可点按钮，点了直接做对应的事（弹权限框 / 跳模拟位置设置 / 用 Root 代授权）。
     * 必选项完成 + 保活开启后整条隐藏。
     */
    private fun updateStepFixUi() {
        val fixText = findViewById<TextView>(R.id.step_fix_text) ?: return
        val btn = findViewById<Button>(R.id.btn_step_fix) ?: return
        val receiver = uiRole == "receiver"
        val permOk = hasLocationPermission()
        val mockOk = mockAccessOk()
        var cause = ""
        var label = ""
        var action: (() -> Unit)? = null
        when {
            !permOk -> {
                cause = "待修复：还没有授予「精确定位」权限，点右侧按钮会弹出系统授权框。"
                label = "一键授权定位"
                action = { onPermissionBannerClick() }
            }
            receiver && !mockOk -> {
                if (Prefs.loadRootEnabled(this) && RootHelper.isGranted()) {
                    cause = "待修复：已获得 Root 权限，但还没有用它打开模拟位置。"
                    label = "用 Root 一键授权"
                    action = { rootGrantMockOnce() }
                } else {
                    cause = "待修复：还没有把本应用设为「模拟位置信息应用」。"
                    label = "去选择模拟位置应用"
                    action = { act("mock") }
                }
            }
        }
        stepFixAction = action
        if (action == null) {
            if (fixText.visibility != View.GONE) fixText.visibility = View.GONE
            if (btn.visibility != View.GONE) btn.visibility = View.GONE
            return
        }
        if (fixText.text.toString() != cause) fixText.text = cause
        if (btn.text.toString() != label) btn.text = label
        if (fixText.visibility != View.VISIBLE) fixText.visibility = View.VISIBLE
        if (btn.visibility != View.VISIBLE) btn.visibility = View.VISIBLE
    }

    private fun runStepFix() {
        val action = stepFixAction
        if (action == null) {
            toast("当前没有需要修复的项目")
            return
        }
        action()
    }

    /** 已获 Root 时的一键修复：用 Root 直接授予模拟位置权限，不再跳开发者选项 */
    private fun rootGrantMockOnce() {
        toast("正在用 Root 授权模拟位置…")
        thread {
            val ok = try {
                RootOps.grantMockLocation(packageName, 5_000L) == true
            } catch (_: Throwable) {
                false
            }
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (ok) {
                    LinkBus.log("已用 Root 授予模拟位置权限（一键修复）")
                    toast("已用 Root 授予模拟位置权限")
                } else {
                    toast("Root 授权模拟位置失败：请到「授权」页 → Root 注入卡片重新检测授权")
                }
                refreshRootUi()
                publishChecks()
                renderStepCard()
                renderHeroSteps()
            }
        }
    }

    /** 应用「开始前检查」折叠状态与摘要徽章 */
    private fun applyStepCardState(requiredOk: Boolean, pending: Int, keepOn: Boolean) {
        val body = findViewById<LinearLayout>(R.id.step_body) ?: return
        val collapsed = requiredOk && (stepUserCollapsed ?: true)
        val showBody = !collapsed
        if ((body.visibility == View.VISIBLE) != showBody) {
            UiFx.expand(body, showBody)
        }
        findViewById<TextView>(R.id.step_summary)?.apply {
            text = when {
                !requiredOk -> "还差 $pending 项"
                keepOn -> "全部完成"
                else -> "已就绪"
            }
            setTextColor(ContextCompat.getColor(context, if (requiredOk) R.color.ok else R.color.warn))
            setBackgroundResource(if (requiredOk) R.drawable.bg_tag_ok else R.drawable.bg_tag_warn)
        }
        findViewById<TextView>(R.id.step_arrow)?.apply {
            visibility = if (requiredOk) View.VISIBLE else View.GONE
            text = if (collapsed) "展开 ▾" else "收起 ▴"
        }
    }

    /** 点击「开始前检查」标题：必选完成即可展开/收起 */
    private fun toggleStepCard() {
        val receiver = uiRole == "receiver"
        val requiredOk = hasLocationPermission() && (!receiver || mockAccessOk())
        if (!requiredOk) {
            toast("还有必查权限未完成；完成后会自动折叠")
            return
        }
        stepUserCollapsed = !(stepUserCollapsed ?: true)
        renderStepCard()
    }

    /** 后台保活步骤按钮：权限齐了直接打开保活开关；权限未齐跳授权页去开后台/电池权限 */
    private fun onKeepAliveStepClick() {
        if (keepAlive) return
        if (keepPermissionsReady()) {
            setKeepAlive(true)
            renderStepCard()
            publishChecks()
            toast("已开启后台保活")
        } else {
            showPage("access")
            toast("请先在「授权」页允许后台定位与电池优化")
        }
    }

    private fun renderStep(
        dotId: Int, hintId: Int, btnId: Int,
        ok: Boolean, optional: Boolean, number: String,
        done: String, todo: String, hint: String,
        btnEnabled: Boolean = !ok
    ) {
        val ctx = this
        findViewById<TextView>(dotId)?.apply {
            val before = text.toString()
            val after = if (ok) "✓" else number
            text = after
            // 步骤从「待办」变成「已完成」时弹一下圆点，给用户明确的完成反馈
            if (before != after && ok) UiFx.pulse(this)
            when {
                ok -> {
                    setBackgroundResource(R.drawable.bg_step_dot_ok)
                    setTextColor(ContextCompat.getColor(ctx, R.color.ok))
                }
                optional -> {
                    setBackgroundResource(R.drawable.bg_step_dot_idle)
                    setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                }
                else -> {
                    setBackgroundResource(R.drawable.bg_step_dot)
                    setTextColor(ContextCompat.getColor(ctx, R.color.brand))
                }
            }
        }
        findViewById<TextView>(hintId)?.text = hint
        findViewById<Button>(btnId)?.apply {
            text = if (ok) done else todo
            isEnabled = btnEnabled
            alpha = if (btnEnabled) 1f else 0.6f
        }
    }

    /** 主状态卡里的进度提示：还差几步 / 已就绪 / 运行中 */
    private fun renderHeroSteps() {
        val s = LinkBus.status
        val missing = ArrayList<String>()
        if (!hasLocationPermission()) missing.add("定位权限")
        if (uiRole == "receiver" && !mockAccessOk()) missing.add("模拟位置授权")
        val text = when {
            s.running && s.role == Role.RECEIVER ->
                (if (s.bridging) "断链保持中 · 5 秒内维持最后位置"
                else "接收通道运行中 · 注入档案：${profileLabel()}") + " · 先停止才能切换角色"
            s.running ->
                "正在采集并广播本机定位 · ${currentLinkLabel()} · 先停止才能切换角色"
            missing.isEmpty() -> "已就绪 · 点下方按钮即可开始"
            else -> "还差 ${missing.size} 步：${missing.joinToString("、")}"
        }
        val tv = findViewById<TextView>(R.id.hero_steps) ?: return
        if (tv.text.toString() != text) tv.text = text
    }

    private fun currentLinkLabel(): String = when (currentLink()) {
        "rfcomm" -> "安卓蓝牙"
        "ble" -> "通用蓝牙 BLE"
        else -> "局域网 UDP"
    }

    // ---------------------------------------------------------------- 注入档案
    private fun profileLabel(): String = InjectionProfile.of(Prefs.loadInjectProfile(this)).label

    /**
     * 2 列网格动态生成注入档案卡片。
     *
     * 用代码生成而不是写死在 XML：横竖屏两套布局只需要一个容器 id，
     * 后续档案增删也不用同步改两份布局。
     */
    private fun buildProfileList() {
        val host = findViewById<LinearLayout>(R.id.profile_list) ?: return
        host.removeAllViews()
        val dp = resources.displayMetrics.density
        val all = InjectionProfile.values().toList()
        var row: LinearLayout? = null
        all.forEachIndexed { index, p ->
            if (index % 2 == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (8 * dp).toInt() }
                }
                host.addView(row)
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = if (index % 2 == 0) (8 * dp).toInt() else 0
                }
                setPadding((12 * dp).toInt(), (11 * dp).toInt(), (12 * dp).toInt(), (11 * dp).toInt())
                minimumHeight = (104 * dp).toInt()
                tag = p.key
                isClickable = true
                setOnClickListener { act("profile", JSONObject().put("key", p.key)) }
            }
            UiFx.attachPress(card)
            val title = TextView(this).apply {
                text = p.label
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            }
            val desc = TextView(this).apply {
                text = p.desc
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                setLineSpacing(2f * dp, 1f)
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            card.addView(title)
            card.addView(desc)
            row?.addView(card)
        }
        // 奇数个档案时补一个占位，避免最后一张卡被拉成整行
        if (all.size % 2 == 1) {
            row?.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })
        }
        profileSig = ""
        syncProfileUi()
    }

    private fun syncProfileUi() {
        val host = findViewById<LinearLayout>(R.id.profile_list) ?: return
        val cur = Prefs.loadInjectProfile(this)
        val s = LinkBus.status
        val sig = "$cur|${s.running}|${s.injectProfile}"
        if (sig != profileSig) {
            profileSig = sig
            for (i in 0 until host.childCount) {
                val row = host.getChildAt(i) as? LinearLayout ?: continue
                for (j in 0 until row.childCount) {
                    val card = row.getChildAt(j) as? LinearLayout ?: continue
                    val key = card.tag as? String ?: continue
                    val selected = key == cur
                    card.isSelected = selected
                    card.setBackgroundResource(
                        if (selected) R.drawable.bg_option_selected else R.drawable.bg_option_normal
                    )
                    for (k in 0 until card.childCount) {
                        val tv = card.getChildAt(k) as? TextView ?: continue
                        tv.setTextColor(
                            ContextCompat.getColor(
                                this,
                                when {
                                    k == 0 && selected -> R.color.brand
                                    k == 0 -> R.color.text_primary
                                    else -> R.color.text_secondary
                                }
                            )
                        )
                    }
                }
            }
        }
        val stateText = when {
            s.running && s.role == Role.RECEIVER ->
                "当前生效：${profileLabel()}" + if (s.injectProfile.isNotBlank()) "（运行中：${s.injectProfile}）" else ""
            else -> "当前选择：${profileLabel()}（仅接收端生效，开始接收后应用）"
        }
        val stateView = findViewById<TextView>(R.id.profile_state) ?: return
        if (stateView.text.toString() != stateText) stateView.text = stateText
    }

    /** 切换注入档案：先落盘，接收运行中则通知服务热重载 provider */
    private fun selectProfile(key: String) {
        val p = InjectionProfile.of(key)
        Prefs.saveInjectProfile(this, p.key)
        LinkBus.log("注入档案已切换为「${p.label}」")
        profileSig = ""
        syncProfileUi()
        if (LinkBus.status.running && LinkBus.status.role == Role.RECEIVER) {
            ReceiveService.setProfile(this, p.key)
            toast("正在切换注入档案：${p.label}")
        } else {
            toast("注入档案：${p.label}")
        }
    }

    // ---------------------------------------------------------------- 诊断报告
    /**
     * 环境体检：静态探测 + （未运行时）模拟位置动态写入自检。
     *
     * 动态自检会临时顶替系统 provider 再撤销，所以只在没有接收/发送任务时执行；
     * 整个过程放在后台线程，避免 Binder 调用卡住主线程。
     */
    private fun runDiagnostics() {
        if (diagRunning) return
        diagRunning = true
        findViewById<Button>(R.id.btn_diag_run)?.isEnabled = false
        findViewById<Button>(R.id.btn_diag_copy)?.isEnabled = false
        findViewById<Button>(R.id.btn_diag_share)?.isEnabled = false
        findViewById<TextView>(R.id.diag_summary)?.text = "正在体检，请稍候…"
        findViewById<TextView>(R.id.diag_detail)?.visibility = View.GONE
        val app = applicationContext
        val statusSnapshot = LinkBus.status
        thread {
            var merged: DeviceDiagnostics.Report? = null
            var text: String
            try {
                val base = DeviceDiagnostics.inspect(app)
                val running = statusSnapshot.running || LinkBus.status.running
                val slot = if (!running) {
                    DeviceDiagnostics.slotTest(app, InjectionProfiles.load(app))
                } else {
                    emptyList()
                }
                val extra = if (running) {
                    "接收/发送运行中，已跳过动态写入自检（停止任务后可重试）"
                } else {
                    slot.joinToString("\n") { DeviceDiagnostics.lineOf(it) }
                }
                val items = base.items + slot
                val ok = items.count { it.status == DeviceDiagnostics.Status.OK }
                val warn = items.count { it.status == DeviceDiagnostics.Status.WARN }
                val bad = items.count { it.status == DeviceDiagnostics.Status.BAD }
                merged = base.copy(
                    items = items,
                    okCount = ok,
                    warnCount = warn,
                    badCount = bad,
                    summary = when {
                        bad > 0 -> "发现 $bad 项异常、$warn 项需注意"
                        warn > 0 -> "$warn 项需注意，其余 $ok 项就绪"
                        else -> "全部 $ok 项检查通过"
                    }
                )
                text = DeviceDiagnostics.format(app, merged, LinkBus.status, extra)
            } catch (t: Throwable) {
                text = "体检失败：${t.message ?: t.javaClass.simpleName}"
            }
            uiHandler.post {
                diagRunning = false
                if (isFinishing || isDestroyed) return@post
                lastDiagReport = merged
                lastDiagText = text
                findViewById<Button>(R.id.btn_diag_run)?.isEnabled = true
                findViewById<Button>(R.id.btn_diag_copy)?.isEnabled = text.isNotBlank()
                findViewById<Button>(R.id.btn_diag_share)?.isEnabled = text.isNotBlank()
                val kb = text.toByteArray(Charsets.UTF_8).size / 1024.0
                val sizeText = if (text.isNotBlank()) " · 报告 %.1f KB".format(java.util.Locale.US, kb) else ""
                findViewById<TextView>(R.id.diag_summary)?.text = (merged?.summary ?: text) + sizeText
                findViewById<TextView>(R.id.diag_detail)?.apply {
                    val wasHidden = visibility != View.VISIBLE
                    visibility = View.VISIBLE
                    this.text = text
                    if (wasHidden) UiFx.popIn(this)
                }
            }
        }
    }

    private fun shareDiagReport() {
        if (lastDiagText.isBlank()) return toast("请先点击「开始体检」")
        // 旧实现把 FileProvider 的 .txt 塞进 EXTRA_STREAM 且 EXTRA_TEXT 截断到 3000 字，
        // 分享出去的文本不完整、部分接收方还直接失败。现在让用户明确选择导出方式：
        // 保存为 .txt（完整内容写到用户选的目录）或分享纯文本（完整内容，不截断、不带附件流）。
        AlertDialog.Builder(this)
            .setTitle("导出 / 分享诊断报告")
            .setItems(arrayOf("保存为 .txt 文件（推荐，完整内容）", "以纯文本分享完整内容")) { _, which ->
                if (which == 0) {
                    try {
                        startActivityForResult(
                            ReportExport.createDocumentIntent(ReportExport.fileName("gnsslink-diag-report")),
                            REQ_SAVE_DIAG
                        )
                    } catch (t: Throwable) {
                        exportDiagCopyFallback("系统不支持保存文件")
                    }
                } else {
                    try {
                        startActivity(Intent.createChooser(
                            ReportExport.shareTextIntent("GNSS Link 设备诊断报告", lastDiagText),
                            "分享诊断报告"
                        ))
                    } catch (t: Throwable) {
                        exportDiagCopyFallback("分享失败")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 导出 / 分享都走不通时，至少把完整报告复制到剪贴板并告知 */
    private fun exportDiagCopyFallback(prefix: String) {
        try {
            copyText(lastDiagText)
            toast("$prefix，已把完整报告复制到剪贴板")
        } catch (_: Throwable) {
            toast("$prefix，导出未完成")
        }
    }

    // ---------------------------------------------------------------- 自动运行（开机自启 / 启动 App 后自动）

    /** 自动运行角色文案：接收 / 发送 */
    private fun autoRoleText(): String = if (Prefs.loadAutoRole(this) == "sender") "发送" else "接收"

    /** 刷新设置页「自动运行」卡片的当前配置摘要 */
    private fun renderAutoRunHint() {
        val v = findViewById<TextView>(R.id.autostart_hint) ?: return
        val boot = if (Prefs.loadAutoStart(this)) "已开启" else "关闭"
        val launch = if (Prefs.loadAutoLaunch(this)) "已开启" else "关闭"
        val role = if (Prefs.loadAutoRole(this) == "sender") "自动开始发送" else "自动开始接收"
        v.text = "当前设置：开机自启 $boot · 启动 App 后自动运行 $launch · 自动运行角色：$role。" +
            "自动运行使用已保存的连接参数（端口 / 房间码 / 传输方式）；Android 14+ 开机自启需把定位权限设为「始终允许」。"
    }

    /**
     * 启动 App 后自动运行：冷启动进入首页后按「自动运行角色」自动调用 start(role)。
     * 已在运行 / 缺定位权限 / 接收端缺模拟位置授权 / RFCOMM 未选蓝牙设备时只写日志并提示，不强行启动。
     */
    private fun maybeAutoStartOnLaunch() {
        if (!Prefs.loadAutoLaunch(this)) return
        if (LinkBus.status.running) return
        val role = Prefs.loadAutoRole(this)
        val isReceiver = role == "receiver"
        val what = if (isReceiver) "接收" else "发送"
        if (!hasLocationPermission()) {
            LinkBus.log("启动后自动开始${what}已跳过：缺少定位权限")
            toast("自动开始${what}已跳过：请先授予定位权限")
            return
        }
        if (isReceiver && !mockAccessOk()) {
            LinkBus.log("启动后自动开始接收已跳过：模拟位置授权未就绪")
            toast("自动开始接收已跳过：请先授予模拟位置权限或启用 Root 注入")
            return
        }
        if (!isReceiver && Prefs.loadLink(this) == "rfcomm" && btMac.isBlank()) {
            LinkBus.log("启动后自动开始发送已跳过：未选择蓝牙接收设备")
            toast("自动开始发送已跳过：请先在连接页选择蓝牙设备")
            return
        }
        LinkBus.log("启动后自动开始${what}（设置：启动 App 后自动运行 · 自动开始${what}）")
        start(role)
    }

    /** 设置页「上次发送端」文案：只在内容变化时更新，避免 10Hz 状态流里反复写控件 */
    private fun renderAutoReconnect(force: Boolean = false) {
        val last = Prefs.loadLastSender(this)
        val on = Prefs.loadAutoReconnect(this)
        val recent = Prefs.loadRecentHosts(this)
        val shown = "$last|$on|${recent.joinToString(",")}"
        if (!force && shown == lastSenderShown) return
        lastSenderShown = shown
        findViewById<TextView>(R.id.last_sender)?.text = when {
            last.isBlank() -> "上次发送端：暂无记录"
            on -> "上次发送端：$last（启动接收时优先直连）"
            else -> "上次发送端：$last（自动重连已关闭）"
        }
        findViewById<TextView>(R.id.recent_hosts)?.text =
            if (recent.isEmpty()) "历史设备：暂无（成功连接过的设备会记在这里）"
            else "历史设备（最近 ${recent.size} 台）：" + recent.joinToString(" · ")
        findViewById<Button>(R.id.btn_clear_last_sender)?.isEnabled = last.isNotBlank()
    }

    /** 链路三态：udp / rfcomm / ble。只有 RFCOMM 需要选对端设备 */
    private fun applyModeUi(link: String) {
        val rfcomm = link == "rfcomm"
        // layout / layout-land 是两套文件，容易出现某个控件只在一套里存在。
        // 这里一律安全调用：缺控件就跳过，绝不能因为一个控件缺失把整个界面搞成不响应。
        findViewById<LinearLayout>(R.id.bt_row)?.visibility =
            if (rfcomm) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.btn_pick_bt)?.visibility =
            if (rfcomm) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.link_transport)?.text = when (link) {
            "rfcomm" -> "蓝牙 RFCOMM"
            "ble" -> "蓝牙 BLE（iPhone 可连）"
            else -> "UDP / " + (findViewById<EditText>(R.id.port)?.text?.toString() ?: "")
        }
        val receiving = uiRole == "receiver"
        findViewById<TextView>(R.id.link_hint)?.text = when (link) {
            "ble" -> when {
                Build.VERSION.SDK_INT < BleServer.MIN_SDK ->
                    "本机系统低于 Android 5.0，不支持 BLE，启动时会自动改用安卓蓝牙。"
                receiving ->
                    "iPhone 打开发送端后能搜到 GNSSLink，选中即可；安卓手机也能当发送端连进来。"
                else ->
                    "iPhone 打开接收端后会自动连上这台手机，不用选设备。"
            }
            "rfcomm" -> if (receiving)
                "只能和安卓发送端互连，iPhone 连不上。"
            else
                "需要先在下面选一台已配对的安卓接收端。"
            else -> "同一 Wi-Fi 下延迟最低，两端填相同房间码。"
        }
    }

    private fun currentLink(): String =
        when (findViewById<RadioGroup>(R.id.mode).checkedRadioButtonId) {
            R.id.mode_bt -> "rfcomm"
            R.id.mode_ble -> "ble"
            else -> "udp"
        }

    private fun showUpdateDialog(tag: String, latest: String, sizeMb: Double) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("发现新版本 v" + latest)
            .setMessage("安装包 %.1f MB，下载后可直接覆盖安装。".format(sizeMb))
            .setPositiveButton("立即更新") { _, _ -> act("download-update") }
            .setNeutralButton("跳过此版本") { _, _ ->
                act("skip-version", JSONObject().put("tag", tag))
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    /** 授权项状态：已完成用绿色，未完成用警示橙，比一片灰色更容易扫到待办 */
    /** 授权项状态：已完成用绿色，未完成用警示橙，比一片灰色更容易扫到待办 */
    private fun mark(id: Int, ok: Boolean) {
        findViewById<TextView>(id).apply {
            text = if (ok) "已就绪" else "待设置"
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (ok) R.color.ok else R.color.warn
                )
            )
        }
    }

    /**
     * 按省市动态生成预设地点按钮。
     *
     * 每个地点一格按钮，点击即持续注入该坐标；再点一次停止。
     * 用代码生成而不是在 XML 里写死，是因为地点集合后续可能增删，
     * 且横竖屏两套布局不必各维护一份。
     */
    private fun buildPresetList() {
        val host = findViewById<LinearLayout>(R.id.preset_list)
        host.removeAllViews()
        val dp = resources.displayMetrics.density

        for ((province, list) in Presets.byProvince) {
            val title = TextView(this).apply {
                text = province
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 12f
                setPadding(0, (10 * dp).toInt(), 0, (4 * dp).toInt())
            }
            host.addView(title)

            // 每行两个按钮，窄屏也不会把地名挤断
            var row: LinearLayout? = null
            list.forEachIndexed { i, place ->
                if (i % 2 == 0) {
                    row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    }
                    host.addView(row)
                }
                val active = isInjecting(place)
                val btn = Button(this).apply {
                    text = if (active) "注入中 · ${place.name}" else place.name
                    textSize = 13f
                    isAllCaps = false
                    setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
                    minHeight = (44 * dp).toInt()
                    minWidth = 0
                    setBackgroundResource(if (active) R.drawable.bg_btn_running else R.drawable.bg_btn)
                    tag = place.key
                    isSelected = active
                    setTextColor(
                        ContextCompat.getColor(
                            context,
                            if (active) R.color.text_on_brand else R.color.text_primary
                        )
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        0, (44 * dp).toInt(), 1f
                    ).apply {
                        rightMargin = (8 * dp).toInt()
                        topMargin = (6 * dp).toInt()
                    }
                    setOnClickListener { togglePreset(place) }
                }
                row?.addView(btn)
            }
        }
        presetSig = ""          // 按钮是新建的，强制下一行把状态刷上去
        syncPresetState()

        // 日志区保留最多 500 行历史，允许竖向滚动查看（否则超出一屏就看不到了）
        findViewById<TextView>(R.id.logs).movementMethod = ScrollingMovementMethod.getInstance()
    }

    /**
     * 同步预设按钮的选中态与卡片底部的状态文字。
     *
     * 状态以服务为准（fixedName），而不是界面自己记的 key —— 服务可能被
     * 通知栏、开机自启或进程重建重新拉起，界面重进时要能对得上。
     */
    private fun syncPresetState() {
        // status 事件在注入期间是 10Hz 的，没有变化就别重复刷控件
        val s = LinkBus.status
        val sig = listOf(
            s.running, s.fixedName, s.fixedOverride,
            s.verifyAvailable, s.verifyMock, (s.verifyDeltaM * 10).toLong()
        ).joinToString("|")
        if (sig == presetSig) return
        presetSig = sig

        val list = findViewById<LinearLayout>(R.id.preset_list)
        val activeName = LinkBus.status.fixedName
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i) as? LinearLayout ?: continue
            for (j in 0 until row.childCount) {
                val btn = row.getChildAt(j) as? Button ?: continue
                val place = Presets.find(btn.tag as? String ?: "") ?: continue
                val active = isInjecting(place)
                btn.text = if (active) "注入中 · ${place.name}" else place.name
                btn.isSelected = active
                btn.setBackgroundResource(if (active) R.drawable.bg_btn_running else R.drawable.bg_btn)
                btn.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (active) R.color.text_on_brand else R.color.text_primary
                    )
                )
            }
        }
        findViewById<TextView>(R.id.preset_state).text = when {
            activeName.isEmpty() -> "未注入任何地点。点一个地点即开始持续注入，再点一次恢复接收共享坐标。"
            else -> "正在注入固定点：$activeName" +
                if (LinkBus.status.fixedOverride) "（接收已暂停，再点一次恢复接收）" else ""
        }
        renderVerifyHint(findViewById(R.id.preset_verify_hint))
    }

    /**
     * 把「注入到底有没有被系统采纳」翻成人话。
     *
     * verify 系列字段来自引擎每秒从 LocationManager 读回的值，也就是导航 App
     * 拿到的同一个值：距离注入点几十米内、且带 mock 标记，就能判定系统已经在
     * 用我们注入的位置，而不是本机 GPS。
     */
    private fun renderVerifyHint(view: TextView) {
        val s = LinkBus.status
        view.text = when {
            !s.running -> "如何判断模拟位置是否成功：先点上面的地点开始注入，再用导航软件核对蓝点坐标。"
            !s.verifyAvailable -> "正在等待系统回读定位…若一直无结果，请确认已选中本应用为模拟位置信息应用。"
            s.verifyDeltaM in 0.0..60.0 && s.verifyMock ->
                "✅ 系统回读与注入点相差 ${"%.0f".format(s.verifyDeltaM)} 米，且标记为模拟位置 —— 本机 GPS 已被顶替。"
            s.verifyDeltaM in 0.0..60.0 ->
                "系统回读已接近注入点（相差 ${"%.0f".format(s.verifyDeltaM)} 米），但未标记为模拟位置，个别 ROM 会省略该标记。"
            else ->
                "❌ 系统回读与注入点相差 ${"%.0f".format(s.verifyDeltaM)} 米，本机 GPS 可能仍在生效。"
        }
    }

    /** 当前是否正在注入这个固定点 */
    private fun isInjecting(place: PresetPlace): Boolean =
        LinkBus.status.running && LinkBus.status.fixedName == place.name

    /**
     * 切换某地点的注入状态。
     *
     * 已在注入同一个点时再点一次 = 取消，恢复接收共享端坐标；
     * 切到别的点则直接换目标，不需要用户先手动取消。
     */
    private fun togglePreset(place: PresetPlace) {
        if (isInjecting(place)) {
            if (LinkBus.status.fixedOverride) {
                ReceiveService.clearFixed(this)
                toast("已取消固定点，恢复接收共享坐标")
            } else {
                ReceiveService.clearFixed(this)
                toast("已停止注入")
            }
            return
        }
        withPermission {
            act("inject-fixed", JSONObject().put("key", place.key))
            toast(
                if (LinkBus.status.running) "固定点注入：${place.name}，接收已暂停"
                else "正在注入：${place.province} · ${place.name}"
            )
        }
    }

    private fun render(type: String, data: Any) {
        val d = data as? JSONObject
        when (type) {
            "init" -> {
                if (d == null) return
                uiBinding = true
                // 必须用 finally 复位：中途任何异常都会让 uiBinding 卡在 true，
                // 之后所有开关与角色切换都会被忽略（表现为整个界面点了没反应）
                try {
                findViewById<EditText>(R.id.sid).setText(d.optString("sid", "8888"))
                findViewById<EditText>(R.id.port).setText(d.optInt("port", Protocol.DEFAULT_PORT).toString())
                findViewById<EditText>(R.id.host).setText(d.optString("host"))
                val link = d.optString("link")
                    .ifBlank { if (d.optBoolean("useBt")) "rfcomm" else "udp" }
                findViewById<RadioGroup>(R.id.mode).check(
                    when (link) {
                        "rfcomm" -> R.id.mode_bt
                        "ble" -> R.id.mode_ble
                        else -> R.id.mode_lan
                    }
                )
                findViewById<RadioGroup>(R.id.sample).check(
                    when (d.optInt("intervalMs", Protocol.DEFAULT_INTERVAL_MS)) {
                        500 -> R.id.sample_500
                        200 -> R.id.sample_200
                        100 -> R.id.sample_100
                        else -> R.id.sample_1000
                    }
                )
                findViewById<RadioGroup>(R.id.inject).check(
                    when (d.optInt("injectMs", Protocol.DEFAULT_INJECT_MS)) {
                        1000 -> R.id.inject_1000
                        200 -> R.id.inject_200
                        else -> R.id.inject_100
                    }
                )
                val savedRole = d.optString("role", uiRole)
                uiRole = if (savedRole == "receiver") "receiver" else "sender"
                findViewById<RadioGroup>(R.id.role).check(
                    if (uiRole == "receiver") R.id.role_receive else R.id.role_send
                )
                setSwitch(R.id.autostart, d.optBoolean("autoStart"))
                setSwitch(R.id.autolaunch, d.optBoolean("autoLaunch", false))
                findViewById<RadioGroup>(R.id.auto_role)?.check(
                    if (d.optString("autoRole", "receiver") == "sender") R.id.auto_role_send else R.id.auto_role_receive
                )
                renderAutoRunHint()
                setSwitch(R.id.track_toggle, d.optBoolean("trackEnabled"))
                setSwitch(R.id.nmea, d.optBoolean("nmeaEnabled"))
                setSwitch(R.id.auto_reconnect, d.optBoolean("autoReconnect", true))
                setSwitch(R.id.predict_toggle, d.optBoolean("predictEnabled", true))
                setSwitch(R.id.bridge_toggle, d.optBoolean("bridgeEnabled", true))
                // 之前漏了保活开关，导致「后台保活 已开启」但开关停在关闭位置
                keepAlive = d.optBoolean("keepAlive", keepAlive)
                setSwitch(R.id.keepalive, keepAlive)
                setSwitch(R.id.diag_log_toggle, d.optBoolean("verboseOn", false))
                setSwitch(R.id.shizuku_enabled, d.optBoolean("shizukuEnabled", false))
                setSwitch(R.id.shizuku_boost, d.optBoolean("shizukuBoost", false))
                setSwitch(R.id.shizuku_fused_off, d.optBoolean("shizukuFusedOff", false))
                setSwitch(R.id.shizuku_shell_fallback, d.optBoolean("shizukuFallback", false))
                setSwitch(R.id.root_enabled, d.optBoolean("rootEnabled", false))
                setSwitch(R.id.root_fused_off, d.optBoolean("rootFusedOff", true))
                renderVerboseUi()
                lastSenderShown = ""
                renderAutoReconnect(true)
                syncProfileUi()
                findViewById<RadioGroup>(R.id.orientation)
                    .check(orientationIdOf(d.optString("orientation", "auto")))
                findViewById<RadioGroup>(R.id.theme)
                    .check(themeIdOf(d.optString("theme", "system")))
                findViewById<EditText>(R.id.nmea_port)
                    .setText(d.optInt("nmeaPort", Protocol.DEFAULT_NMEA_PORT).toString())
                findViewById<TextView>(R.id.local_loop_hint)?.text =
                    "需先授予模拟位置授权并停止其它任务；当前发往 127.0.0.1:${d.optInt("port", Protocol.DEFAULT_PORT)}（端口跟随「连接设置」）。"
                findViewById<TextView>(R.id.about_version).text = "v" + d.optString("version")
                findViewById<TextView>(R.id.about_engine).text = d.optString("engine", "原生界面")
                findViewById<TextView>(R.id.link_room).text = d.optString("sid", "8888")
                findViewById<TextView>(R.id.link_transport).text = when (link) {
                    "rfcomm" -> "蓝牙 RFCOMM"
                    "ble" -> "蓝牙 BLE（iPhone 可连）"
                    else -> "UDP / " + d.optInt("port")
                }
                applyModeUi(link)
                } finally {
                    uiBinding = false
                }
                refreshRoleUi()
            }
            "checks" -> {
                if (d == null) return
                mark(R.id.check_location, d.optBoolean("location"))
                mark(R.id.check_mock, d.optBoolean("mock"))
                mark(R.id.check_background, d.optBoolean("background"))
                mark(R.id.check_battery, d.optBoolean("battery"))
                val alive = d.optBoolean("keepAlive")
                val overlay = d.optBoolean("overlay")
                findViewById<TextView>(R.id.keepalive_state).apply {
                    text = if (alive) "已开启" else "未开启"
                    setTextColor(
                        ContextCompat.getColor(context, if (alive) R.color.ok else R.color.text_secondary)
                    )
                    setBackgroundResource(
                        if (alive) R.drawable.bg_tag_ok else R.drawable.bg_tag_idle
                    )
                }
                findViewById<Button>(R.id.btn_overlay).visibility =
                    if (overlay) View.GONE else View.VISIBLE
                findViewById<Button>(R.id.btn_overlay_quick)?.text =
                    if (alive) "悬浮窗已开" else "开启悬浮窗"
                // 状态文字与开关强制对齐（任何入口改动保活后，这里都会纠偏一次）
                if (alive != keepAlive) keepAlive = alive
                val keepSwitch = findViewById<SwitchCompat>(R.id.keepalive)
                if (keepSwitch != null && keepSwitch.isChecked != alive) {
                    uiBinding = true
                    try {
                        keepSwitch.isChecked = alive
                    } finally {
                        uiBinding = false
                    }
                }
                findViewById<TextView>(R.id.keepalive_hint).text = when {
                    !overlay -> "尚未授予悬浮窗权限，当前保活只依赖常驻通知。"
                    alive -> "退到后台时角落会出现可拖动的小标签，点一下回到应用。"
                    else -> "开启后可在后台保持运行，前台使用时不会出现悬浮窗。"
                }
                // 授权变化会连带影响首页引导条与待办步骤
                renderPermissionBanner()
                renderStepCard()
                renderHeroSteps()
            }
            "access" -> {
                if (d == null) return
                findViewById<TextView>(R.id.auth_android).text = d.optString("androidName")
                findViewById<TextView>(R.id.auth_tier).text =
                    if (d.optString("tier") == "legacy") "系统开关" else "AppOps"
                findViewById<TextView>(R.id.auth_steps).text = d.optString("steps")
                val why = d.optString("why")
                findViewById<TextView>(R.id.auth_why).apply {
                    text = why
                    visibility = if (why.isBlank()) View.GONE else View.VISIBLE
                }
                findViewById<TextView>(R.id.adb_note).text =
                    "命令可复制到电脑终端执行，效果等同手动授权且重启不丢。"
                findViewById<TextView>(R.id.adb_cmd).text = d.optString("adb")
                findViewById<TextView>(R.id.adb_check).text = d.optString("adbCheck")
            }
            "status" -> {
                if (d == null) return
                val running = d.optBoolean("running")
                // 固定点注入期间接收被暂停，徽标单独给一个状态，避免显示成"等待"
                val role = d.optString("role")
                val paused = d.optString("fixedName").isNotBlank() && d.optBoolean("fixedOverride")
                val bridging = d.optBoolean("bridging")
                // 发送端与接收端统一：运行但还没连上对端时都算「等待」(发送端等接收端、接收端等发送端)
                val waiting = !d.optBoolean("online") && !paused
                // 先按真实运行角色对齐 UI 并锁定/解锁角色切换，再刷新按钮与徽标
                applyRoleLock(running)
                syncPresetState()
                renderRunState(running, role)
                if (uiPage == "access") refreshRootUi()
                findViewById<Button>(R.id.stop)?.apply {
                    visibility = View.GONE
                    isEnabled = running
                }
                val badgeText = when {
                    !running -> "未运行"
                    paused -> "注入中 · 接收暂停"
                    bridging -> "断链保持"
                    waiting -> if (role == "RECEIVER") "等待发送端" else "等待接收端"
                    else -> "运行中"
                }
                val badgeChanged = lastBadgeText.isNotEmpty() && lastBadgeText != badgeText
                lastBadgeText = badgeText
                findViewById<TextView>(R.id.state_badge).apply {
                    text = badgeText
                    setTextColor(
                        ContextCompat.getColor(
                            context,
                            when {
                                !running -> R.color.text_secondary
                                paused -> R.color.brand
                                bridging || waiting -> R.color.warn
                                else -> R.color.ok
                            }
                        )
                    )
                    setBackgroundResource(
                        when {
                            !running -> R.drawable.bg_tag_idle
                            paused -> R.drawable.bg_tag
                            bridging || waiting -> R.drawable.bg_tag_warn
                            else -> R.drawable.bg_tag_ok
                        }
                    )
                    // 状态反馈动效：等待对端时随状态刷新脉冲（替代无限发现脉冲，不会泄漏耗电）；
                    // 其它状态文本真正变化时闪入一次
                    if (running && waiting) UiFx.pulse(this)
                    else if (badgeChanged) UiFx.flashBadge(this)
                }
                findViewById<TextView>(R.id.link_ip).text = d.optString("localIp").ifBlank { "—" }
                refreshQrCard(running)
                findViewById<TextView>(R.id.link_peer).text = d.optString("peer").ifBlank { "未连接" }
                val lat = d.optDouble("lat", 0.0)
                val lon = d.optDouble("lon", 0.0)
                findViewById<TextView>(R.id.fix_coord).text =
                    if (lat == 0.0 && lon == 0.0) "—" else "%.5f, %.5f".format(lat, lon)
                findViewById<TextView>(R.id.fix_rate).text =
                    "%.1f Hz · ±%.0fm".format(
                        d.optDouble("rateHz", 0.0),
                        d.optDouble("accuracy", 0.0)
                    )
                // 与右侧「帧数」瓦片的 RTT/丢包副文本对应：左侧补「源点年龄」副文本（等高、不重复已有数据）
                val fixAge = d.optLong("fixAgeMs", -1L)
                findViewById<TextView>(R.id.fix_rate_sub)?.text =
                    if (fixAge >= 0) "源点年龄 ${fixAge} ms" else "源点年龄 —"
                findViewById<TextView>(R.id.fix_count).text = d.optLong("fixCount", 0L).toString()
                // 链路质量（RTT / 丢包）并入「帧数」瓦片副文本；定位校验（系统回读）并入「坐标」瓦片下方
                val rtt = d.optLong("rttMs", -1L)
                val loss = d.optDouble("lossPercent", 0.0)
                findViewById<TextView>(R.id.fix_count_sub)?.text =
                    (if (rtt >= 0) "RTT ${rtt} ms" else "RTT —") +
                        " · 丢包 " + "%.1f%%".format(java.util.Locale.US, loss)
                val verifyOk = d.optBoolean("verifyAvailable")
                val verifyMock = d.optBoolean("verifyMock")
                val vProv = d.optString("verifyProvider")
                val vDelta = d.optDouble("verifyDeltaM", -1.0)
                findViewById<TextView>(R.id.verify_line)?.apply {
                    text = if (verifyOk)
                        "系统回读：${if (verifyMock) "mock ✓" else "非 mock"}" +
                            (if (vProv.isNotBlank()) " · $vProv" else "") +
                            (if (vDelta >= 0) " · 偏差 %.1f m".format(java.util.Locale.US, vDelta) else "")
                    else "系统回读：等待注入后校验"
                    setTextColor(
                        ContextCompat.getColor(
                            context,
                            if (verifyOk && verifyMock) R.color.ok else R.color.text_secondary
                        )
                    )
                }
                // 接收端房间码被自动对齐为发送端房间码后，同步刷新输入框与卡片显示
                if (running && d.optString("role") == "RECEIVER") {
                    val curSid = Prefs.loadSend(this).sid
                    val et = findViewById<EditText>(R.id.sid)
                    if (et != null && et.text.toString() != curSid) et.setText(curSid)
                    setTextIfChanged(R.id.link_room, curSid)
                }
                val nmeaPort = d.optInt("nmeaPort", 0)
                findViewById<TextView>(R.id.nmea_address).text = if (nmeaPort > 0)
                    "监听中：" + d.optString("localIp") + ":" + nmeaPort
                else
                    "开始共享后显示连接地址"
                renderHeroSteps()
                renderAutoReconnect()
                syncProfileUi()
                // 卫星页「信号与卫星详情」实时刷新；本机地址列表在地址变化时才重建
                renderSatDetail(d)
                renderHeroMetrics(d)
                renderLinkSignal()
                renderLanAddrs()
            }
            "satellites" -> {
                findViewById<TextView>(R.id.sat_sub).text =
                    d?.optString("source")?.ifBlank { null } ?: getString(R.string.page_sat_subtitle)
                findViewById<SatelliteSkyView>(R.id.sky).setSatellites(lastSatList)
                findViewById<SatelliteBarsView>(R.id.bars).setSatellites(lastSatList)
                val sigStats = Gnss.signalStats(lastSatList)
                findViewById<TextView>(R.id.sat_visible).text = lastSatList.size.toString()
                findViewById<TextView>(R.id.sat_used).text = sigStats.used.toString()
                // 平均信噪比按「参与定位卫星」统计（不再被 cn0=0 的弱星/刚捕获星拉低）
                findViewById<TextView>(R.id.sat_snr).text =
                    if (sigStats.grade == Gnss.SignalGrade.NONE) "—" else "%.1f dB-Hz".format(sigStats.avgCn0)
                // 连接页「实时状态」里的卫星信号强度与参与定位数同步刷新
                renderLinkSignal()

                // 按星座分别统计频段：GPS L1/L2/L5、北斗 B1I/B1C/B2a/B2b/B3I、
                // Galileo E1/E5a/E5b/E6、GLONASS G1/G2/G3、QZSS L1/L2/L5/L6、NavIC L5/S；
                // 不再把所有星座的频点混在一起数成「N 频」，且只统计当前实际收到的卫星
                val groups = Gnss.bandsByConstellation(lastSatList)
                val anyMulti = groups.any { it.second.size >= 2 }
                findViewById<TextView>(R.id.sat_bands).apply {
                    text = if (groups.isEmpty()) "—" else Gnss.bandSummaryShort(lastSatList)
                    setTextColor(ContextCompat.getColor(context, if (anyMulti) R.color.ok else R.color.text_primary))
                }
                findViewById<TextView>(R.id.sat_bands_hint).apply {
                    visibility = View.VISIBLE
                    text = when {
                        lastSatList.isEmpty() -> "等待卫星数据后统计频段。"
                        groups.isEmpty() -> "当前系统不提供载波频率，无法判断频段（需 Android 11 及以上）。"
                        else -> "明细：" + Gnss.bandSummaryDetail(lastSatList) +
                            "（按当前实际收到的卫星载波区分；Android 11 以下系统不提供载波频率）"
                    }
                }
                renderSatConstellations()
            }
            "log" -> {
                val lines = (data as? JSONArray)?.let { arr ->
                    (0 until arr.length()).map { arr.optString(it) }
                } ?: emptyList()
                val shown = if (logExpanded) lines.takeLast(MAX_LOG_KEEP) else lines.takeLast(6)
                val tv = findViewById<TextView>(R.id.logs)
                tv.text = if (shown.isEmpty()) "暂无日志" else shown.joinToString("\n")
                setTextIfChanged(
                    R.id.log_count,
                    if (lines.isEmpty()) "暂无日志" else "共 ${lines.size} 条" + if (logExpanded) " · 全部" else " · 最新"
                )
                findViewById<Button>(R.id.btn_log_toggle)?.text = if (logExpanded) "收起 ▴" else "展开 ▾"
                scrollLogsToBottom(tv)
            }
            "tracks" -> {
                val arr = d?.optJSONArray("items") ?: (data as? JSONArray)
                val names = ArrayList<String>()
                uiTrackPaths.clear()
                uiFirstTrack = ""
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        names.add(o.optString("name") + " · " + o.optInt("points") + " 点")
                        val path = o.optString("path")
                        if (path.isNotBlank()) {
                            uiTrackPaths.add(path)
                            if (uiFirstTrack.isBlank()) uiFirstTrack = path
                        }
                    }
                }
                findViewById<TextView>(R.id.track_list).text =
                    if (names.isEmpty()) "暂无轨迹" else names.joinToString("\n")
                findViewById<Button>(R.id.btn_track_delete).isEnabled = uiTrackPaths.isNotEmpty()
            }
            "probe" -> {
                findViewById<Button>(R.id.btn_probe).isEnabled = !(d?.optBoolean("running") ?: false)
                findViewById<TextView>(R.id.probe_result).text = d?.optString("message").orEmpty()
            }
            "bt" -> findViewById<TextView>(R.id.bt_label).text = data.toString()
            // 这里必须直接弹 Toast：走 toast() 会 emit("notice") 回到本分支，形成无限递归
            "notice" -> Toast.makeText(this, data.toString(), Toast.LENGTH_SHORT).show()
            "update-check" -> {
                if (d == null) return
                findViewById<Button>(R.id.btn_check_update)?.apply {
                    isEnabled = true
                    text = "检查更新"
                }
                val ok = d.optBoolean("ok", true)
                val skipped = d.optBoolean("skipped", false)
                val auto = d.optBoolean("auto", false)
                val latest = d.optString("latest")
                val cur = d.optString("current")
                val hint = findViewById<TextView>(R.id.update_hint)
                when {
                    // 启动自动检查失败/超时保持安静，不打扰用户；只有手动检查才写失败提示
                    !ok && skipped -> if (!auto) hint?.text = "当前系统版本不支持应用内更新，请手动下载新版"
                    !ok || latest.isBlank() -> if (!auto) hint?.text = "检查更新失败：请检查网络后重试"
                    latest == cur -> if (!auto) hint?.text = "已是最新版本 v$cur"
                    skipped && auto -> hint?.text = "发现新版本 v$latest（已跳过此版本，不再自动提示）"
                    else -> {
                        hint?.text = "发现新版本 v$latest"
                        showUpdateDialog(d.optString("tag"), latest, d.optLong("size") / 1048576.0)
                    }
                }
            }
            "update-progress" -> {
                val pct = d?.optInt("value", 0) ?: 0
                findViewById<TextView>(R.id.update_hint).text = "正在下载 $pct%"
            }
            "update-ready" -> {
                val path = d?.optString("path").orEmpty()
                findViewById<TextView>(R.id.update_hint).text = "下载完成，可以安装"
                if (isFinishing || isDestroyed) return
                AlertDialog.Builder(this)
                    .setTitle("下载完成")
                    .setMessage("立即安装新版本？")
                    .setPositiveButton("安装") { _, _ -> installUpdate(path) }
                    .setNegativeButton("取消", null)
                    .show()
            }
            "update-log" -> {
                val text = d?.optString("text").orEmpty()
                if (text.isNotBlank() && !isFinishing && !isDestroyed) {
                    AlertDialog.Builder(this)
                        .setTitle("更新日志")
                        .setMessage(text.take(2000))
                        .setPositiveButton("关闭", null)
                        .show()
                }
            }
            else -> Unit
        }
    }

    /** 唯一的界面出口：所有状态都从这里写进原生控件 */
    private fun emit(type: String, data: Any) {
        if (!ready || isDestroyed) return
        try {
            render(type, data)
        } catch (t: Throwable) {
            Log.w(TAG, "render $type failed", t)
        }
    }

    private fun publishConfig() {
        val cfg = Prefs.loadSend(this)
        emit("init", JSONObject().put("sid", cfg.sid).put("port", cfg.port).put("host", cfg.host)
            .put("useBt", useBt).put("link", Prefs.loadLink(this)).put("intervalMs", cfg.intervalMs).put("injectMs", Prefs.loadInject(this))
            .put("autoStart", Prefs.loadAutoStart(this))
            .put("autoLaunch", Prefs.loadAutoLaunch(this))
            .put("autoRole", Prefs.loadAutoRole(this))
            .put("trackEnabled", Prefs.loadTrackEnabled(this))
            .put("nmeaEnabled", Prefs.loadNmeaEnabled(this))
            .put("nmeaPort", Prefs.loadNmeaPort(this))
            .put("orientation", Prefs.loadOrientation(this))
            .put("theme", Prefs.loadTheme(this))
            .put("autoReconnect", Prefs.loadAutoReconnect(this))
            .put("lastSender", Prefs.loadLastSender(this))
            .put("injectProfile", Prefs.loadInjectProfile(this))
            .put("predictEnabled", Prefs.loadPredictEnabled(this))
            .put("bridgeEnabled", Prefs.loadBridgeEnabled(this))
            .put("verboseOn", Prefs.isVerbose(this))
            .put("shizukuEnabled", Prefs.loadShizukuEnabled(this))
            .put("shizukuBoost", Prefs.loadShizukuBoost(this))
            .put("shizukuFusedOff", Prefs.loadShizukuFusedOff(this))
            .put("shizukuFallback", Prefs.loadShizukuFallback(this))
            .put("rootEnabled", Prefs.loadRootEnabled(this))
            .put("rootFusedOff", Prefs.loadRootFusedOff(this))
            .put("role", uiRole)
            .put("package", packageName)
            .put("keepAlive", Prefs.loadKeepAlive(this))
            // 排查车机问题时最需要的一行：报出系统版本，便于区分不同 ROM 的差异
            .put("engine", engineLabel())
            .put("version", currentVersion))
    }

    private fun copyText(text: String) {
        if (text.isBlank()) return
        try {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("gpslink", text))
            toast("已复制到剪贴板")
        } catch (t: Throwable) {
            toast("复制失败：${t.message}")
        }
    }

    /** NMEA over TCP：开关与端口保存在本地，下次开始共享时生效 */
    private fun configureNmea(enabled: Boolean, port: Int) {
        val safePort = when {
            port in 1024..65535 -> port
            LinkBus.status.nmeaPort > 0 -> LinkBus.status.nmeaPort
            else -> Protocol.DEFAULT_NMEA_PORT
        }
        Prefs.saveNmea(this, enabled, safePort)
        if (LinkBus.status.running && LinkBus.status.role == Role.SENDER) {
            toast("NMEA 设置已保存，重新开始共享后生效")
        }
        LinkBus.log(
            if (enabled) "已开启 NMEA 输出：端口 $safePort" else "已关闭 NMEA 输出"
        )
        publishConfig()
    }

    private fun toggleTrack(enabled: Boolean) {        Prefs.saveTrackEnabled(this, enabled)
        if (!enabled && TrackRecorder.isRecording) {
            TrackRecorder.stop()
            LinkBus.log("已停止记录轨迹")
        }
        LinkBus.log(if (enabled) "已开启轨迹记录，收到定位后自动保存" else "已关闭轨迹记录")
        publishConfig()
        publishTracks()
    }

    private fun publishTracks() {
        val array = JSONArray()
        TrackRecorder.list(this).forEach { info ->
            array.put(
                JSONObject()
                    .put("name", info.name)
                    .put("path", info.file.absolutePath)
                    .put("points", info.points)
                    .put("durationMs", info.durationMs)
                    .put("bytes", info.bytes)
            )
        }
        emit("tracks", array)
    }

    private fun playTrack(path: String) {
        if (path.isBlank()) return toast("轨迹文件不存在")
        if (LinkBus.status.running) return toast("请先停止当前任务再回放")
        if (!mockAccessOk()) {
            publishChecks()
            return toast("回放需要模拟位置授权：${engine.describe().steps}")
        }
        try {
            ReceiveService.playTrack(this, path)
        } catch (t: Throwable) {
            toast("回放失败：${t.message}")
        }
    }

    /**
     * 持续注入一个预设坐标。
     *
     * 已有任务在跑时先停掉再开新的，避免测试 provider 被两个循环同时写入。
     */
    private fun injectFixed(key: String) {
        val place = Presets.find(key) ?: return toast("未知地点")
        if (!mockAccessOk()) {
            publishChecks()
            return toast("注入需要模拟位置授权：${engine.describe().steps}")
        }
        try {
            ReceiveService.injectFixed(this, place.key)
        } catch (t: Throwable) {
            toast("注入失败：${t.message}")
        }
    }

    /** 打开扫码页；相机权限与无摄像头提示都在扫码页/这里先行拦截 */
    private fun startScan() {
        if (!hasCamera()) {
            toast("本机没有摄像头：请让有摄像头的设备扫本机二维码，或手动填写对方 IP")
            return
        }
        val hint = if (uiRole == "sender") "对准接收端（车机）屏幕上的二维码" else "对准发送端手机上的二维码"
        startActivityForResult(
            Intent(this, ScanActivity::class.java).putExtra(ScanActivity.EXTRA_HINT, hint),
            REQ_SCAN
        )
    }

    private fun hasCamera(): Boolean = try {
        packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    } catch (_: Throwable) {
        false
    }

    /**
     * 处理扫码结果：按二维码声明的角色决定本机当哪一端。
     *
     * - 扫到「接收端」的码（车机/平板显示的码）→ 本机作为发送端，直接往它的地址发定位；
     * - 扫到「发送端」的码 → 本机作为接收端，去接收它；
     * - 旧版本二维码没有 role 字段 → 按本机当前所选角色决定。
     */
    private fun handleScanResult(raw: String) {
        val payload = ConnectCode.decode(raw)
        if (payload == null) {
            toast("无法识别的二维码")
            return
        }
        val targetRole = when (payload.role) {
            "receiver" -> "sender"
            "sender" -> "receiver"
            else -> uiRole
        }
        val receiver = targetRole == "receiver"
        // 扫码时可能已有任务在跑：先停掉再按新参数启动，避免用户点了没反应
        val wasRunning = LinkBus.status.running
        if (wasRunning) act("stop")
        findViewById<EditText>(R.id.host).setText(payload.ip)
        findViewById<EditText>(R.id.port).setText(payload.port.toString())
        findViewById<EditText>(R.id.sid).setText(payload.sid)
        findViewById<RadioGroup>(R.id.role).check(if (receiver) R.id.role_receive else R.id.role_send)
        findViewById<RadioGroup>(R.id.mode).check(R.id.mode_lan)
        val what = if (receiver) "接收端" else "发送端"
        toast("已连接${what} ${payload.ip}:${payload.port}（房间码 ${payload.sid}）")
        val startIt = { if (!isFinishing && !isDestroyed) act("start", currentConfig()) }
        if (wasRunning) uiHandler.postDelayed(startIt, 450L) else startIt()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SCAN && resultCode == RESULT_OK) {
            handleScanResult(data?.getStringExtra(ScanActivity.EXTRA_RAW).orEmpty())
        } else if (requestCode == REQ_SAVE_DIAG && resultCode == RESULT_OK) {
            val uri = data?.data
            val ok = uri != null && lastDiagText.isNotBlank() && ReportExport.writeToUri(this, uri, lastDiagText)
            if (ok) toast("已保存完整诊断报告") else exportDiagCopyFallback("保存失败")
        }
    }

    /**
     * 刷新共享端二维码。
     *
     * 二维码内容随 IP/端口/房间码变化，且只在「发送端运行中」时才展示——
     * 没跑起来时 IP 可能还没分配到，扫了也连不上。
     */
    /** 只有文字真的变了才 setText，避免 10Hz 状态流反复触发 TextView 重新排版 */
    private fun setTextIfChanged(id: Int, text: String) {
        val tv = findViewById<TextView>(id) ?: return
        if (tv.text.toString() != text) tv.text = text
    }

    /** 卫星页：按星座统计「参与解算 / 可见」，如「北斗 18/33 · Galileo 8/20 · GPS 5/19」 */
    private fun renderSatConstellations() {
        val list = lastSatList
        val used = list.count { it.usedInFix }
        setTextIfChanged(R.id.sat_sats, if (list.isEmpty()) "—" else "$used/${list.size}")
        setTextIfChanged(R.id.hero_sats, if (list.isEmpty()) "—" else "$used/${list.size}")
        if (list.isEmpty()) {
            setTextIfChanged(R.id.sat_constellations, "暂无卫星数据")
            return
        }
        // 顺序：北斗 / GPS / Galileo / GLONASS / QZSS / SBAS / NavIC
        val order = listOf(5, 1, 6, 3, 4, 2, 7, 8)
        val out = ArrayList<String>()
        for (c in order) {
            val group = list.filter { it.constellation == c }
            if (group.isEmpty()) continue
            out.add("${Gnss.full(c)} ${group.count { it.usedInFix }}/${group.size}")
        }
        val known = list.count { it.constellation in order }
        if (list.size > known) out.add("未知 ${list.size - known}")
        setTextIfChanged(R.id.sat_constellations, out.joinToString("  ·  "))
    }

    /**
     * 卫星页「信号与卫星详情」实时数据：大号坐标、航行仪表、2×3 数据网格与链路三灯。
     * 布局在竖屏/横屏两套文件里都存在同样的 id，这里一律安全调用。
     */
    /**
     * 连接页「实时状态」瓦片：卫星信号强度（强 / 中 / 弱）+ 平均载噪比 + 参与定位星数。
     * 数据随 [lastSatList]（发送端本机 GNSS 或接收端从发送端同步的卫星快照）实时刷新。
     */
    private fun renderLinkSignal() {
        val sig = findViewById<TextView>(R.id.link_sig) ?: return
        val st = Gnss.signalStats(lastSatList)
        val label = if (st.grade == Gnss.SignalGrade.NONE) "—" else st.grade.label
        if (sig.text.toString() != label) sig.text = label
        val color = when (st.grade) {
            Gnss.SignalGrade.STRONG -> R.color.ok
            Gnss.SignalGrade.MEDIUM -> R.color.warn
            Gnss.SignalGrade.WEAK -> R.color.error
            Gnss.SignalGrade.NONE -> R.color.text_secondary
        }
        sig.setTextColor(ContextCompat.getColor(this, color))
        findViewById<TextView>(R.id.link_sig_sub)?.text =
            if (st.grade == Gnss.SignalGrade.NONE) "等待卫星数据" else "平均 %.0f dB-Hz".format(st.avgCn0)
        findViewById<TextView>(R.id.link_sats)?.text = "${st.used}/${st.total}"
        // 首页深色主卡同步显示卫星信号（强/中/弱 + 平均载噪比与参与定位数），与实时状态瓦片同一口径
        findViewById<TextView>(R.id.hero_signal)?.apply {
            val heroLabel = if (st.grade == Gnss.SignalGrade.NONE) "—" else st.grade.label
            if (text.toString() != heroLabel) text = heroLabel
            val heroColor = when (st.grade) {
                Gnss.SignalGrade.STRONG -> R.color.hero_ok
                Gnss.SignalGrade.MEDIUM -> R.color.hero_warn
                Gnss.SignalGrade.WEAK -> R.color.hero_error
                Gnss.SignalGrade.NONE -> R.color.hero_text_muted
            }
            setTextColor(ContextCompat.getColor(context, heroColor))
        }
        // 主卡上方已有「卫星 x/y」（参与/可见），这里不再重复颗数，只显示平均载噪比
        findViewById<TextView>(R.id.hero_signal_sub)?.text =
            if (st.grade == Gnss.SignalGrade.NONE) "等待卫星数据"
            else "平均 %.0f dB-Hz".format(st.avgCn0)
    }

    private fun renderSatDetail(d: JSONObject) {
        val running = d.optBoolean("running")
        val role = d.optString("role")
        val online = d.optBoolean("online")
        val bridging = d.optBoolean("bridging")
        val lat = d.optDouble("lat", 0.0)
        val lon = d.optDouble("lon", 0.0)
        val acc = d.optDouble("accuracy", 0.0)
        val alt = d.optDouble("altitude", 0.0)
        val speed = d.optDouble("speed", 0.0)
        val bearing = d.optDouble("bearing", -1.0)
        val rate = d.optDouble("rateHz", 0.0)
        val age = d.optLong("fixAgeMs", -1L)
        val hasFix = lat != 0.0 || lon != 0.0
        val loc = java.util.Locale.US

        setTextIfChanged(R.id.sat_lat, if (hasFix) "%.6f".format(loc, lat) else "—")
        setTextIfChanged(R.id.sat_lon, if (hasFix) "%.6f".format(loc, lon) else "—")
        setTextIfChanged(R.id.sat_acc_badge, if (acc > 0.0) "±%.1f m".format(loc, acc) else "±— m")
        setTextIfChanged(R.id.sat_age_badge, if (age >= 0) "年龄 ${age}ms" else "年龄 —")
        setTextIfChanged(R.id.sat_alt, if (alt != 0.0) "%.0f m".format(loc, alt) else "—")
        setTextIfChanged(R.id.sat_acc, if (acc > 0.0) "%.1f m".format(loc, acc) else "—")
        setTextIfChanged(R.id.sat_rate, "%.1f Hz".format(loc, rate))
        setTextIfChanged(R.id.sat_gspd, "%.1f m/s".format(loc, speed))
        val mode = when {
            !running -> "空闲"
            d.optString("fixedName").isNotBlank() -> "固定点"
            role == "SENDER" -> "发送"
            else -> "接收"
        }
        setTextIfChanged(R.id.sat_mode, mode)

        // 状态徽章
        val stateText = when {
            !running -> "未运行"
            bridging -> "断链保持"
            role == "SENDER" && online -> "发送中"
            role == "SENDER" -> "等待接收端"
            online -> "接收中"
            else -> "等待接入"
        }
        val stateColor = when {
            !running -> R.color.text_secondary
            bridging -> R.color.warn
            online -> R.color.ok
            else -> R.color.warn
        }
        val stateBg = when {
            !running -> R.drawable.bg_tag_idle
            bridging -> R.drawable.bg_tag_warn
            online -> R.drawable.bg_tag_ok
            else -> R.drawable.bg_tag_warn
        }
        findViewById<TextView>(R.id.sat_state)?.apply {
            if (text.toString() != stateText) {
                text = stateText
                UiFx.pulse(this)
            }
            setTextColor(ContextCompat.getColor(this@MainActivity, stateColor))
            if (tag != stateBg) {
                setBackgroundResource(stateBg)
                tag = stateBg
            }
        }

        // 航行仪表：车速换算成 km/h，航向无效时显示 --
        findViewById<SpeedGaugeView>(R.id.speed_gauge)?.setSpeed((speed * 3.6).toFloat().coerceAtLeast(0f))
        findViewById<CompassView>(R.id.compass)?.setBearing(if (bearing >= 0.0) bearing.toFloat() else -1f)

        // 信号链路状态三灯：GNSS / 服务端口 / 对端
        val link = Prefs.loadLink(this)
        val cfg = Prefs.loadSend(this)
        setTextIfChanged(
            R.id.sat_link_gnss,
            if (rate > 0f) "%.1fHz".format(loc, rate) else if (running && role == "SENDER") "等待定位" else "—"
        )
        setTextIfChanged(
            R.id.sat_link_svc,
            when (link) {
                "ble" -> "BLE"
                "rfcomm" -> "RFCOMM"
                else -> ":${cfg.port}"
            }
        )
        setTextIfChanged(
            R.id.sat_link_peer,
            when {
                !running -> "未运行"
                online -> "在线"
                else -> "等待"
            }
        )
        findViewById<TextView>(R.id.sat_link_gnss)?.setTextColor(
            ContextCompat.getColor(this, if (rate > 0f) R.color.ok else R.color.text_secondary)
        )
        findViewById<TextView>(R.id.sat_link_svc)?.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.ok else R.color.text_secondary)
        )
        findViewById<TextView>(R.id.sat_link_peer)?.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    !running -> R.color.text_secondary
                    online -> R.color.ok
                    else -> R.color.warn
                }
            )
        )
        val peer = d.optString("peer")
        setTextIfChanged(
            R.id.sat_link_hint,
            when {
                !running -> "发送端 / 接收端未运行：到「连接」页点开始即可"
                role == "SENDER" && online -> "发送端运行中 · 已连接接收端 ${peer.ifBlank { "" }}".trim()
                role == "SENDER" -> "发送端运行中 · 正在等待接收端接入"
                online -> "接收端运行中 · 正在接收 ${peer.ifBlank { "发送端" }} 的定位"
                else -> "接收端运行中 · 正在等待发送端接入"
            }
        )
        renderSatConstellations()
    }

    /** 二维码缓存：地址/端口/房间码没变就不重新编码，别让每秒的状态刷新都重画一张图 */
    private var qrCacheKey = ""

    /** 二维码卡片是否已经展示过：用来只在「隐藏→显示」时播一次入场动画 */
    private var qrShownOnce = false

    /** 二维码卡片是否折叠（默认展开；配对完成后可收起省空间） */
    private var qrCollapsed = false

    /** 上次状态徽章文本 / 运行态：用于只在真正变化时触发闪入 / 主按钮切换反馈 */
    private var lastBadgeText = ""
    private var lastRunState: Boolean? = null

    /** 首次启动正在等待系统定位权限框返回：期间不显示「被系统禁止弹窗」横幅，避免误导与重复提示 */
    private var firstLaunchRequestInFlight = false

    /** 设置页默认折叠的低频分组：数据记录、诊断与维护（点组标题可展开/收起） */
    private val collapsedGroups = mutableSetOf("group_data", "group_diag")
    private val settingsGroupIds = listOf(
        R.id.group_conn to "group_conn",
        R.id.group_inject to "group_inject",
        R.id.group_look to "group_look",
        R.id.group_data to "group_data",
        R.id.group_diag to "group_diag"
    )

    /** 应用二维码卡片折叠/展开状态：折叠时只留标题行（右侧显示「展开 ▾」），展开显示二维码与说明 */
    private fun applyQrCollapsed() {
        val body = findViewById<View>(R.id.qr_body) ?: return
        val btn = findViewById<Button>(R.id.btn_qr_toggle)
        val show = !qrCollapsed
        val label = if (qrCollapsed) "展开 ▾" else "收起 ▴"
        if (btn?.text?.toString() != label) btn?.text = label
        if ((body.visibility == View.VISIBLE) != show) {
            UiFx.expand(body, show)
        }
    }

    private fun toggleQrCollapsed() {
        val card = findViewById<View>(R.id.qr_card) ?: return
        if (card.visibility != View.VISIBLE) return
        qrCollapsed = !qrCollapsed
        applyQrCollapsed()
    }

    private fun refreshQrCard(running: Boolean) {
        val card = findViewById<LinearLayout>(R.id.qr_card)
        val image = findViewById<ImageView>(R.id.qr_image)
        val addr = findViewById<TextView>(R.id.qr_address)
        val hint = findViewById<TextView>(R.id.qr_hint)
        val title = findViewById<TextView>(R.id.qr_title)

        val role = LinkBus.status.role
        if (!running) {
            card.visibility = View.GONE
            qrShownOnce = false
            return
        }
        // 仅局域网（UDP）链路需要二维码：蓝牙链路走自动发现/配对，不依赖 IP
        val linkKind = if (role == Role.SENDER) currentLink() else Prefs.loadLink(this)
        if (linkKind != "udp") {
            card.visibility = View.GONE
            qrShownOnce = false
            return
        }
        val ip = NetInfo.localIpv4()
        if (ip.isBlank()) {
            card.visibility = View.GONE
            qrShownOnce = false
            return
        }
        // 用服务实际使用的配置（启动时落盘的 Prefs）生成二维码，而不是读输入框文本：
        // 即使输入框里还有未生效的编辑，二维码显示的端口/房间码也与实际监听一致
        val cfgNow = Prefs.loadSend(this)
        val port = cfgNow.port
        val sid = cfgNow.sid
        val receiver = role == Role.RECEIVER

        card.visibility = View.VISIBLE
        if (!qrShownOnce) {
            // 首次出现时轻微放大淡入（已显示后不再重复播放）
            qrShownOnce = true
            UiFx.popIn(card)
            applyQrCollapsed()
        }
        title?.text = if (receiver) "接收端二维码（给发送端扫）" else "发送端二维码（给接收端扫）"
        addr.text = "$ip:$port"
        hint.text = if (receiver)
            "房间码 $sid · 用发送端手机的「扫码连接接收端」扫这个码，自动填入本机地址并开始共享"
        else
            "房间码 $sid · 用接收端的「扫码连接」扫这个码，或在发送端点「扫码连接接收端」；两台设备需在同一 Wi-Fi 或热点下"

        // 二维码按布局里的固定尺寸（@dimen/qr_size）绘制：车机小屏也能完整显示，不再被裁掉
        val target = resources.getDimensionPixelSize(R.dimen.qr_size).coerceIn(120, 720)
        val roleTag = if (receiver) "receiver" else "sender"
        val key = "$ip:$port:$sid:$target:$roleTag"
        // drawable 为空说明视图刚被重建（旋转/切换页面），必须重新画一次
        if (key == qrCacheKey && image.drawable != null) return
        val bmp = ConnectCode.qrBitmap(ConnectCode.encode(ip, port, sid, roleTag), target)
        if (bmp != null) {
            qrCacheKey = key
            image.setImageBitmap(bmp)
        } else {
            image.setImageDrawable(null)
            addr.text = "二维码生成失败\n$ip:$port"
        }
    }

    private fun deleteTrack(path: String, silent: Boolean = false) {
        if (path.isBlank()) return
        val ok = TrackRecorder.delete(File(path))
        if (!silent) toast(if (ok) "轨迹已删除" else "删除失败")
        publishTracks()
    }

    private fun configure(data: JSONObject) {
        val cfg = Prefs.loadSend(this)
        val port = data.optInt("port", cfg.port)
        require(port in 1024..65535) { "端口范围为 1024–65535" }
        val interval = data.optInt("intervalMs", cfg.intervalMs).takeIf { it in Protocol.INTERVAL_OPTIONS } ?: cfg.intervalMs
        val inject = data.optInt("injectMs", Prefs.loadInject(this)).takeIf { it in Protocol.INJECT_OPTIONS } ?: Protocol.DEFAULT_INJECT_MS
        if (!LinkBus.status.running) {
            val link = data.optString("link")
                .ifBlank { if (data.optBoolean("useBt")) "rfcomm" else "udp" }
            Prefs.saveLink(this, link)
            useBt = link != "udp"
            Prefs.saveUseBt(this, useBt)
            Prefs.saveSend(this, data.optString("host").trim(), port, data.optString("sid").trim().ifBlank { "8888" }, interval)
        } else Prefs.saveInterval(this, interval)
        Prefs.saveInject(this, inject)
        if (LinkBus.status.running) {
            if (LinkBus.status.role == Role.SENDER) SendService.setInterval(this, interval)
            else ReceiveService.setInjectInterval(this, inject)
        }
    }

    private fun start(role: String) {
        // 双重保险：未授权定位时直接拉起权限申请，授权成功后自动继续启动（服务内部也有同样的保护）
        if (!hasLocationPermission()) {
            renderPermissionBanner()
            withPermission { start(role) }
            return
        }
        val cfg = Prefs.loadSend(this)
        // 记住角色，供开机自启使用
        Prefs.saveLastRole(this, if (role == "receiver") Role.RECEIVER.name else Role.SENDER.name)
        if (role == "receiver") {
            if (!mockAccessOk()) {
                publishChecks()
                // 展开「开始前检查」并弹明确引导（原来只弹一段长 Toast，用户看不清也找不到入口）
                stepUserCollapsed = false
                renderStepCard()
                showMockRequiredDialog()
                return
            }
            ReceiveService.start(
                this, cfg.port, cfg.sid, Prefs.loadInject(this), Prefs.loadLink(this), cfg.host
            )
        } else {
            // RFCOMM 需要先选对端设备；BLE 是自动扫描连接，不需要选
            if (Prefs.loadLink(this) == "rfcomm" && btMac.isBlank()) {
                toast("请先在设置中选择蓝牙接收设备")
                return
            }
            SendService.start(
                this, cfg.host, cfg.port, cfg.sid, cfg.intervalMs, Prefs.loadLink(this), btMac
            )
        }
    }

    /**
     * 本机自测：同一台手机上先开接收端（监听 7007），再把发送端指向 127.0.0.1:7007，
     * 形成「自己发 → 自己收 → 自己注入」的闭环，用来单机验证整条链路。
     *
     * 两个服务同时跑的前提：
     * 1. 接收端必须监听 7007（发送端要发到这里）；
     * 2. 发送端不能再绑 7007，否则同机端口冲突 —— 由 SendService 的 localLoop 走随机端口解决；
     * 3. 链路固定用 UDP，蓝牙模式下自己连不上自己。
     */
    private fun startLocalLoop() {
        if (localLoopRunning) {
            toast("正在本机自测中")
            return
        }
        if (!hasLocationPermission()) {
            renderPermissionBanner()
            toast("本机自测需要定位权限，请先授权")
            return
        }
        // 已有共享/接收任务在跑时不允许直接叠一个本机自测，避免两个发送端/接收端同时抢占端口
        if (LinkBus.status.running && !localLoopRunning) {
            toast("当前有共享或接收任务在运行，请先停止再使用本机自测")
            return
        }
        // 与接收端一致：注入位置需要本机是模拟位置应用（或已启用 Root 注入）
        if (!mockAccessOk()) {
            publishChecks()
            toast(engine.describe().steps)
            return
        }
        val cfg = Prefs.loadSend(this)
        // 端口跟随「连接设置」，不再写死 7007，避免用户改过端口后自测与其它功能不一致
        val loopPort = cfg.port
        ReceiveService.start(
            this, loopPort, cfg.sid, Prefs.loadInject(this), "udp", ""
        )
        LinkBus.log("本机自测：接收端已监听 127.0.0.1:$loopPort")
        localLoopRunning = true
        findViewById<Button>(R.id.local_loop)?.text = "停止自测"
        // 让接收端先把端口绑好，再起发送端，避免抢端口
        uiHandler.postDelayed({
            if (!localLoopRunning) return@postDelayed
            SendService.start(
                this, "127.0.0.1", loopPort, cfg.sid, cfg.intervalMs, "udp", "",
                localLoop = true
            )
            LinkBus.log("本机自测已启动：发→127.0.0.1:$loopPort→本机接收端→注入")
        }, 600L)
    }

    /** 本机自测模式下停止时，两个服务都要显式停掉，避免有一个残留 */
    private fun stopLocalLoopServices() {
        if (!localLoopRunning) return
        localLoopRunning = false
        findViewById<Button>(R.id.local_loop)?.text = "本机自测"
        try {
            stopService(Intent(this, ReceiveService::class.java))
        } catch (_: Throwable) {
        }
        try {
            stopService(Intent(this, SendService::class.java))
        } catch (_: Throwable) {
        }
        LinkBus.log("本机自测已停止")
    }

    /* ==================== 自更新（HTTP） ====================
       更新包与更新日志都由 gps.iqiq.cn 分发，服务器上的文件通过 FTP 上传维护。
       网络不通、内容异常一律静默跳过，不打扰主流程。 */
    companion object {
        private const val TAG = "GnssLink"
        private const val BASE_URL = "https://gps.iqiq.cn/download"
        private const val REQ_SCAN = 0x5CA1
        /** 保存诊断报告到用户选择的文件的请求码 */
        private const val REQ_SAVE_DIAG = 0x5CA2
        /** 每启动多少次弹一次作者赞赏码 */
        private const val SPONSOR_EVERY = 5
        private const val KEY_PAGE = "ui_page"
        private const val KEY_ROLE = "ui_role"
        /** Shizuku 授权请求码，回调里只用来区分是不是自己发起的请求 */
        private const val SHIZUKU_REQUEST_CODE = 1001
        /** 运行日志缓冲上限：超出后最旧的日志丢弃 */
        private const val MAX_LOG_KEEP = 500

        // 更新日志走 CDN，固定 URL 会被缓存住导致迟迟收不到新版本提示，
        // 每次请求带上时间戳，让 CDN 按不同 URL 处理，始终回源。
        fun logUrl(): String = "$BASE_URL/update-log.txt?t=${System.currentTimeMillis()}"
        private const val UPDATER_UA = "GNSS-Link-Updater/1.3.0"
    }

    private fun open(url: String, readTimeout: Int = 20000): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            this.readTimeout = readTimeout
            setRequestProperty("User-Agent", UPDATER_UA)
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("Pragma", "no-cache")
            instanceFollowRedirects = true
        }

    /** 从更新日志正文里截出某个版本的说明段落，找不到返回空串 */
    private fun extractNotes(log: String, version: String): String {
        val lines = log.lines()
        val start = lines.indexOfFirst { l -> Regex("^##\\s*v?$version\\b").containsMatchIn(l.trim()) }
        if (start < 0) return ""
        return lines.drop(start + 1)
            .takeWhile { !it.trimStart().startsWith("## ") }
            .map { it.trim().trimStart('-', '*', '·').trim() }
            .filter { it.isNotEmpty() }
            .take(6)
            .joinToString("\n")
    }

    /** 比较形如 v1.5.0 的版本号，按每段数字逐位比较 */
    private fun newerVersion(remote: String, current: String): Boolean {
        val numbers = { text: String ->
            Regex("(\\d+)").findAll(text).map { it.value.toIntOrNull() ?: 0 }.toList()
        }
        val a = numbers(remote)
        val b = numbers(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** 永久跳过某个 tag：写入本地偏好，后续启动与后台通知都不再提醒（仍可手动检查更新） */
    private fun skipVersion(tag: String) {
        if (tag.isBlank()) return
        UpdateChecker.skip(this, tag)
        try {
            androidx.core.app.NotificationManagerCompat.from(this).cancel(UpdateCheckReceiver.NOTIF_ID)
        } catch (_: Throwable) {
        }
        LinkBus.log("已跳过版本 $tag，不再自动提示（仍可在关于页手动检查更新）")
    }

    /**
     * 检查更新：启动时自动调用（auto=true，静默失败、尊重「跳过此版本」），也可手动点「检查更新」。
     * 网络请求在后台线程，结果通过 update-check 事件回到界面。
     */
    private fun checkUpdate(auto: Boolean = false) {
        // 低版本用 file:// 安装 APK 会失败，这类老设备也基本不联网更新，直接跳过自更新
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            Log.i(TAG, "系统版本过低（<24），跳过自更新检查")
            if (!auto) {
                emit("update-check", JSONObject()
                    .put("ok", false)
                    .put("tag", "")
                    .put("latest", "")
                    .put("current", currentVersion)
                    .put("size", 0)
                    .put("needUpdate", false)
                    .put("skipped", true)
                    .put("notes", "")
                    .put("auto", false))
            }
            return
        }
        thread {
            val r = UpdateChecker.fetch(this)
            runOnUiThread {
                lastApkName = r.apkName
                lastApkSize = r.size
                emit("update-check", JSONObject()
                    .put("ok", r.ok)
                    .put("tag", r.tag)
                    .put("latest", r.latest)
                    .put("current", r.current)
                    .put("size", r.size)
                    .put("needUpdate", r.needUpdate)
                    .put("skipped", r.skipped)
                    .put("notes", r.notes)
                    .put("auto", auto))
            }
        }
    }

    private fun downloadUpdate() {
        val name = lastApkName
        if (name.isBlank()) { toast("没有可用的安装包，请重新检查更新"); return }
        thread {
            try {
                val dir = File(cacheDir, "update").apply { mkdirs() }
                val apk = File(dir, "app-update.apk")
                if (apk.exists()) apk.delete()
                val conn = open("$BASE_URL/$name", 30000)
                if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
                val total = conn.getHeaderField("Content-Length")?.toLongOrNull()
                    ?.takeIf { it > 0 } ?: lastApkSize
                conn.inputStream.use { input ->
                    FileOutputStream(apk).use { out ->
                        val buf = ByteArray(16 * 1024)
                        var written = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            written += n
                            if (total > 0) {
                                val pct = (written * 100 / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    runOnUiThread { emit("update-progress", JSONObject().put("value", pct)) }
                                }
                            }
                        }
                    }
                }
                conn.disconnect()
                if (apk.length() < 1024) throw IllegalStateException("安装包不完整")
                runOnUiThread {
                    emit("update-progress", JSONObject().put("value", 100))
                    emit("update-ready", JSONObject()
                        .put("path", apk.absolutePath)
                        .put("size", apk.length()))
                }
            } catch (t: Throwable) {
                runOnUiThread { toast("下载失败：${t.message}") }
            }
        }
    }

    /** 更新日志：整段拉服务器上的 txt 交给前端渲染 */
    private fun fetchUpdateLog() {
        thread {
            try {
                val conn = open(logUrl())
                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("HTTP ${conn.responseCode}")
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                runOnUiThread {
                    emit("update-log", JSONObject().put("ok", true).put("text", text))
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    emit("update-log", JSONObject().put("ok", false).put("text", ""))
                }
            }
        }
    }

    private fun installUpdate(path: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            toast("当前系统版本不支持应用内安装，请手动安装新版")
            return
        }
        val apk = File(path)
        if (!apk.exists() || apk.length() < 1024) {
            toast("安装包不存在或不完整，请重新下载")
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (intent.resolveActivity(packageManager) != null) startActivity(intent)
            else toast("系统没有可用的安装程序")
        } catch (t: Throwable) {
            toast("无法打开安装界面：${t.message}")
        }
    }

    private fun openExternalUrl(url: String) {
        if (!url.startsWith("https://")) return toast("链接无效")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            toast("无法打开浏览器：${t.message}")
        }
    }


    private fun nightModeOf(value: String): Int = when (value) {
        "light" -> AppCompatDelegate.MODE_NIGHT_NO
        "dark" -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    /**
     * 切换主题。
     *
     * Manifest 里声明了 configChanges=uiMode，系统不会自己重建 Activity，
     * 所以改完 localNightMode 要手动 recreate；重建后 onCreate 会按新值加载
     * values-night，颜色与主题一起换掉。
     */
    private fun applyThemeMode(value: String) {
        Prefs.saveTheme(this, value)
        val mode = nightModeOf(value)
        if (delegate.localNightMode == mode) return
        delegate.localNightMode = mode
        recreate()
    }

    /** 应用屏幕方向偏好：车机系统常把界面锁成竖屏，这里给用户一个主动覆盖的入口 */
    /**
     * 应用方向设置。
     *
     * 这里必须用固定的 LANDSCAPE / PORTRAIT，不能用 SENSOR_LANDSCAPE / SENSOR_PORTRAIT：
     * SENSOR 系列要靠传感器判断"当前哪个方向算竖"，车机装死在面板上、传感器不报姿态，
     * 结果是设了竖屏也不转。固定值不依赖传感器，点了就生效。
     */
    private fun applyOrientation(value: String) {
        requestedOrientation = when (value) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    /**
     * 横竖屏切过来时不重建 Activity（manifest 里已声明 orientation|screenSize），
     * 但 layout 与 layout-land 是两套文件，必须手动重新 inflate 并把状态重放一遍，
     * 否则横屏后界面上还是竖屏那一套控件。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val page = uiPage
        try {
            // 手动重载布局（layout 与 layout-land 两套），并按当前真实运行状态恢复
            setContentView(R.layout.activity_main)
            bindUi()
            buildProfileList()
            uiBinding = true
            try {
                findViewById<RadioGroup>(R.id.role)?.check(
                    if (uiRole == "receiver") R.id.role_receive else R.id.role_send
                )
            } finally {
                uiBinding = false
            }
            ready = true
            applyRoleLock(LinkBus.status.running)
            // 把当前状态整体重放一遍，界面才不会回到初始值
            publishConfig()
            publishChecks()
            publishTracks()
            publishBtLabel()
            onStatus(LinkBus.status)
            publishSatellites()
            refreshRoleUi()
            emitLog()
            lastSenderShown = ""
            renderAutoReconnect(true)
            renderPermissionBanner()
            renderStepCard()
            showPage(page)
            Log.i(TAG, "configuration changed: orientation=" + newConfig.orientation + " size=" + newConfig.screenWidthDp + "x" + newConfig.screenHeightDp)
        } catch (t: Throwable) {
            // 旋转/配置变化绝不能把 Activity 弄崩：记录异常并保证状态位复位，界面后续由 onResume/状态流刷新
            uiBinding = false
            ready = true
            Log.w(TAG, "onConfigurationChanged failed", t)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        publishChecks()
        syncOverlay()
        probeRootIfEnabled()
        lspChecked = false
        probeLspRootAsync()
        uiHandler.removeCallbacks(moduleWatch)
        uiHandler.postDelayed(moduleWatch, 1000L)
        publishBtLabel()
        // 网络可能在后台期间变化（连上/断开 Wi-Fi、开热点），回到前台刷新本机地址列表
        renderLanAddrs(true)
        renderVerboseUi()
        if (Prefs.isVerbose(this)) scheduleVerboseExpire()
        // provider 是系统级共享资源，它的创建/撤销只由 ReceiveService 负责：
        // 这里曾经按“服务没在跑”就 release()，但 running 只是内存里的状态位，
        // 服务刚 stopSelf、或状态尚未置位的窗口里会误拆服务正在用的 provider，
        // 导致注入突然失效。Activity 不参与 provider 生命周期。
        if (hasLocationPermission()) satMonitor.start()
        // 从系统授权/设置页回来时，若首次向导仍停在第 2 步，刷新授权状态
        onboardingRefresh?.invoke()
    }

    override fun onPause() {
        resumed = false
        uiHandler.removeCallbacks(moduleWatch)
        persistUiInputs()
        satMonitor.stop()
        syncOverlay()
        super.onPause()
    }

    /**
     * 离开界面时把连接参数输入框（对端 IP / 端口 / 房间码）与 NMEA 端口落盘：
     * 之前这些只在点「开始」或切换开关时才保存，改完直接退出 / 重启会丢失并回到默认值。
     * 运行中连接参数已锁定、且本来就是启动时保存的值，不覆盖。
     */
    private fun persistUiInputs() {
        if (isFinishing || isDestroyed) return
        if (LinkBus.status.running) return
        try {
            val port = findViewById<EditText>(R.id.port)?.text?.toString()?.trim()?.toIntOrNull()
            if (port != null && port in 1024..65535) {
                val sid = findViewById<EditText>(R.id.sid)?.text?.toString()?.trim()?.ifBlank { "8888" } ?: "8888"
                val host = findViewById<EditText>(R.id.host)?.text?.toString()?.trim().orEmpty()
                val interval = when (findViewById<RadioGroup>(R.id.sample)?.checkedRadioButtonId) {
                    R.id.sample_500 -> 500
                    R.id.sample_200 -> 200
                    R.id.sample_100 -> 100
                    else -> 1000
                }
                Prefs.saveSend(this, host, port, sid, interval)
            }
            val nmeaPort = findViewById<EditText>(R.id.nmea_port)?.text?.toString()?.trim()?.toIntOrNull()
            if (nmeaPort != null && nmeaPort in 1024..65535) {
                Prefs.saveNmea(this, Prefs.loadNmeaEnabled(this), nmeaPort)
            }
        } catch (_: Throwable) {
        }
    }

    /** 冷启动恢复上次选择的角色（保存值为 Role 枚举名，兼容大小写）；没有记录时默认发送端 */
    private fun restoreLastRole(): String {
        val last = try { Prefs.loadLastRole(this) } catch (_: Throwable) { "" }
        return if (last.equals("receiver", ignoreCase = true) || last.equals(Role.RECEIVER.name, ignoreCase = true)) {
            "receiver"
        } else "sender"
    }

    override fun onDestroy() {
        LinkBus.remove(this)
        // 静态监听器会持有本 Activity 的回调，页面销毁必须摘掉
        ShizukuHelper.stopObserving()
        stopBtScan()
        satMonitor.stop()
        rateProbe.stop()
        uiHandler.removeCallbacks(remoteExpiry)
        uiHandler.removeCallbacks(verboseExpire)
        ready = false
        super.onDestroy()
    }

    /** 运行中按返回键不直接退出界面：提示服务仍在后台运行，由用户选择后台运行/停止并退出/取消 */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val running = LinkBus.status.running || localLoopRunning
        if (!running || isFinishing || isDestroyed) {
            super.onBackPressed()
            return
        }
        val title = when {
            localLoopRunning -> "本机自测仍在运行"
            LinkBus.status.role == Role.RECEIVER -> "仍在接收定位"
            else -> "仍在共享定位"
        }
        try {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage("退出界面后服务会在后台继续运行（可在通知栏或悬浮窗里停止）。")
                .setPositiveButton("后台运行并退出") { _, _ -> moveTaskToBack(true) }
                .setNeutralButton("停止并退出") { _, _ ->
                    act("stop")
                    finish()
                }
                .setNegativeButton("取消", null)
                .show()
        } catch (t: Throwable) {
            Log.w(TAG, "back pressed dialog failed", t)
            super.onBackPressed()
        }
    }

    override fun onStatus(status: LinkStatus) {
        // 悬浮窗只在后台显示：状态每次变化都对齐一次（服务异步启动时 onPause 可能还没看到 running=true，
        // 若只在 onPause 同步一次会永远错过悬浮窗；停止后这里也会把它收起）
        maybeSyncOverlay()
        val json = JSONObject()
            .put("running", status.running)
            .put("role", status.role.name)
            .put("peer", status.peer)
            .put("online", status.online)
            .put("localIp", status.localIp)
            .put("fixCount", status.fixCount)
            .put("rateHz", status.rateHz)
            .put("rttMs", status.rttMs)
            .put("lossPercent", status.lossPercent)
            .put("lat", status.lat)
            .put("lon", status.lon)
            .put("accuracy", status.accuracy)
            .put("altitude", status.altitude)
            .put("speed", status.speed)
            .put("bearing", status.bearing)
            .put("fixAgeMs", status.fixAgeMs)
            .put("rxCount", status.rxCount)
            .put("txCount", status.txCount)
            .put("verifyAvailable", status.verifyAvailable)
            .put("verifyMock", status.verifyMock)
            .put("verifyProvider", status.verifyProvider)
            .put("verifyLat", status.verifyLat)
            .put("verifyLon", status.verifyLon)
            .put("verifyDeltaM", status.verifyDeltaM)
            .put("fixedName", status.fixedName)
            .put("fixedOverride", status.fixedOverride)
            .put("probing", rateProbe.isRunning)
            .put("nmeaPort", status.nmeaPort)
            .put("nmeaClients", status.nmeaClients)
            .put("bridging", status.bridging)
            .put("rejectedFrames", status.rejectedFrames)
            .put("injectProfile", status.injectProfile)
        emit("status", json)
    }

    override fun onLog(line: String) {
        logLines.addLast(line)
        // 内存最多保留最近 MAX_LOG_KEEP 条，旧的自动丢弃
        while (logLines.size > MAX_LOG_KEEP) logLines.removeFirst()
        emitLog()
    }

    private fun emitLog() {
        emit("log", JSONArray(logLines.toList()))
    }

    override fun onRemoteSatellites(list: List<SatInfo>, from: String) {
        remoteSats = list
        remoteFrom = from
        remoteAt = SystemClock.elapsedRealtime()
        publishSatellites()
        uiHandler.removeCallbacks(remoteExpiry)
        uiHandler.postDelayed(remoteExpiry, 3501)
    }

    private fun publishSatellites() {
        val receiver = LinkBus.status.role == Role.RECEIVER
        val fresh = SystemClock.elapsedRealtime() - remoteAt < 3500
        val items = if (receiver) { if (fresh) remoteSats else emptyList() } else localSats
        lastSatList = items
        val array = JSONArray()
        items.forEach { sat ->
            array.put(JSONObject().put("svid", sat.svid).put("name", Gnss.short(sat.constellation))
                .put("cn0", sat.cn0.toDouble()).put("elevation", sat.elevation.toDouble())
                .put("azimuth", sat.azimuth.toDouble()).put("used", sat.usedInFix)
                .put("band", Gnss.bandLabel(sat.constellation, sat.freqHz))
                .put("freq", (sat.freqHz / 1e6).toDouble()))
        }
        emit("satellites", JSONObject().put("items", array).put("source", if (receiver) {
            if (fresh) "来自发送端 $remoteFrom · 实时同步（${remoteSats.size} 颗）" else "等待发送端卫星数据…"
        } else "本机 GNSS · 实时（${localSats.size} 颗）"))
    }

    private fun publishChecks() {
        val access = engine.describe()
        emit("checks", JSONObject().put("location", hasLocationPermission()).put("dev", access.devOptions)
            .put("mock", access.granted || mockAccessOk()).put("battery", isIgnoringBattery())
            .put("background", hasBackgroundLocation())
            .put("keepAlive", keepAlive)
            .put("overlay", OverlayHud.canDraw(this)))
        // 授权机制按系统版本分档，界面据此显示不同步骤与命令
        emit("access", JSONObject()
            .put("sdk", access.sdk)
            .put("androidName", access.androidName)
            .put("tier", if (access.tier == MockLocationEngine.Tier.LEGACY) "legacy" else "appops")
            .put("granted", access.granted)
            .put("switchOn", access.switchOn)
            .put("permission", access.permission)
            .put("devOptions", access.devOptions)
            .put("settingsPage", access.settingsPage)
            .put("adb", access.adb)
            .put("adbCheck", access.adbCheck)
            .put("steps", access.steps)
            .put("why", access.why))
        refreshShizukuUi()
        refreshRootUi()
    }

    /**
     * Shizuku 区块的四态渲染：未安装 / 待授权 / 已授权可关闭 / 已关闭可恢复。
     *
     * 每次都重新问一遍 Shizuku，而不是缓存本地布尔值 —— 授权是跨进程事件，
     * 用户可能刚在 Shizuku 弹窗里点了允许，界面必须立刻反映出来。
     * 注意这里只查 binder 与权限（纯内存/一次 Binder 调用），不执行 shell 命令，
     * 避免在主线程上等一个子进程。
     */
    /**
     * Shizuku 区渲染：徽章区分「未安装 / 已安装但服务未启动 / 待授权 / 可启用 / 已启用」，
     * 子开关只有在服务可用且已授权时才能操作，主开关点击未授权会自动拉起授权。
     */
    private fun refreshShizukuUi() {
        if (!ready || isDestroyed) return
        val state = findViewById<TextView>(R.id.shizuku_state) ?: return
        val btn = findViewById<Button>(R.id.btn_shizuku)
        val tag = findViewById<TextView>(R.id.shizuku_tag)
        val installed = ShizukuHelper.isInstalled(this)
        val available = ShizukuHelper.isAvailable()
        val granted = available && ShizukuHelper.hasPermission()
        val enabled = Prefs.loadShizukuEnabled(this)

        fun badge(text: String, colorRes: Int, bgRes: Int) {
            tag?.apply {
                this.text = text
                setTextColor(ContextCompat.getColor(context, colorRes))
                setBackgroundResource(bgRes)
            }
        }

        when {
            !installed && !available -> {
                btn?.apply { visibility = View.VISIBLE; text = "Shizuku 未安装（去了解）" }
                state.text = "未检测到 Shizuku。安装并启动 Shizuku 后回到本页点「刷新状态」即可识别。"
                badge("未安装", R.color.text_secondary, R.drawable.bg_tag_idle)
            }
            !available -> {
                btn?.apply { visibility = View.VISIBLE; text = "重新检测" }
                state.text = "已安装 Shizuku，但服务尚未启动。请先在 Shizuku App 内通过无线调试或电脑 ADB 启动服务，再点「刷新状态」。"
                badge("已安装但服务未启动", R.color.warn, R.drawable.bg_tag_warn)
            }
            !granted -> {
                btn?.apply { visibility = View.VISIBLE; text = "请求 Shizuku 授权" }
                state.text = "已检测到 Shizuku 服务，尚未授权。点按钮后在弹窗里选择「允许」。"
                badge("待授权", R.color.warn, R.drawable.bg_tag_warn)
            }
            enabled -> {
                btn?.visibility = View.GONE
                state.text = "已授权并启用：下方开关可控制自动防冻结、关闭融合定位与 Shell 兜底。"
                badge("已启用", R.color.ok, R.drawable.bg_tag_ok)
            }
            else -> {
                btn?.visibility = View.GONE
                state.text = "已授权。打开下方「启用 Shizuku 增强」即可使用各增强开关。"
                badge("可启用", R.color.brand, R.drawable.bg_tag)
            }
        }
        val readySub = granted
        for (id in listOf(R.id.shizuku_boost, R.id.shizuku_fused_off, R.id.shizuku_shell_fallback)) {
            findViewById<SwitchCompat>(id)?.apply {
                isEnabled = readySub
                alpha = if (readySub) 1f else 0.5f
            }
        }
        findViewById<SwitchCompat>(R.id.shizuku_enabled)?.apply {
            isEnabled = true
            alpha = 1f
        }
    }

    // ---------------------------------------------------------------- Root 注入（接收端）

    /**
     * 接收端注入授权是否就绪：普通方式已在开发者选项里选中本应用，
     * 或 Root 注入已启用且已获得 root 权限（由 root 自动写 AppOps，无需开发者选项）。
     */
    private fun mockAccessOk(): Boolean =
        engine.isSelectedAsMockApp() || (Prefs.loadRootEnabled(this) && RootHelper.isGranted())

    /** Root 区渲染：未 Root / 待授权 / 未授权 / 已授权 / 已启用；只读 RootHelper 缓存，不执行 su */
    private fun refreshRootUi() {
        if (!ready || isDestroyed) return
        val state = findViewById<TextView>(R.id.root_state) ?: return
        val btn = findViewById<Button>(R.id.btn_root)
        val tag = findViewById<TextView>(R.id.root_tag)
        val swEnabled = findViewById<SwitchCompat>(R.id.root_enabled)
        val swFused = findViewById<SwitchCompat>(R.id.root_fused_off)
        val rooted = RootHelper.isRooted()
        val probed = RootHelper.isProbed()
        val granted = rooted && RootHelper.isGranted()
        val enabled = Prefs.loadRootEnabled(this)

        fun badge(text: String, colorRes: Int, bgRes: Int) {
            tag?.apply {
                this.text = text
                setTextColor(ContextCompat.getColor(context, colorRes))
                setBackgroundResource(bgRes)
            }
        }

        when {
            !rooted -> {
                btn?.apply { visibility = View.VISIBLE; text = "重新检测 Root"; isEnabled = !rootBusy }
                state.text = "未检测到 root（su）。本机不是 root 设备，无法启用 Root 注入；可继续使用开发者选项或 Shizuku 方式授权模拟位置。"
                badge("未 Root", R.color.text_secondary, R.drawable.bg_tag_idle)
            }
            !probed -> {
                btn?.apply { visibility = View.VISIBLE; text = "检测并授权 Root"; isEnabled = !rootBusy }
                state.text = "检测到 su。点按钮后由 root 管理器（Magisk / SuperSU / KernelSU 等）弹窗确认授权。"
                badge("待授权", R.color.warn, R.drawable.bg_tag_warn)
            }
            !granted -> {
                btn?.apply { visibility = View.VISIBLE; text = "重新授权 Root"; isEnabled = !rootBusy }
                state.text = "已检测到 su，但尚未获得 root 权限（${RootHelper.lastError ?: "授权被拒绝或超时"}）。点按钮重试，并在 root 管理器弹窗里选择「允许」。"
                badge("未授权", R.color.warn, R.drawable.bg_tag_warn)
            }
            enabled -> {
                btn?.apply { visibility = View.GONE; isEnabled = true }
                state.text = "已获得 root（uid=0）并启用：开始接收时自动授予模拟位置权限、关闭干扰并加入电池白名单，无需在开发者选项里手动选择模拟位置应用。"
                badge("已启用", R.color.ok, R.drawable.bg_tag_ok)
            }
            else -> {
                btn?.apply { visibility = View.GONE; isEnabled = true }
                state.text = "已获得 root 权限（uid=0）。打开「启用 Root 注入」即可使用。"
                badge("已授权", R.color.brand, R.drawable.bg_tag)
            }
        }
        swEnabled?.apply {
            isEnabled = true
            alpha = 1f
        }
        swFused?.apply {
            isEnabled = granted
            alpha = if (granted) 1f else 0.5f
        }
        // LSPosed 模块提示：装了 LSPosed 管理器时提示去启用并勾选作用域（点这行可直接打开）；
        // 管理器被隐藏/改名时用 Root 兜底探测（lspRootDetected），保证任何 root+模块设备都能识别
        val lspPkg = lspCached()
        val lspInstalled = lspPkg != null || lspRootDetected
        renderModuleState(modState = findViewById(R.id.root_module_state), lspInstalled = lspInstalled)
        findViewById<TextView>(R.id.root_lsposed_hint)?.text = when {
            lspPkg != null ->
                "已检测到 LSPosed 管理器。本应用内置 LSPosed 模块：在 LSPosed「模块」中启用 GNSS Link，并把需要伪装的导航/地图/GPS Test App 勾进作用域（只勾需要的即可，不建议全选，如高德、高德车机版、百度、腾讯、Google 地图），强行停止目标 App 后即可隐藏 isMock 标记并把真实卫星数据同步给它们，让它们把注入位置当成真实 GPS 并显示卫星。点此打开 LSPosed 管理器。"
            lspRootDetected ->
                "已通过 Root 检测到 LSPosed 已安装（管理器可能被隐藏或改名）。本应用内置 LSPosed 模块：请在 LSPosed 中启用「GNSS Link」并勾选需要伪装的导航 / 地图 / GPS Test App（作用域，只勾需要的即可，不建议全选），强行停止并重开目标应用后即可隐藏 isMock 并同步真实卫星数据。"
            else ->
                "本应用同时是 LSPosed 模块：设备装有 LSPosed 时，在 LSPosed 管理器中启用「GNSS Link」并勾选需要伪装的导航/地图/GPS Test App（作用域，只勾需要的即可，不建议全选），即可隐藏 isMock 标记并把真实卫星数据同步给它们，让它们把注入位置当成真实 GPS 并显示卫星。"
        }
    }

    /**
     * Root 注入自检：
     *  - 单 Root 自检：注入北京 · 天安门广场坐标（只验证 root 注入通道能否替换系统定位）；
     *  - Root + 模块自检：注入广州 · 广州塔坐标，屏蔽设备自带 GPS（关闭融合定位 + 测试位置顶替 gps/fused），
     *    并模拟真我 GT5 同级全频段 98 条卫星（C/N0 36~46 dB-Hz 强信号）推给模块，GPS Test / 导航软件都能看到。
     */
    private fun startRootSelfTest(module: Boolean) {
        startSatMirror()
        val label = if (module) "Root + 模块注入自检" else "单 Root 注入自检"
        if (!RootHelper.isGranted() || !Prefs.loadRootEnabled(this)) {
            toast("请先完成 Root 授权并打开「启用 Root 注入」")
            return
        }
        if (module && !SatMirrorServer.isModuleOnline()) {
            toast("模块未接入：请在 LSPosed 启用「GNSS Link」并勾选 GPS Test 等目标应用，然后强行停止并重开目标应用")
            return
        }
        val key = if (module) "gd_canton" else "bj_tiananmen"
        val place = Presets.find(key) ?: return
        if (!mockAccessOk()) {
            toast("模拟位置授权尚未就绪，请先确认 Root 授权仍然有效")
            return
        }
        try {
            ReceiveService.selfTest(this, key, module)
            if (module) {
                toast(
                    "$label：广州 · ${place.name}（${place.coordText}）\n" +
                        "模拟 ${SelfTestSats.PRN_COUNT} 颗卫星 ${SelfTestSats.COUNT} 条多频数据（C/N0 36~46 强信号），打开 GPS Test 核对"
                )
            } else {
                toast("$label：北京 · ${place.name}（${place.coordText}）\n打开地图应蓝点落在此处")
            }
        } catch (t: Throwable) {
            toast("$label 启动失败：${t.message}")
        }
    }

    /**
     * 自检「模拟移动」按钮（普通 / 单 Root / Root + 模块 各一个）：
     * 沿真实道路环线按 40 km/h 循环行驶（数据来自 OSRM 真实路网，包含直行、左转、右转）：
     *  - 普通注入 → 上海 · 人民广场—河南路—延安东路环线（3.7 km）；
     *  - 单 Root 注入 → 北京 · 东单—王府井—建国门环线（6.0 km）；
     *  - Root + 模块注入 → 广州 · 广州塔—猎德大桥—花城大道环线（7.8 km），并模拟 10 颗 GPS 卫星。
     * 导航软件里能看到蓝点沿道路持续移动并在路口转向；点主按钮「停止接收」结束。
     */
    private fun startMoveSelfTest(kind: String) {
        startSatMirror()
        val module = kind == "module"
        val root = kind == "root" || module
        if (root) {
            if (!RootHelper.isGranted() || !Prefs.loadRootEnabled(this)) {
                toast("请先完成 Root 授权并打开「启用 Root 注入」")
                return
            }
            if (module && !SatMirrorServer.isModuleOnline()) {
                toast("模块未接入：请在 LSPosed 启用「GNSS Link」并勾选 GPS Test 等目标应用，然后强行停止并重开目标应用")
                return
            }
        }
        if (!mockAccessOk()) {
            publishChecks()
            toast("模拟移动需要模拟位置授权：${engine.describe().steps}")
            return
        }
        val route = when (kind) {
            "root" -> SelfTestRoute.beijingRoute
            "module" -> SelfTestRoute.guangzhouRoute
            else -> SelfTestRoute.shanghaiRoute
        }
        val mode = when (kind) {
            "root" -> "root"
            "module" -> "module"
            else -> null
        }
        val label = when (kind) {
            "root" -> "单 Root 模拟移动"
            "module" -> "Root + 模块模拟移动"
            else -> "普通注入模拟移动"
        }
        try {
            ReceiveService.simulateMove(this, route.key, mode)
            toast(
                "$label：${route.name}\n起点 ${route.startName} → 终点 ${route.endName} · %.1f km · 约 %.1f 分钟 · %.0f km/h\n到终点停留 %.0f 秒后循环；打开导航 / 地图查看".format(
                    java.util.Locale.US,
                    route.totalMeters / 1000.0, route.driveSeconds / 60.0, route.speedMps * 3.6, SelfTestRoute.HOLD_AT_END_SEC
                )
            )
        } catch (t: Throwable) {
            toast("$label 启动失败：${t.message}")
        }
    }

    /**
     * Root 按钮：检测并申请 root 授权（后台线程执行 su -c id，root 管理器弹窗确认）。
     * 已启用 Root 注入时，授权成功会自动重新应用一次（AppOps / 融合定位）。
     */
    private fun onRootClick() {
        if (rootBusy) return
        rootBusy = true
        // 重新探测 su 路径（用户可能刚装好 root 管理器）
        RootHelper.resetProbe()
        LinkBus.log("正在申请 Root 授权（请在弹出的 root 管理器中允许）…")
        toast("请在 root 管理器弹窗中允许 GNSS Link")
        refreshRootUi()
        thread {
            val ok = RootHelper.request()
            uiHandler.post {
                rootBusy = false
                if (isFinishing || isDestroyed) return@post
                if (ok) {
                    LinkBus.log("Root 授权成功（uid=0）")
                    toast("Root 授权成功")
                    probeLspRootAsync()
                } else {
                    val why = RootHelper.lastError ?: "未获得 root 权限"
                    LinkBus.log("Root 授权失败：$why")
                    toast("Root 授权失败：$why")
                }
                if (ok && Prefs.loadRootEnabled(this)) {
                    thread {
                        val msg = try {
                            RootOps.applyStartupBoost(this) + if (Prefs.loadRootFusedOff(this) &&
                                engine.disableFusedLocationViaRoot() == true
                            ) " · 已关闭融合定位" else ""
                        } catch (t: Throwable) {
                            "异常：${t.message}"
                        }
                        LinkBus.log("Root 自动增强：$msg")
                        uiHandler.post {
                            if (isFinishing || isDestroyed) return@post
                            refreshRootUi(); publishChecks(); renderStepCard(); renderHeroSteps()
                        }
                    }
                } else {
                    refreshRootUi()
                    publishChecks()
                    renderStepCard()
                    renderHeroSteps()
                }
            }
        }
    }

    /** 上次已启用 Root 注入时，回到前台后台复查一次授权（可能被 root 管理器撤销） */
    private fun probeRootIfEnabled() {
        if (!Prefs.loadRootEnabled(this)) return
        if (rootBusy) return
        if (!RootHelper.isRooted()) return
        if (RootHelper.isProbed() && RootHelper.isGranted()) return
        rootBusy = true
        thread {
            val ok = RootHelper.request()
            if (ok) {
                try {
                    RootOps.applyStartupBoost(this)
                } catch (_: Throwable) {
                }
            }
            uiHandler.post {
                rootBusy = false
                if (isFinishing || isDestroyed) return@post
                if (!ok) LinkBus.log("Root 授权失效：${RootHelper.lastError ?: "请到授权页 Root 注入卡片重新授权"}")
                refreshRootUi()
                publishChecks()
                renderStepCard()
                renderHeroSteps()
            }
        }
    }

    private fun setRootEnabled(on: Boolean) {
        if (!on) {
            Prefs.saveRootEnabled(this, false)
            LinkBus.log("已关闭 Root 注入")
            refreshRootUi()
            publishChecks()
            return
        }
        if (!RootHelper.isRooted()) {
            revertSwitch(R.id.root_enabled, false)
            toast("未检测到 root（su），无法启用 Root 注入")
            return
        }
        Prefs.saveRootEnabled(this, true)
        LinkBus.log("正在启用 Root 注入…")
        thread {
            val ok = RootHelper.isGranted() || RootHelper.request()
            if (ok) {
                val msg = try {
                    RootOps.applyStartupBoost(this) + if (Prefs.loadRootFusedOff(this) &&
                        engine.disableFusedLocationViaRoot() == true
                    ) " · 已关闭融合定位" else ""
                } catch (t: Throwable) {
                    "异常：${t.message}"
                }
                LinkBus.log("已开启 Root 注入：$msg")
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    toast("Root 注入已开启")
                    refreshRootUi()
                    publishChecks()
                    renderStepCard()
                    renderHeroSteps()
                }
            } else {
                val why = RootHelper.lastError ?: "未获得 root 权限"
                LinkBus.log("Root 授权失败：$why")
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    Prefs.saveRootEnabled(this, false)
                    revertSwitch(R.id.root_enabled, false)
                    toast("Root 授权失败：$why")
                    refreshRootUi()
                    publishChecks()
                }
            }
        }
    }

    /** 启动本机卫星镜像（幂等）：接收服务启动时也会调用；模块接入回调写运行日志 */
    private fun startSatMirror() {
        try {
            SatMirrorServer.start { pkg ->
                val who = if (pkg == packageName) "GNSS Link 自身进程" else pkg
                LinkBus.log("LSPosed 模块已接入：$who（isMock 隐藏与卫星数据同步已生效）")
                uiHandler.post { if (!isFinishing && !isDestroyed) refreshRootUi() }
            }
        } catch (_: Throwable) {
        }
    }

    /** LSPosed 管理器包名缓存：Root 卡片随状态流刷新时不必反复查 PackageManager；回到前台清缓存重查 */
    private var lspChecked = false
    private var lspPkgCache: String? = null

    /** Root 兜底探测结果：LSPosed 已安装（管理器隐藏/改名时 PackageManager 查不到，但 /data/adb/lspd 等文件在） */
    @Volatile
    private var lspRootDetected = false
    @Volatile
    private var lspRootProbed = false

    /** 访问授权页时每秒刷新 Root/模块状态（模块接入/断开、Root 探测结果都能及时反映，不依赖服务运行） */
    private val moduleWatch = object : Runnable {
        override fun run() {
            if (!resumed || isFinishing || isDestroyed) return
            if (uiPage == "access") refreshRootUi()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private fun lspCached(): String? {
        if (!lspChecked) {
            lspPkgCache = lsposedPackage()
            lspChecked = true
        }
        return lspPkgCache
    }

    /**
     * Root 兜底探测 LSPosed 是否安装：部分设备把管理器隐藏/改名（防检测），PackageManager 查不到，
     * 但 root 下 /data/adb/lspd 或 /data/adb/modules 里的 lsposed 模块目录一定存在。
     */
    private fun probeLspRootAsync() {
        if (lspRootProbed || lspRootDetected) return
        if (!RootHelper.isGranted()) return
        lspRootProbed = true
        thread {
            val found = try {
                val r = RootHelper.run(
                    "ls /data/adb/lspd 2>/dev/null; " +
                        "ls -d /data/adb/modules/*lsposed* /data/adb/modules/*LSPosed* 2>/dev/null; " +
                        "ls -d /data/adb/modules/*zygisk*lsposed* 2>/dev/null",
                    3000L
                )
                !r?.second.isNullOrBlank()
            } catch (_: Throwable) {
                false
            }
            if (found) {
                lspRootDetected = true
                uiHandler.post { if (!isFinishing && !isDestroyed) refreshRootUi() }
            }
        }
    }

    /**
     * 模块运行状态（正常 / 待接入 / 未检测到 LSPosed），显示在 Root 注入卡片里：
     *  - 正常：LSPosed 模块已在某个目标应用进程接入卫星镜像（发过 HELLO），isMock 隐藏与卫星同步真实生效；
     *  - 待接入：装了 LSPosed 管理器，但还没有目标应用被注入（多半是升级模块后没重启目标应用，或没勾作用域）；
     *  - 未检测到：没有 LSPosed 管理器，仅 Root 注入生效。
     */
    private fun renderModuleState(modState: android.widget.TextView?, lspInstalled: Boolean) {
        if (modState == null) return
        val pkgs = try { SatMirrorServer.onlineModulePackages() } catch (_: Throwable) { emptyList() }
        when {
            pkgs.isNotEmpty() -> {
                val list = pkgs.distinct().joinToString("、") { if (it == packageName) "GNSS Link 自身" else it }
                modState.text = "模块状态：正常 · 已接入 ${pkgs.distinct().size} 个进程（$list）；isMock 隐藏与卫星数据同步已生效"
                modState.setTextColor(ContextCompat.getColor(this, R.color.ok))
            }
            lspInstalled -> {
                modState.text = "模块状态：待接入 · 已检测到 LSPosed，但还没有目标应用接入。请在 LSPosed 中启用「GNSS Link」并勾选地图 / 导航 / GPS Test，然后强行停止并重新打开该应用（升级模块后必须重启目标应用才会加载新模块）。"
                modState.setTextColor(ContextCompat.getColor(this, R.color.warn))
            }
            else -> {
                modState.text = "模块状态：未检测到 LSPosed · 当前只有 Root 注入生效（安装 LSPosed 并启用本模块后，可隐藏 isMock 并同步卫星数据）"
                modState.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
    }

    /** LSPosed / EdXposed 管理器包名（装了才显示引导并可一键打开） */
    private fun lsposedPackage(): String? {
        for (p in listOf(
            "org.lsposed.manager",
            "io.github.lsposed.manager",
            "org.meowcat.edxposed.manager",
            "de.robv.android.xposed.installer"
        )) {
            try {
                packageManager.getPackageInfo(p, 0)
                return p
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /** 打开 LSPosed 管理器；未安装时给出说明 */
    private fun openLsposedManager() {
        val p = lsposedPackage()
        if (p == null) {
            if (lspRootDetected) {
                toast("LSPosed 已安装但管理器被隐藏/改名，无法直接打开；请从 LSPosed 通知或隐藏后的管理器图标进入，启用「GNSS Link」并勾选作用域")
            } else {
                toast("未检测到 LSPosed 管理器；设备装有 LSPosed 时可在管理器中启用「GNSS Link」模块并勾选作用域")
            }
            return
        }
        try {
            val i = packageManager.getLaunchIntentForPackage(p) ?: Intent().setPackage(p)
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            toast("无法打开 LSPosed 管理器：${t.message}")
        }
    }

    private fun setRootFusedOff(on: Boolean) {
        if (!RootHelper.isGranted()) {
            revertSwitch(R.id.root_fused_off, false)
            toast("请先完成 Root 授权")
            return
        }
        Prefs.saveRootFusedOff(this, on)
        thread {
            val ok = try {
                if (on) engine.disableFusedLocationViaRoot() else engine.restoreFusedLocationViaRoot()
            } catch (_: Throwable) {
                null
            }
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                when (ok) {
                    true -> {
                        val msg = if (on) "Root：已关闭系统融合定位（location_mode=1，仅 GPS/传感器）"
                        else "Root：已恢复系统高精度定位（location_mode=3）"
                        LinkBus.log(msg)
                        toast(if (on) "已关闭融合定位" else "已恢复高精度定位")
                    }
                    false -> {
                        Prefs.saveRootFusedOff(this, !on)
                        revertSwitch(R.id.root_fused_off, !on)
                        LinkBus.log("Root 命令被拒绝：${RootHelper.lastError ?: "退出码非 0"}")
                        toast("执行失败，请确认 root 授权仍然有效")
                    }
                    null -> {
                        Prefs.saveRootFusedOff(this, !on)
                        revertSwitch(R.id.root_fused_off, !on)
                        LinkBus.log("Root 命令未执行：${RootHelper.lastError ?: "Root 不可用或未授权"}")
                        toast("Root 不可用，操作未执行")
                    }
                }
                refreshRootUi()
                publishChecks()
            }
        }
    }

    /**
     * Shizuku 按钮的唯一入口：未安装→引导安装，未授权→申请，已授权→切换 location_mode。
     * 执行 shell 命令必须离开主线程（要跨进程等子进程退出），结果回到主线程再刷 UI。
     */
    /**
     * Shizuku 主按钮：未安装→引导安装；已安装未启动服务→提示启动；未授权→请求授权；已授权→提示使用下方开关。
     */
    private fun onShizukuClick() {
        if (!ShizukuHelper.isAvailable()) {
            if (ShizukuHelper.isInstalled(this)) {
                toast("Shizuku 服务未启动：请先在 Shizuku App 内启动服务，再点「刷新状态」")
            } else {
                LinkBus.log("未检测到 Shizuku，无法启用增强")
                toast("请先安装并启动 Shizuku，授权后再回来")
                openExternalUrl("https://shizuku.rikka.app/")
            }
            return
        }
        if (!ShizukuHelper.hasPermission()) {
            LinkBus.log("正在请求 Shizuku 授权…")
            ShizukuHelper.requestPermission(SHIZUKU_REQUEST_CODE)
            toast("请在 Shizuku 弹窗中允许授权")
            return
        }
        refreshShizukuUi()
        toast("Shizuku 已授权，可用下方开关启用各项增强")
    }

    // ---------------------------------------------------------------- Shizuku 增强开关
    /** 授权可用才允许打开增强开关；不可用时引导启动服务或授权 */
    private fun ensureShizukuReady(): Boolean {
        if (!ShizukuHelper.isAvailable()) {
            toast("未检测到 Shizuku 服务：请先安装并启动 Shizuku")
            return false
        }
        if (!ShizukuHelper.hasPermission()) {
            ShizukuHelper.requestPermission(SHIZUKU_REQUEST_CODE)
            toast("请先在 Shizuku 弹窗中允许授权，再打开该开关")
            return false
        }
        return true
    }

    private fun revertSwitch(id: Int, value: Boolean) {
        uiBinding = true
        try {
            setSwitch(id, value)
        } finally {
            uiBinding = false
        }
    }

    private fun setShizukuEnabled(on: Boolean) {
        Prefs.saveShizukuEnabled(this, on)
        LinkBus.log(if (on) "已开启 Shizuku 增强" else "已关闭 Shizuku 增强")
        if (on && !ensureShizukuReady()) {
            refreshShizukuUi()
            return
        }
        if (!on) {
            thread {
                try {
                    if (MockLocationEngine.fusedDisabledByUs) engine.restoreFusedLocationAny()
                    val msg = ShizukuOps.restoreScans(this)
                    if (msg.isNotBlank()) LinkBus.log(msg)
                } catch (_: Throwable) {
                }
                uiHandler.post {
                    if (!isFinishing && !isDestroyed) {
                        refreshShizukuUi()
                        publishChecks()
                    }
                }
            }
        }
        refreshShizukuUi()
    }

    private fun setShizukuBoost(on: Boolean) {
        if (on && !ensureShizukuReady()) {
            revertSwitch(R.id.shizuku_boost, false)
            return
        }
        Prefs.saveShizukuBoost(this, on)
        if (!on) {
            LinkBus.log("已关闭启动自动增强")
            thread {
                val msg = ShizukuOps.restoreScans(this)
                if (msg.isNotBlank()) LinkBus.log(msg)
            }
            refreshShizukuUi()
            return
        }
        thread {
            val msg = try {
                ShizukuOps.applyStartupBoost(this)
            } catch (t: Throwable) {
                "自动增强失败：${t.message}"
            }
            LinkBus.log("Shizuku 自动增强：$msg")
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                toast("自动增强已应用：$msg")
                refreshShizukuUi()
            }
        }
    }

    private fun setShizukuFusedOff(on: Boolean) {
        if (on && !ensureShizukuReady()) {
            revertSwitch(R.id.shizuku_fused_off, false)
            return
        }
        Prefs.saveShizukuFusedOff(this, on)
        thread {
            val ok = try {
                if (on) engine.disableFusedLocationViaShizuku() else engine.restoreFusedLocationViaShizuku()
            } catch (_: Throwable) {
                null
            }
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                when (ok) {
                    true -> {
                        val msg = if (on) "已关闭系统融合定位（location_mode=1，仅 GPS/传感器）"
                        else "已恢复系统高精度定位（location_mode=3）"
                        LinkBus.log(msg)
                        toast(if (on) "已关闭融合定位" else "已恢复高精度定位")
                    }
                    false -> {
                        Prefs.saveShizukuFusedOff(this, !on)
                        revertSwitch(R.id.shizuku_fused_off, !on)
                        LinkBus.log("Shizuku 命令被拒绝：${ShizukuHelper.lastError ?: "退出码非 0"}")
                        toast("执行失败，请确认 Shizuku 仍在运行")
                    }
                    null -> {
                        Prefs.saveShizukuFusedOff(this, !on)
                        revertSwitch(R.id.shizuku_fused_off, !on)
                        LinkBus.log("Shizuku 命令未执行：${ShizukuHelper.lastError ?: "服务不可用或未授权"}")
                        toast("Shizuku 不可用，操作未执行")
                    }
                }
                refreshShizukuUi()
                publishChecks()
            }
        }
    }

    private fun setShizukuFallback(on: Boolean) {
        if (on && !ensureShizukuReady()) {
            revertSwitch(R.id.shizuku_shell_fallback, false)
            return
        }
        Prefs.saveShizukuFallback(this, on)
        LinkBus.log(if (on) "已开启 Shell 通道兜底" else "已关闭 Shell 通道兜底")
        refreshShizukuUi()
    }

    /** Android 10 起「始终允许」必须由用户在设置页手动开启，无法用运行时弹窗申请 */
    private fun hasBackgroundLocation(): Boolean =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) true
        else ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            toast("无法打开应用设置：${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun publishBtLabel() {
        val name = try {
            (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.getRemoteDevice(btMac)?.name
        } catch (_: Exception) { null }
        emit("bt", name ?: btMac.ifBlank { "未选择设备" })
    }

    private fun runProbe() {
        if (LinkBus.status.running) { toast("请先停止共享或接收再检测"); return }
        withPermission {
            emit("probe", JSONObject().put("running", true).put("message", "检测中，请保持室外或窗边…"))
            rateProbe.start { r -> emit("probe", JSONObject().put("running", false).put("message", "${r.note}（${r.samples} 个样本）")) }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
    /** 关于页「内核」一栏：直接报系统版本，便于排查车机 ROM 差异 */
    private fun engineLabel(): String = "原生 · Android ${Build.VERSION.RELEASE}"

    /**
     * 切换后台保活。
     *
     * 没有悬浮窗权限时不阻断开关 —— 保活仍有常驻通知这一层，只是效果弱一点，
     * 所以这里只提示并引导去授权，用户拒绝也照常保存开关状态。
     */
    private fun setKeepAlive(enabled: Boolean) {
        keepAlive = enabled
        Prefs.saveKeepAlive(this, enabled)
        // 开关可能在授权页，也可能由连接页快捷按钮/悬浮窗入口触发，统一回写开关状态
        val keepSwitch = findViewById<SwitchCompat>(R.id.keepalive)
        if (keepSwitch != null && keepSwitch.isChecked != enabled) {
            uiBinding = true
            try {
                keepSwitch.isChecked = enabled
            } finally {
                uiBinding = false
            }
        }
        if (enabled && !OverlayHud.canDraw(this)) {
            toast("未授予悬浮窗权限，保活只依赖常驻通知")
            requestOverlayPermission()
        }
        if (!enabled) OverlayHud.hide()
        syncOverlay()
        publishChecks()
    }

    /**
     * 状态流触发的按需同步：只在「该显示但没显示 / 不该显示却显示着」时才做系统调用，避免每秒 add/remove 或重复查询权限。
     * 规则：只要保活开关开着、服务在跑、有悬浮窗权限就显示 —— App 在前台（任意页签）也显示，不再只限于后台。
     */
    private fun maybeSyncOverlay() {
        val want = keepAlive && LinkBus.status.running
        val showing = OverlayHud.isShowing()
        if (want == showing) {
            if (showing) OverlayHud.update(LinkBus.status)
            return
        }
        if (want && !OverlayHud.canDraw(this)) return
        syncOverlay()
    }

    /** 保活开关 + 服务运行中 + 悬浮窗权限：满足即显示（前台界面内、切换任意页签都保留） */
    private fun syncOverlay() {
        val shouldShow = keepAlive && LinkBus.status.running && OverlayHud.canDraw(this)
        if (shouldShow) {
            OverlayHud.show(this)
            OverlayHud.update(LinkBus.status)
        } else {
            OverlayHud.hide()
        }
    }

    /** 跳悬浮窗授权页；部分车机把这个页面裁了，退到应用详情页让用户自己找 */
    private fun requestOverlayPermission() {
        val deep = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (tryStart(deep)) return
        if (tryStart(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))) return
        openAppSettings()
    }

    private fun tryStart(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (t: Throwable) {
        false
    }

    private fun isIgnoringBattery(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Throwable) {
            true
        }
    }

    private fun requestIgnoreBattery() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (t: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
                toast("无法打开电池优化设置，请手动在系统设置里允许后台运行")
            }
        }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    private fun withPermission(action: () -> Unit) {
        val needed = buildList {
            if (!hasLocationPermission()) {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            // 蓝牙链路（RFCOMM 搜索配对 / BLE 收发）在 Android 12+ 都需要 CONNECT；
            // 按界面当前选中的传输方式判断，不能只看启动时缓存的 useBt（切到蓝牙后还没点开始）
            val btLink = currentLink() != "udp"
            if ((useBt || btLink) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.BLUETOOTH_CONNECT
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            // 搜索周围设备（经典蓝牙配对选设备、BLE 接收端广播/发送端扫描）需要 SCAN
            if ((btLink || Prefs.loadLink(this@MainActivity) != "udp") &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.BLUETOOTH_SCAN
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if ((btLink || Prefs.loadLink(this@MainActivity) == "ble") &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.BLUETOOTH_ADVERTISE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
        }
        if (needed.isEmpty()) {
            action()
        } else if (needed.contains(Manifest.permission.ACCESS_FINE_LOCATION) && locationPermanentlyDenied()) {
            // 系统不会再弹授权框，直接带去设置页，避免点了没反应
            toast("定位权限已被禁止弹窗，请在应用设置中开启")
            publishChecks()
            openAppSettings()
        } else {
            pendingAction = action
            permLauncher.launch(needed.toTypedArray())
        }
    }


}
