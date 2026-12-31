package top.wxip.gpslink.mock

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Root（su）轻封装：检测 root 环境、向 root 管理器申请授权、执行 root 命令。
 *
 * 设计约束：
 *  - 所有会真正执行 su 的方法（[request] / [run]）都可能阻塞（首次授权要等用户在
 *    Magisk / SuperSU / KernelSU 弹窗里点允许），调用方必须在后台线程执行；
 *    界面只读 [isRooted] / [isProbed] / [isGranted] 这些缓存值，主线程不跑子进程；
 *  - 命令统一用 `su -c <cmd>`，遇到只支持 AOSP 风格的老 su（`su 0 sh -c <cmd>`）自动回退重试一次；
 *  - 兼容 Android 4.4（minSdk 19）：不使用 Process.waitFor(timeout) / destroyForcibly 等 API 26 方法，
 *    超时用 CountDownLatch 自己等；
 *  - 任何异常一律吞掉并写入 [lastError]，绝不抛给调用方。
 */
object RootHelper {

    private const val TAG = "RootHelper"

    /** 单条命令最多读这么多输出，防止异常命令把内存吃满 */
    private const val MAX_OUTPUT = 64 * 1024

    /** 等用户在 root 管理器弹窗里点「允许」的时间 */
    private const val AUTH_TIMEOUT_MS = 30_000L

    /** 普通 root 命令超时 */
    private const val CMD_TIMEOUT_MS = 8_000L

    /** 主流 root 方案（Magisk / KernelSU / APatch / SuperSU / 内置 su）常见 su 路径 */
    private val SU_CANDIDATES = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/system/sbin/su",
        "/vendor/bin/su",
        "/data/adb/magisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
        "/debug_ramdisk/su"
    )

    /** 最近一次失败原因（成功或尚未执行时为空） */
    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var suPath: String? = null

    @Volatile
    private var suProbed = false

    /** 最近一次检测是否拿到 uid=0 */
    @Volatile
    private var granted = false

    /** 是否执行过授权检测（区分「还没测」和「测了没授权」） */
    @Volatile
    private var probed = false

    /** 设备上是否存在 su（只做文件探测，不触发授权，可在主线程调用） */
    fun isRooted(): Boolean = findSu(false) != null

    fun findSu(allowPath: Boolean = false): String? {
        suPath?.let { return it }
        if (suProbed) return null
        suProbed = true
        for (p in SU_CANDIDATES) {
            try {
                if (File(p).exists()) {
                    suPath = p
                    return p
                }
            } catch (_: Throwable) {
            }
        }
        if (allowPath) {
            // 自定义路径的 su（已加入 PATH）兜底；只在后台线程（request）里尝试
            try {
                val proc = ProcessBuilder("sh", "-c", "command -v su").redirectErrorStream(true).start()
                val line = proc.inputStream.bufferedReader().use { it.readLine() }?.trim().orEmpty()
                try {
                    proc.waitFor()
                } catch (_: Throwable) {
                }
                if (line.startsWith("/")) {
                    suPath = line
                    return line
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /** 清掉 su 探测缓存（用户点「重新检测」时调用，处理刚装好 root 的情况） */
    fun resetProbe() {
        suProbed = false
        suPath = null
    }

    /** 是否执行过授权检测 */
    fun isProbed(): Boolean = probed

    /** 最近一次检测是否已授权（缓存值，不会触发 su 执行） */
    fun isGranted(): Boolean = granted

    /**
     * 检测并申请 root 授权（阻塞）：执行 `su -c id`，root 管理器会弹窗让用户确认。
     * @return true 表示已获得 uid=0
     */
    fun request(): Boolean {
        lastError = null
        val su = findSu(true)
        if (su == null) {
            granted = false
            probed = true
            lastError = "未检测到 su（设备未 root 或 root 未正确安装）"
            return false
        }
        val r = execSu(su, "id", AUTH_TIMEOUT_MS)
        if (r == null) {
            granted = false
            probed = true
            return false
        }
        val ok = isRootIdentity(r.second)
        granted = ok
        probed = true
        if (!ok) {
            lastError = if (r.first == 0) {
                "su 返回非 root 身份：${r.second.take(120)}"
            } else {
                "root 授权被拒绝或执行失败（exit=${r.first}）"
            }
            Log.w(TAG, "root request failed: $lastError")
        } else {
            Log.i(TAG, "root granted: $su")
        }
        return ok
    }

    /** 以 root 身份执行一条命令；未 root 或未授权返回 null */
    fun run(cmd: String, timeoutMs: Long = CMD_TIMEOUT_MS): Pair<Int, String>? {
        val su = findSu(false) ?: return null
        return execSu(su, cmd, timeoutMs)
    }

    /**
     * 解析 `su -c id` 的输出判断是否为 root 身份。
     * 典型输出：`uid=0(root) gid=0(root) groups=0(root) context=u:r:magisk:s0`
     */
    internal fun isRootIdentity(idOutput: String): Boolean {
        val s = idOutput.trim()
        if (s.isEmpty()) return false
        return Regex("(^|\\s)uid=0(\\s|\\()").containsMatchIn(s)
    }

    private fun execSu(su: String, cmd: String, timeoutMs: Long): Pair<Int, String>? {
        var r = exec(arrayOf(su, "-c", cmd), timeoutMs)
        if (r != null && r.first != 0 && looksLikeUsageError(r.second)) {
            // 老 AOSP su 不支持 -c：按 `su 0 sh -c <cmd>` 再试一次
            val r2 = exec(arrayOf(su, "0", "sh", "-c", cmd), timeoutMs)
            if (r2 != null) r = r2
        }
        return r
    }

    private fun looksLikeUsageError(text: String): Boolean {
        val t = text.lowercase()
        return t.contains("usage:") || t.contains("unknown option") ||
            t.contains("invalid option") || t.contains("illegal option") ||
            t.contains("unrecognized")
    }

    private fun exec(argv: Array<String>, timeoutMs: Long): Pair<Int, String>? {
        return try {
            val proc = ProcessBuilder(*argv).redirectErrorStream(true).start()
            val out = ByteArrayOutputStream()
            val reader = Thread {
                try {
                    proc.inputStream.use { input ->
                        val buf = ByteArray(2048)
                        var total = 0
                        while (total < MAX_OUTPUT) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            reader.isDaemon = true
            reader.start()
            val latch = CountDownLatch(1)
            val waiter = Thread {
                try {
                    proc.waitFor()
                } catch (_: Throwable) {
                } finally {
                    latch.countDown()
                }
            }
            waiter.isDaemon = true
            waiter.start()
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                try {
                    proc.destroy()
                } catch (_: Throwable) {
                }
                lastError = "su 执行超时（${timeoutMs / 1000} 秒内未返回，可能授权弹窗未处理）"
                return null
            }
            reader.join(1200)
            proc.exitValue() to out.toString("UTF-8").trim()
        } catch (t: Throwable) {
            lastError = "执行 su 失败：${t.message ?: t.javaClass.simpleName}"
            Log.w(TAG, "exec su failed", t)
            null
        }
    }
}
