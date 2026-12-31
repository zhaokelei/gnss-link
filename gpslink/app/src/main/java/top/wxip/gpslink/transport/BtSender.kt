package top.wxip.gpslink.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import android.util.Log
import top.wxip.gpslink.core.Protocol
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream

/**
 * 蓝牙发送端：连到已配对的接收端，把 JSON 按行写过去。
 *
 * 为什么用经典蓝牙 RFCOMM 而不是 BLE：
 *  - 1Hz~10Hz 的定位帧每包才 250 字节，RFCOMM 的带宽绰绰有余；
 *  - 不需要 GATT 那套 service / characteristic / MTU 协商，代码量少一半；
 *  - 断线重连只需要重新 connect()。
 *
 * 帧格式用换行分隔（NDJSON）：RFCOMM 是字节流，不像 UDP 有天然边界。
 *
 * 断线恢复（防止「发一会就断、日志还没报错」）：
 *  - 写失败（IOException）时主动关掉当前 socket，读循环退出后自动重连；
 *  - 看门狗线程每秒检查一次 [BtLinkHealth]：write 卡死超过 3 秒、或最近一直在发却超过 8 秒没收到
 *    对端任何一行（接收端每 2 秒心跳 BEAT，正常必有回包）→ 关掉旧 socket 重连。
 *    这解决 Android RFCOMM 半开链路：读线程阻塞、write 卡在缓冲里、connected 却还是 true。
 */
class BtSender(
    private val context: Context,
    private val mac: String,
    private val onLine: (String) -> Unit,
    private val onState: (connected: Boolean, desc: String) -> Unit
) {

    companion object {
        private const val TAG = "BtSender"
        /** 断线后重连等待（毫秒） */
        private const val RECONNECT_DELAY_MS = 1500L
    }

    @Volatile
    private var running = false

    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    private var out: OutputStream? = null

    private var worker: Thread? = null
    private var watchdog: Thread? = null

    /** 正在写时记下开始时刻（elapsedRealtime），0 表示当前没有写操作在途 */
    @Volatile
    private var writeStartElapsed = 0L

    @Volatile
    private var connectedAtElapsed = 0L

    @Volatile
    private var lastSentElapsed = 0L

    @Volatile
    private var lastRecvElapsed = 0L

    /** 本次断开的原因，由读循环写进 onState，便于界面日志定位 */
    @Volatile
    private var closeReason: String? = null

    @Volatile
    var connected = false
        private set

    fun start() {
        if (running) return
        running = true
        writeStartElapsed = 0L
        connectedAtElapsed = 0L
        lastSentElapsed = 0L
        lastRecvElapsed = 0L
        closeReason = null
        worker = Thread({ loop() }, "bt-send").also {
            it.isDaemon = true
            it.start()
        }
        watchdog = Thread({ watchdogLoop() }, "bt-send-wd").also {
            it.isDaemon = true
            it.start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        while (running) {
            var s: BluetoothSocket? = null
            try {
                val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                if (adapter == null || !adapter.isEnabled) {
                    onState(false, "蓝牙未开启")
                    Thread.sleep(2000)
                    continue
                }

                val device = adapter.getRemoteDevice(mac)
                s = device.createRfcommSocketToServiceRecord(Protocol.BT_UUID)
                s.connect()

                socket = s
                out = s.outputStream
                writeStartElapsed = 0L
                lastSentElapsed = 0L
                lastRecvElapsed = 0L
                connectedAtElapsed = SystemClock.elapsedRealtime()
                connected = true
                onState(true, device.name ?: mac)

                val reader = BufferedReader(InputStreamReader(s.inputStream))
                while (running) {
                    val line = reader.readLine() ?: break
                    if (line.isNotBlank()) {
                        lastRecvElapsed = SystemClock.elapsedRealtime()
                        onLine(line)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "bt loop: ${t.message}")
            } finally {
                connected = false
                out = null
                socket = null
                writeStartElapsed = 0L
                connectedAtElapsed = 0L
                lastSentElapsed = 0L
                lastRecvElapsed = 0L
                try {
                    s?.close()
                } catch (_: Throwable) {
                }
                if (running) {
                    val reason = closeReason
                    closeReason = null
                    onState(false, reason ?: "蓝牙连接断开，重试中…")
                    try {
                        Thread.sleep(RECONNECT_DELAY_MS)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            }
        }
    }

    /** 看门狗：识别半开链路并主动断开，让读循环退出后自动重连 */
    private fun watchdogLoop() {
        while (running) {
            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                return
            }
            if (!running || !connected) continue
            val now = SystemClock.elapsedRealtime()
            if (BtLinkHealth.writeStuck(now, writeStartElapsed)) {
                Log.w(TAG, "bt write stuck > ${BtLinkHealth.WRITE_TIMEOUT_MS}ms, reconnect")
                closeCurrent("蓝牙发送卡住，正在重连…")
                continue
            }
            if (BtLinkHealth.txNoReply(now, connectedAtElapsed, lastSentElapsed, lastRecvElapsed)) {
                Log.w(TAG, "bt no reply > ${BtLinkHealth.TX_NO_REPLY_MS}ms, reconnect")
                closeCurrent("蓝牙无应答，正在重连…")
            }
        }
    }

    /** 主动关掉当前 socket（读循环会随之退出并进入重连）；原因会写进下一条 onState */
    private fun closeCurrent(reason: String) {
        closeReason = reason
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
    }

    fun send(bytes: ByteArray): Boolean {
        val o = out ?: return false
        if (!connected) return false
        return try {
            synchronized(this) {
                writeStartElapsed = SystemClock.elapsedRealtime()
                o.write(bytes)
                o.write('\n'.code)
                o.flush()
            }
            writeStartElapsed = 0L
            lastSentElapsed = SystemClock.elapsedRealtime()
            true
        } catch (t: Throwable) {
            writeStartElapsed = 0L
            Log.w(TAG, "bt send failed: ${t.message}")
            // 写失败说明链路已经坏了：主动关 socket，让读循环退出并自动重连（旧实现只返回 false 不重连）
            closeCurrent("蓝牙发送失败，正在重连…")
            false
        }
    }

    fun stop() {
        running = false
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
        writeStartElapsed = 0L
        connectedAtElapsed = 0L
        lastSentElapsed = 0L
        lastRecvElapsed = 0L
    }
}
