package top.wxip.gpslink.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import android.util.Log
import top.wxip.gpslink.core.Protocol
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream

/**
 * 蓝牙接收端：起一个 RFCOMM 服务端 socket 等发送端连进来。
 *
 * 连上之后同时支持两个方向：读发送端的 LOC，回写 ACK / BEAT。
 * 断开后继续 accept，发送端会自动重连。
 *
 * 半开链路恢复（与 BtSender 配套）：
 *  - 回写失败（对端可能已断）时主动关掉当前 socket，回到 accept 等发送端重连；
 *  - 看门狗每秒检查：本次连接曾收到过数据、但之后超过 15 秒再没收到任何一行
 *    （发送端已连上时每秒保活重发 + 卫星快照，正常不会静默）→ 关掉旧 socket 重新 accept；
 *  - accept 抛异常（蓝牙开关抖动 / socket 失效）时稍作等待再试，避免空转。
 */
class BtReceiver(
    private val context: Context,
    private val onLine: (String, (ByteArray) -> Boolean) -> Unit,
    private val onState: (connected: Boolean, desc: String) -> Unit
) {

    companion object {
        private const val TAG = "BtReceiver"
        private const val ACCEPT_RETRY_DELAY_MS = 300L
    }

    @Volatile
    private var running = false

    private var server: BluetoothServerSocket? = null

    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    private var out: OutputStream? = null

    private var worker: Thread? = null
    private var watchdog: Thread? = null

    /** 本次连接最近一次收到一行对端数据的时刻（elapsedRealtime），0=本次连接还没收到过 */
    @Volatile
    private var lastRecvElapsed = 0L

    /** 本次断开的原因，由 watchdog / 写失败写进 onState 便于日志定位 */
    @Volatile
    private var closeReason: String? = null

    @Volatile
    var connected = false
        private set

    fun start() {
        if (running) return
        running = true
        lastRecvElapsed = 0L
        closeReason = null
        worker = Thread({ loop() }, "bt-recv").also {
            it.isDaemon = true
            it.start()
        }
        watchdog = Thread({ watchdogLoop() }, "bt-recv-wd").also {
            it.isDaemon = true
            it.start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) {
            onState(false, "蓝牙未开启")
            return
        }

        try {
            server = adapter.listenUsingRfcommWithServiceRecord(
                Protocol.BT_SERVICE_NAME, Protocol.BT_UUID
            )
            onState(false, "等待蓝牙连接…")
        } catch (t: Throwable) {
            Log.w(TAG, "listen failed", t)
            onState(false, "无法监听：${t.message}")
            return
        }

        while (running) {
            var s: BluetoothSocket? = null
            try {
                s = server?.accept() ?: break
                socket = s
                out = s.outputStream
                lastRecvElapsed = 0L
                connected = true
                onState(
                    true,
                    s.remoteDevice?.name ?: s.remoteDevice?.address ?: "已连接"
                )

                val reader = BufferedReader(InputStreamReader(s.inputStream))
                val reply: (ByteArray) -> Boolean = { bytes -> write(bytes) }
                while (running) {
                    val line = reader.readLine() ?: break
                    if (line.isNotBlank()) {
                        lastRecvElapsed = SystemClock.elapsedRealtime()
                        onLine(line, reply)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "accept/read: ${t.message}")
                // 蓝牙关闭或 server socket 失效时 accept 可能持续抛异常，稍等再试避免空转占 CPU
                if (running) {
                    try {
                        Thread.sleep(ACCEPT_RETRY_DELAY_MS)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            } finally {
                connected = false
                out = null
                socket = null
                lastRecvElapsed = 0L
                try {
                    s?.close()
                } catch (_: Throwable) {
                }
                if (running) {
                    val reason = closeReason
                    closeReason = null
                    onState(false, reason ?: "等待蓝牙连接…")
                }
            }
        }
    }

    /** 看门狗：连接曾经活跃、之后长时间静默 → 多半是半开链路，关掉旧 socket 重新 accept */
    private fun watchdogLoop() {
        while (running) {
            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                return
            }
            if (!running || !connected) continue
            val now = SystemClock.elapsedRealtime()
            if (BtLinkHealth.rxSilent(now, lastRecvElapsed)) {
                Log.w(TAG, "bt rx silent > ${BtLinkHealth.RX_SILENT_MS}ms, re-listen")
                closeReason = "蓝牙连接超时，等待发送端重连…"
                try {
                    socket?.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun write(bytes: ByteArray): Boolean {
        val o = out ?: return false
        return try {
            synchronized(this) {
                o.write(bytes)
                o.write('\n'.code)
                o.flush()
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "bt write failed: ${t.message}")
            // 回写失败说明对端已断（多半是半开链路）：主动关掉当前 socket，回到 accept 等发送端重连
            closeReason = "蓝牙回写失败，等待发送端重连…"
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
            false
        }
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: Throwable) {
        }
        server = null
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
        out = null
        worker?.interrupt()
        worker = null
        watchdog?.interrupt()
        watchdog = null
        connected = false
        lastRecvElapsed = 0L
    }
}
