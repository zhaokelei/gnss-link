package top.wxip.gpslink.mock

import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import top.wxip.gpslink.core.LinkBus
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Shizuku 轻封装。
 *
 * 目的只有一个：借 Shizuku 的 shell 身份执行 `settings put secure location_mode 1`，
 * 关掉 Wi-Fi/基站融合定位，避免导航 App 一瞬间显示注入点后又跳回真实位置。
 *
 * 设计约束：
 *  - Shizuku 官方库 minSdk 是 23/24，本项目 minSdk 19。所有与 Shizuku 类型相关的代码
 *    都收在 [Impl] 里，低版本设备上只会走 [isAvailable] 的 SDK 判断直接返回 false，
 *    [Impl] 不会被加载；
 *  - 任何方法碰到 Throwable（含 NoClassDefFoundError / VerifyError / RemoteException /
 *    SecurityException）一律返回 null/false，绝不让调用方崩溃。
 */
object ShizukuHelper {

    private const val TAG = "ShizukuHelper"

    /** 单条命令最多读这么多输出，防止异常命令把内存吃满 */
    private const val MAX_OUTPUT = 64 * 1024

    /** 最近一次失败原因，方便在日志里定位（成功时置空） */
    @Volatile
    var lastError: String? = null
        private set

    private fun note(t: Throwable) {
        lastError = "${t.javaClass.simpleName}: ${t.message}"
        Log.w(TAG, "shizuku op failed", t)
    }

    /** Shizuku 服务是否可用（binder 存活）。Android 6.0 以下 Shizuku 本身不支持，恒 false */
    fun isAvailable(): Boolean = try {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Impl.ping()
    } catch (t: Throwable) {
        note(t)
        false
    }

    /** Shizuku App 是否已安装（用于区分「未安装」与「已安装但服务未启动」） */
    fun isInstalled(ctx: android.content.Context): Boolean {
        for (pkg in listOf("moe.shizuku.manager", "moe.shizuku.privileged.api")) {
            try {
                ctx.packageManager.getPackageInfo(pkg, 0)
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    /** 是否已获得 Shizuku 授权（用户在 Shizuku 里点了「允许」） */
    fun hasPermission(): Boolean = try {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) false else Impl.granted()
    } catch (t: Throwable) {
        note(t)
        false
    }

    /** 请求授权；结果通过 [startObserving] 注册的回调通知 */
    fun requestPermission(requestCode: Int = 1001) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            Impl.request(requestCode)
        } catch (t: Throwable) {
            note(t)
        }
    }

    /**
     * 监听 binder 就绪与授权结果。回调可能在主线程也可能在其他线程，调用方自行切线程。
     * 重复调用只会覆盖回调，不会重复注册监听器。
     */
    fun startObserving(onChange: () -> Unit) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            Impl.observe(onChange)
        } catch (t: Throwable) {
            note(t)
        }
    }

    /** 页面销毁时调用，避免静态监听器持有 Activity */
    fun stopObserving() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            Impl.unobserve()
        } catch (t: Throwable) {
            note(t)
        }
    }

    /**
     * 以 shell 身份执行命令，返回 (退出码, 输出)。
     *
     * Shizuku 13.x 已经移除了 `Shizuku.newProcess` 静态方法，这里直接走
     * IShizukuService.newProcess —— 服务端仍然保留该方法，调用方只要持有
     * moe.shizuku.manager.permission.API_V23 就能用。
     */
    fun runShell(command: String): Pair<Int, String>? = try {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) null
        else if (!Impl.ping() || !Impl.granted()) null
        else Impl.exec(command)
    } catch (t: Throwable) {
        note(t)
        null
    }

    /** 当前 location_mode：0=关闭 1=仅GPS/传感器 2=省电/仅网络 3=高精度 */
    fun getLocationMode(): Int? {
        return try {
            val r = runShell("settings get secure location_mode") ?: return null
            if (r.first != 0) null
            else r.second.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.toIntOrNull()
        } catch (t: Throwable) {
            note(t)
            null
        }
    }

    /** 写入 location_mode，退出码 0 视为成功；Shizuku 不可用返回 null */
    fun setLocationMode(mode: Int): Boolean? {
        return try {
            val r = runShell("settings put secure location_mode $mode") ?: return null
            val ok = r.first == 0
            lastError = if (ok) null else "exit=${r.first} ${r.second}"
            Log.i(TAG, "settings put secure location_mode $mode -> exit=${r.first} ${r.second}")
            ok
        } catch (t: Throwable) {
            note(t)
            null
        }
    }

    /**
     * 用 Shizuku 自动把本应用设为模拟位置应用。
     * 等价于开发者选项里手动选一遍，但不用用户自己翻菜单（部分车机把开发者选项裁掉了）。
     * @return null = Shizuku 不可用/未授权；true/false = 命令执行结果
     */
    fun grantMockLocation(pkg: String): Boolean? {
        return try {
            val r = runShell("appops set $pkg android:mock_location allow") ?: return null
            val ok = r.first == 0
            lastError = if (ok) null else "exit=${r.first} ${r.second}"
            Log.i(TAG, "appops mock_location -> exit=${r.first} ${r.second}")
            ok
        } catch (t: Throwable) {
            note(t)
            null
        }
    }

    /**
     * 用 Shizuku 把本应用加入 Doze 电池优化白名单，降低后台被冻结/清理的概率。
     * @return null = Shizuku 不可用/未授权；true/false = 命令执行结果
     */
    fun whitelistBattery(pkg: String): Boolean? {
        return try {
            val r = runShell("dumpsys deviceidle whitelist +$pkg") ?: return null
            val ok = r.first == 0
            lastError = if (ok) null else "exit=${r.first} ${r.second}"
            Log.i(TAG, "deviceidle whitelist -> exit=${r.first} ${r.second}")
            ok
        } catch (t: Throwable) {
            note(t)
            null
        }
    }

    /**
     * 所有真正接触 Shizuku 类的代码都关在这里：低版本设备上这个 object 不会被初始化，
     * 也就不会因为缺类而抛错。
     */
    private object Impl {

        private var onChange: (() -> Unit)? = null
        private var binderListener: rikka.shizuku.Shizuku.OnBinderReceivedListener? = null
        private var permissionListener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener? = null

        fun ping(): Boolean =
            rikka.shizuku.Shizuku.pingBinder() &&
                // 13.x 的 API 不再兼容 v11 之前的 Shizuku（权限模型完全不同），直接当作不可用
                !rikka.shizuku.Shizuku.isPreV11()

        fun granted(): Boolean =
            rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

        fun request(requestCode: Int) {
            rikka.shizuku.Shizuku.requestPermission(requestCode)
        }

        fun observe(callback: () -> Unit) {
            onChange = callback
            if (binderListener == null) {
                val bl = rikka.shizuku.Shizuku.OnBinderReceivedListener {
                    Log.i(TAG, "binder received")
                    onChange?.invoke()
                }
                binderListener = bl
                // sticky 版本：注册时若 binder 已就绪会立刻回调一次，省掉「必须重启页面」的坑
                rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(bl)
            }
            if (permissionListener == null) {
                val pl = rikka.shizuku.Shizuku.OnRequestPermissionResultListener { _, grantResult ->
                    val ok = grantResult == PackageManager.PERMISSION_GRANTED
                    LinkBus.log(if (ok) "Shizuku 授权成功" else "Shizuku 授权被拒绝")
                    onChange?.invoke()
                }
                permissionListener = pl
                rikka.shizuku.Shizuku.addRequestPermissionResultListener(pl)
            }
        }

        fun unobserve() {
            binderListener?.let { rikka.shizuku.Shizuku.removeBinderReceivedListener(it) }
            permissionListener?.let { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(it) }
            binderListener = null
            permissionListener = null
            onChange = null
        }

        fun exec(command: String): Pair<Int, String>? {
            val binder = rikka.shizuku.Shizuku.getBinder() ?: return null
            val service = moe.shizuku.server.IShizukuService.Stub.asInterface(binder) ?: return null
            val process = service.newProcess(arrayOf("sh", "-c", command), null, null) ?: return null
            val out = ByteArrayOutputStream()
            try {
                drain(ParcelFileDescriptor.AutoCloseInputStream(process.inputStream), out)
                // stderr 单独读一遍拼在末尾：settings 失败时原因在 stderr
                drain(ParcelFileDescriptor.AutoCloseInputStream(process.errorStream), out)
                val code = process.waitFor()
                return code to out.toString("UTF-8").trim()
            } finally {
                try {
                    process.destroy()
                } catch (_: Throwable) {
                }
            }
        }

        private fun drain(input: InputStream, out: ByteArrayOutputStream) {
            input.use { stream ->
                val buf = ByteArray(4096)
                var total = 0
                while (total < MAX_OUTPUT) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
            }
        }
    }
}
