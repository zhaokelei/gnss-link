package top.wxip.gpslink.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import top.wxip.gpslink.core.Protocol
import java.util.UUID

/**
 * BLE 发送端（GATT client）。
 *
 * 用途：安卓作为发送端时，把定位帧发给 iOS 接收端。
 * iOS 那边是 GATT server（自己广播、等别人连），所以这里必须主动扫描并连接，
 * 与 [BleServer]（安卓自己当外设）是两个相反的角色，不能复用。
 *
 * 协议与 iOS 端 `LinkReceiver.swift` 对齐：同样的三个 UUID、同样的 3 字节分片头。
 */
class BleClient(
    private val context: Context,
    private val onState: (connected: Boolean, desc: String) -> Unit,
    private val onPeerData: (String) -> Unit
) {

    companion object {
        private const val TAG = "BleClient"

        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** 期望的 MTU：185 足够装下 2 片，iOS 侧也是这个量级 */
        private const val DESIRED_MTU = 185

        /** 扫描 API 需要 Android 5.0；4.4 只能走经典蓝牙 */
        const val MIN_SDK = Build.VERSION_CODES.LOLLIPOP
    }

    @Volatile
    private var running = false

    private var gatt: BluetoothGatt? = null
    private var downlink: BluetoothGattCharacteristic? = null
    private var uplink: BluetoothGattCharacteristic? = null

    @Volatile
    private var ready = false

    /** 单片可承载的业务字节数（总包长 - 3 字节分片头） */
    @Volatile
    private var chunkSize = Protocol.BLE_FALLBACK_CHUNK - Protocol.BLE_HEADER

    private var frameId = 0

    private val handler = Handler(Looper.getMainLooper())
    private var pendingDevice: BluetoothDevice? = null

    private val txQueue = ArrayDeque<ByteArray>()
    private var txBusy = false

    /** 是否已连上接收端并可收发（供发送服务判断在线状态与保活重发） */
    val connected: Boolean get() = ready

    fun start() {
        if (running) return
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            onState(false, "此系统版本不支持蓝牙 BLE 发送（需要 Android 5.0 以上）")
            return
        }
        if (!hasScanPermission()) {
            onState(false, "缺少蓝牙扫描权限，请在授权页授予后重试")
            return
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onState(false, "蓝牙未开启")
            return
        }
        running = true
        startScan(adapter)
    }

    fun stop() {
        running = false
        stopScan()
        handler.removeCallbacksAndMessages(null)
        synchronized(txQueue) {
            txQueue.clear()
            txBusy = false
        }
        closeGatt()
        ready = false
        downlink = null
        uplink = null
    }

    /** 把整帧切片后写进下行特征值。返回是否已入队 */
    fun write(bytes: ByteArray): Boolean {
        if (!ready) return false
        val packets = BleCodec.fragment(bytes, frameId and 0xFF, chunkSize)
        if (packets.isEmpty()) return false
        frameId++
        synchronized(txQueue) {
            // 定位是"最新值有效"的流，积压的旧包直接丢，避免蓝点滞后
            if (txQueue.size > 64) txQueue.clear()
            txQueue.addAll(packets)
        }
        pump()
        return true
    }

    // ---------------------------------------------------------------- 扫描

    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var scanning = false

    @SuppressLint("MissingPermission")
    private fun startScan(adapter: BluetoothAdapter) {
        scanner = adapter.bluetoothLeScanner ?: run {
            onState(false, "本机不支持 BLE 扫描")
            return
        }
        val filters = listOf(
            ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(Protocol.BLE_SERVICE))
                .build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanning = true
        onState(false, "正在搜索接收端…")
        try {
            scanner?.startScan(filters, settings, scanCallback)
        } catch (t: Throwable) {
            Log.w(TAG, "startScan 失败", t)
            onState(false, "无法开始扫描：${t.message}")
        }
        // 扫描本身很费电，20 秒没结果就重来一轮，避免一直空转
        handler.postDelayed(rescan, 20_000)
    }

    private val rescan = Runnable {
        if (!running || ready) return@Runnable
        stopScan()
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter != null && adapter.isEnabled) startScan(adapter)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!running || ready) return
            val device = result.device ?: return
            val name = try {
                result.scanRecord?.deviceName ?: device.name
            } catch (_: SecurityException) {
                null
            }
            // 只认广播里带我们服务 UUID 的设备；名字只是兜底提示
            Log.i(TAG, "发现设备 ${device.address} name=$name")
            stopScan()
            pendingDevice = device
            handler.removeCallbacks(rescan)
            connect(device)
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "扫描失败 errorCode=$errorCode")
            onState(false, "蓝牙扫描失败（错误码 $errorCode）")
        }
    }

    // ---------------------------------------------------------------- 连接

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice) {
        onState(false, "正在连接 ${safeName(device)}…")
        try {
            gatt = device.connectGatt(context, false, callback, BluetoothTransport.LE)
        } catch (t: Throwable) {
            Log.w(TAG, "connectGatt 失败", t)
            onState(false, "连接失败：${t.message}")
            scheduleRetry()
        }
    }

    private val callback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "已连接，先协商 MTU")
                // Android 的 GATT 操作必须串行：requestMtu 和 discoverServices
                // 连着调，第二个一定返回 false，所以放到 onMtuChanged 里再继续
                val requested = try {
                    g.requestMtu(DESIRED_MTU)
                } catch (t: Throwable) {
                    Log.w(TAG, "requestMtu 失败", t)
                    false
                }
                if (!requested) {
                    Log.i(TAG, "MTU 请求未被接受，直接发现服务")
                    startDiscovery(g)
                }
            } else {
                ready = false
                downlink = null
                uplink = null
                closeGatt()
                if (running) {
                    onState(false, "连接已断开，正在重连…")
                    scheduleRetry()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            // 总包长 = MTU - 3（ATT 头），再减 3 字节分片头才是业务数据
            chunkSize = (mtu - Protocol.BLE_HEADER * 2).coerceIn(1, 512)
            Log.i(TAG, "MTU=$mtu，单片业务上限 $chunkSize")
            // 协商结束（成功或失败）才继续发现服务，保证 GATT 操作串行
            startDiscovery(g)
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onState(false, "服务发现失败（$status）")
                return
            }
            val service = g.getService(Protocol.BLE_SERVICE) ?: run {
                onState(false, "对端没有目标服务，可能不是 GNSS Link 接收端")
                return
            }
            downlink = service.getCharacteristic(Protocol.BLE_DOWNLINK)
            uplink = service.getCharacteristic(Protocol.BLE_UPLINK)
            if (downlink == null) {
                onState(false, "对端缺少下行特征值，版本可能过旧")
                return
            }
            subscribeUplink(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == CCCD_UUID) {
                ready = true
                onState(true, "已连接 ${safeName(g.device)}")
                synchronized(txQueue) { txBusy = false }
                pump()
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid != Protocol.BLE_UPLINK) return
            val text = String(value, Charsets.UTF_8).trim()
            if (text.isNotEmpty()) onPeerData(text)
        }

        @Deprecated("API 33 以下走这个重载")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: return
            onCharacteristicChanged(g, characteristic, value)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startDiscovery(g: BluetoothGatt) {
        try {
            g.discoverServices()
        } catch (t: Throwable) {
            Log.w(TAG, "discoverServices 失败", t)
            onState(false, "服务发现失败：${t.message}")
            scheduleRetry()
        }
    }

    @SuppressLint("MissingPermission")
    private fun subscribeUplink(g: BluetoothGatt) {
        val up = uplink ?: run {
            // 没有上行也能发，只是收不到对端回执
            ready = true
            onState(true, "已连接 ${safeName(g.device)}")
            pump()
            return
        }
        try {
            g.setCharacteristicNotification(up, true)
            val cccd = up.getDescriptor(CCCD_UUID) ?: run {
                ready = true
                onState(true, "已连接 ${safeName(g.device)}")
                pump()
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                run {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(cccd)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "订阅上行失败", t)
            // 订阅失败不影响发送
            ready = true
            onState(true, "已连接 ${safeName(g.device)}")
            pump()
        }
    }

    // ---------------------------------------------------------------- 发送

    private fun pump() {
        val g = gatt ?: return
        val char = downlink ?: return
        if (!ready) return

        synchronized(txQueue) {
            if (txBusy) return
            val packet = txQueue.removeFirstOrNull() ?: return
            txBusy = true
            val ok: Boolean = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(
                        char,
                        packet,
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    ) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        char.value = packet
                        g.writeCharacteristic(char)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "write 失败", t)
                false
            }

            if (!ok) {
                txBusy = false
                return
            }
            // 无响应写没有回调，靠让出一轮消息队列推进，避免把控制器缓冲打爆
            handler.postDelayed({ 
                synchronized(txQueue) { txBusy = false }
                pump()
            }, 20)
        }
    }

    private fun scheduleRetry() {
        if (!running) return
        handler.removeCallbacks(rescan)
        handler.postDelayed(rescan, 3000)
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        try {
            gatt?.close()
        } catch (_: Throwable) {
        }
        gatt = null
    }

    @SuppressLint("MissingPermission")
    private fun safeName(device: BluetoothDevice): String = try {
        device.name?.takeIf { it.isNotBlank() } ?: "接收端"
    } catch (_: SecurityException) {
        "接收端"
    }

    private fun hasScanPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.BLUETOOTH_SCAN
        ) == PackageManager.PERMISSION_GRANTED
    }

    /** connectGatt 的 transport 常量在 API 23 才有，低版本走默认值 */
    private object BluetoothTransport {
        val LE: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) 2 else 0
    }
}
