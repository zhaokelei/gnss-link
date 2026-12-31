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

    /** 已接入的模块客户端所在包名 */
    fun modulePackages(): List<String> = synchronized(lock) { clients.mapNotNull { it.modulePkg } }

    fun start(onModuleHello: (String) -> Unit) {
        synchronized(lock) {
            this.onModuleHello = onModuleHello
            if (running) return
            running = true
            lastPayload = null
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
            for (c in clients) {
                if (!writeLine(c, clear)) dead.add(c)
            }
            for (c in dead) removeLocked(c)
        }
    }

    /** 发布一条 T_SAT 原始 JSON（每行一条），转发给所有已接入的模块客户端 */
    fun publish(jsonLine: String) {
        if (!running) return
        lastPayload = jsonLine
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
        // 新接入先补发最近一帧卫星快照（模块一连接就能显示，不用等发送端下一次同步）
        lastPayload?.let { writeLine(c, it) }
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
