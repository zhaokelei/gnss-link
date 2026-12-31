package top.wxip.gpslink.core

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 本地卫星镜像（仅监听 127.0.0.1:47811）。
 *
 * 接收端收到的卫星快照（发送端经 T_SAT 同步过来的真实卫星列表）除了刷新本机界面，
 * 还通过这条本机回环 TCP 连接实时转发给 LSPosed 模块：
 *  - 模块在目标 App（导航 / GPS Test 等）进程内连本端口，先发一行 `{"t":"HELLO","pkg":"…"}`，
 *    之后持续收到最新的 T_SAT 原始 JSON 行；
 *  - 模块据此伪装 GnssStatus 回调，让 GPS Test / 导航软件看到真实的卫星数量与信号；
 *  - 收到模块的 HELLO 也反向证明「LSPosed 模块已接入」，用于注入日志与主按钮显示
 *    「Root + 模块注入」（[hasModuleClient]）。
 *
 * 只绑定 127.0.0.1，不接受外部网络连接；随接收服务启动 / 停止。
 */
object SatMirrorServer {

    private const val TAG = "SatMirror"

    /** 本机卫星镜像端口（仅回环） */
    const val PORT = 47811

    private val lock = Any()

    private var server: ServerSocket? = null

    @Volatile
    private var running = false

    private var onModuleHello: ((String) -> Unit)? = null

    /** 最近一次发布的卫星快照（T_SAT 原始 JSON），新客户端接入时立即补发 */
    @Volatile
    private var lastPayload: String? = null

    private val clients = ArrayList<Client>()

    private class Client(val socket: Socket, val out: OutputStream) {
        @Volatile
        var modulePkg: String? = null
    }

    fun isRunning(): Boolean = running

    /** 当前是否有 LSPosed 模块客户端接入（已发 HELLO） */
    fun hasModuleClient(): Boolean = synchronized(lock) { clients.any { it.modulePkg != null } }

    /** 模块在线宽限期（毫秒）：模块连接短暂抖动/重连时不让「模块状态」与主按钮在单 Root / Root+模块间闪动 */
    private const val MODULE_GRACE_MS = 20_000L

    @Volatile
    private var lastModuleAt: Long = 0L

    @Volatile
    private var lastModulePkg: String = ""

    /** 断开/清空时如果客户端没收到 SAT_CLEAR，下次有新客户端接入先补发一条清空指令 */
    @Volatile
    private var pendingClear: Boolean = false

    /** 已接入的模块客户端所在包名 */
    fun modulePackages(): List<String> = synchronized(lock) { clients.mapNotNull { it.modulePkg } }

    /**
     * 模块是否在线（用于界面显示与注入来源判定）：当前有模块客户端接入，
     * 或最近 [MODULE_GRACE_MS] 内收到过模块 HELLO（避免 RFCOMM/进程抖动导致状态闪断）。
     */
    fun isModuleOnline(): Boolean {
        if (hasModuleClient()) return true
        val at = lastModuleAt
        return at > 0L && System.currentTimeMillis() - at < MODULE_GRACE_MS
    }

    /** 在线模块的包名列表（宽限期内退回到最近一次接入的包名） */
    fun onlineModulePackages(): List<String> {
        val live = modulePackages()
        if (live.isNotEmpty()) return live
        return if (isModuleOnline() && lastModulePkg.isNotEmpty()) listOf(lastModulePkg) else emptyList()
    }

    fun start(onModuleHello: (String) -> Unit) {
        synchronized(lock) {
            this.onModuleHello = onModuleHello
            if (running) return
            running = true
            lastPayload = null
            lastModuleAt = 0L
            lastModulePkg = ""
            pendingClear = false
        }
        Thread({ acceptLoop() }, "sat-mirror").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        val list: List<Client>
        synchronized(lock) {
            running = false
            list = clients.toList()
            clients.clear()
            try {
                server?.close()
            } catch (_: Throwable) {
            }
            server = null
            lastPayload = null
            lastModuleAt = 0L
            lastModulePkg = ""
            pendingClear = false
        }
        for (c in list) {
            try {
                c.socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 停止接收时调用：清掉最近卫星快照，并通知已接入的模块清空卫星数据（目标 App 恢复系统原始行为）。
     * 镜像服务本身保持监听：模块连接不断开，「模块状态：正常」不会因为停一次接收就闪成待接入。
     */
    fun clearSatellites() {
        if (!running) return
        val clear = "{\"t\":\"SAT_CLEAR\"}"
        lastPayload = null
        synchronized(lock) {
            val dead = ArrayList<Client>()
            var delivered = false
            for (c in clients) {
                if (!writeLine(c, clear)) {
                    dead.add(c)
                } else if (c.modulePkg != null) {
                    delivered = true
                }
            }
            for (c in dead) removeLocked(c)
            // 没有模块客户端收到清空指令就记下来，等下一个模块客户端接上时补发，避免它一直显示过期卫星
            pendingClear = !delivered
            if (!delivered) {
                lastModuleAt = 0L
                lastModulePkg = ""
            }
        }
    }

    /** 发布一条 T_SAT 原始 JSON（每行一条），转发给所有已接入的模块客户端 */
    fun publish(jsonLine: String) {
        if (!running) return
        lastPayload = jsonLine
        pendingClear = false
        synchronized(lock) {
            if (clients.isEmpty()) return
            val dead = ArrayList<Client>()
            for (c in clients) {
                if (!writeLine(c, jsonLine)) dead.add(c)
            }
            for (c in dead) removeLocked(c)
        }
    }

    private fun removeLocked(c: Client) {
        clients.remove(c)
    }

    private fun writeLine(c: Client, line: String): Boolean = try {
        synchronized(c) {
            c.out.write((line + "\n").toByteArray(Charsets.UTF_8))
            c.out.flush()
        }
        true
    } catch (_: Throwable) {
        try {
            c.socket.close()
        } catch (_: Throwable) {
        }
        false
    }

    private fun acceptLoop() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
            synchronized(lock) { server = ss }
            while (running) {
                val s = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                onClient(s)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "mirror server failed: ${t.message}")
        } finally {
            synchronized(lock) { running = false }
        }
    }

    private fun onClient(s: Socket) {
        val out = try {
            s.getOutputStream()
        } catch (_: Throwable) {
            try {
                s.close()
            } catch (_: Throwable) {
            }
            return
        }
        val c = Client(s, out)
        synchronized(lock) { clients.add(c) }
        // 之前清空时没有模块在线的话，先让新接入的客户端清掉过期卫星；否则补发最近一帧卫星快照
        if (pendingClear) {
            pendingClear = false
            writeLine(c, "{\"t\":\"SAT_CLEAR\"}")
        } else {
            lastPayload?.let { writeLine(c, it) }
        }
        Thread({
            try {
                val r = BufferedReader(InputStreamReader(s.inputStream))
                while (true) {
                    val line = r.readLine() ?: break
                    if (line.contains("\"HELLO\"")) {
                        val pkg = try {
                            org.json.JSONObject(line).optString("pkg")
                        } catch (_: Throwable) {
                            ""
                        }
                        if (pkg.isNotBlank()) {
                            c.modulePkg = pkg
                            lastModuleAt = System.currentTimeMillis()
                            lastModulePkg = pkg
                            val cb = synchronized(lock) { onModuleHello }
                            try {
                                cb?.invoke(pkg)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                synchronized(lock) { removeLocked(c) }
                try {
                    s.close()
                } catch (_: Throwable) {
                }
            }
        }, "sat-mirror-client").apply {
            isDaemon = true
            start()
        }
    }
}
