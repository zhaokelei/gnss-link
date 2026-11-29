package top.wxip.gpslink.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import top.wxip.gpslink.core.Protocol
import java.util.UUID

/**
 * BLE 接收端（GATT server + 广播）。
 *
 * 为什么需要这个：iOS 没有经典蓝牙 SPP/RFCOMM 的公开 API，只能走 BLE。
 * 现有的 [BtReceiver] 是 RFCOMM 服务端，iOS 连不上也扫不到，所以这里另起一套。
 *
 * 对外接口刻意与 [BtReceiver] 完全一致（同样的 onLine / onState 回调），
 * ReceiveService 里只是多一个分支，"收到字节之后做什么"完全复用。
 *
 * 协议：见 docs（iOS 端 BleLink.swift 为准）。每包 3 字节头 [frameId][index][total]，
 * 收齐后拼成完整 JSON 交给上层。
 */
class BleServer(
    private val context: Context,
    private val onLine: (String, (ByteArray) -> Boolean) -> Unit,
    private val onState: (connected: Boolean, desc: String) -> Unit
) {

    companion object {
        private const val TAG = "BleServer"

        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** BLE 外设模式（广播）需要 Android 5.0，Android 4.4 只能用 RFCOMM */
        const val MIN_SDK = Build.VERSION_CODES.LOLLIPOP

        /**
         * 启动前的能力预检：返回 null 表示可用，否则是可读的失败原因。
         *
         * 放在外面是让 ReceiveService 能据此自动回退到 RFCOMM，
         * 而不是等 BleServer 内部报错、界面停在"等待连接"。
         */
        @SuppressLint("MissingPermission")
        fun availability(context: Context): String? {
            if (Build.VERSION.SDK_INT < MIN_SDK) return "系统版本低于 Android 5.0"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.BLUETOOTH_ADVERTISE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return "缺少蓝牙广播权限"
            }
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
                ?: return "本机没有蓝牙"
            if (!adapter.isEnabled) return "蓝牙未开启"
            if (!adapter.isMultipleAdvertisementSupported) return "本机不支持 BLE 广播"
            return null
        }
    }

    @Volatile
    private var running = false

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var uplink: BluetoothGattCharacteristic? = null

    @Volatile
    private var client: BluetoothDevice? = null

    @Volatile
    private var notifyEnabled = false

    /** 单包可承载的业务字节数（总包长 - 3 字节分片头），随 MTU 协商变化 */
    @Volatile
    private var chunkSize = Protocol.BLE_FALLBACK_CHUNK - Protocol.BLE_HEADER

    private val reassembler = BleCodec.Reassembler()

    private var frameId = 0

    private val txQueue = ArrayDeque<ByteArray>()
    private var txBusy = false

    /** 仅用于状态文案，不代表可用性 */
    @Volatile
    var connected = false
        private set

    /** 收到的下行分片总数，用于诊断"到底有没有数据进来" */
    @Volatile
    var packetCount = 0L
        private set

    /** 成功拼成完整帧的数量 */
    @Volatile
    var frameCount = 0L
        private set

    /** 拼帧失败（分片不齐被丢弃）的次数：>0 说明对端分片被新帧顶掉了 */
    @Volatile
    var droppedFrames = 0L
        private set

    fun start() {
        if (running) return

        val why = availability(context)
        if (why != null) {
            onState(false, "蓝牙 BLE 不可用：$why")
            return
        }
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (manager == null || adapter == null) {
            onState(false, "蓝牙 BLE 不可用：本机没有蓝牙")
            return
        }

        running = true
        try {
            // 注意：openGattServer 在 BluetoothManager 上，BluetoothAdapter 没有这个方法
            val server = manager.openGattServer(context, callback)
            if (server == null) {
                onState(false, "无法创建 BLE 服务")
                running = false
                return
            }
            gattServer = server
            server.addService(buildService())
            startAdvertising(adapter)
            onState(false, "等待蓝牙连接…")
            Log.i(TAG, "BLE 广播已开启，服务 ${Protocol.BLE_SERVICE}")
        } catch (t: Throwable) {
            // 部分车机屏蔽了 BLE 外设模式，失败不能影响其它链路
            Log.w(TAG, "启动失败", t)
            onState(false, "蓝牙 BLE 启动失败：${t.message}")
            stop()
        }
    }

    fun stop() {
        running = false
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Throwable) {
        }
        advertiser = null
        synchronized(txQueue) {
            txQueue.clear()
            txBusy = false
        }
        reassembler.reset()
        notifyEnabled = false
        client = null
        connected = false
        try {
            gattServer?.clearServices()
            gattServer?.close()
        } catch (_: Throwable) {
        }
        gattServer = null
        uplink = null
    }

    /**
     * 上行：把整帧切片后逐包 notify。返回是否已入队。
     *
     * BLE 的 notify 是异步的，连续调用会失败，所以用队列 + onNotificationSent 串行推。
     */
    fun write(bytes: ByteArray): Boolean {
        if (!notifyEnabled) return false
        if (client == null || gattServer == null) return false
        val packets = BleCodec.fragment(bytes, frameId and 0xFF, chunkSize)
        if (packets.isEmpty()) return false
        frameId++
        synchronized(txQueue) {
            // 上行是心跳/ACK，旧包过期就没意义了，积压时丢掉重来
            if (txQueue.size > 64) txQueue.clear()
            txQueue.addAll(packets)
        }
        pump()
        return true
    }

    private fun pump() {
        val server = gattServer ?: return
        val device = client ?: return
        if (!notifyEnabled) return

        synchronized(txQueue) {
            if (txBusy) return
            val packet = txQueue.removeFirstOrNull() ?: return
            val char = uplink ?: return
            txBusy = true
            val ok: Boolean = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // API 33 起返回 BluetoothStatusCodes，0 表示成功
                    server.notifyCharacteristicChanged(device, char, false, packet) == 0
                } else {
                    notifyLegacy(server, device, char, packet)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "notify 失败", t)
                false
            }
            if (!ok) {
                txBusy = false
                txQueue.clear()
            }
        }
    }

    // ---------------------------------------------------------------- GATT

    private fun buildService(): BluetoothGattService {
        val service = BluetoothGattService(
            Protocol.BLE_SERVICE,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        // 下行：客户端写，不需要回 ATT 响应（Write Without Response）
        val downlink = BluetoothGattCharacteristic(
            Protocol.BLE_DOWNLINK,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        // 上行：notify，客户端写 CCCD 订阅
        val up = BluetoothGattCharacteristic(
            Protocol.BLE_UPLINK,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        up.addDescriptor(
            BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )

        service.addCharacteristic(downlink)
        service.addCharacteristic(up)
        uplink = up
        return service
    }

    private val callback = object : BluetoothGattServerCallback() {

        override fun onConnectionStateChange(
            device: BluetoothDevice,
            status: Int,
            newState: Int
        ) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                client = device
                connected = true
                reassembler.reset()
                notifyEnabled = false
                onState(false, "蓝牙已连接，等待订阅…")
            } else {
                connected = false
                notifyEnabled = false
                client = null
                synchronized(txQueue) {
                    txQueue.clear()
                    txBusy = false
                }
                reassembler.reset()
                onState(false, "等待蓝牙连接…")
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            // ATT 头 3 字节 + 分片头 3 字节，剩下的才是业务数据
            chunkSize = (mtu - Protocol.BLE_HEADER * 2).coerceIn(1, 512)
            Log.i(TAG, "MTU=$mtu，单片业务上限 $chunkSize")
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            // 必须回成功，否则 iOS 订阅完会被立刻断开
            if (responseNeeded) {
                reply(device, requestId, BluetoothGatt.GATT_SUCCESS)
            }
            if (descriptor.uuid == CCCD_UUID) {
                val on = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ||
                    value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
                notifyEnabled = on
                onState(on, if (on) deviceName(device) else "已连接，等待订阅…")
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                reply(device, requestId, BluetoothGatt.GATT_SUCCESS)
            }
            if (characteristic.uuid != Protocol.BLE_DOWNLINK) return
            packetCount++
            val frame = try {
                reassembler.accept(value)
            } catch (t: Throwable) {
                Log.w(TAG, "分片重组失败", t)
                null
            } ?: run {
                droppedFrames = reassembler.droppedFrames.toLong()
                return
            }
            frameCount++

            val line = String(frame, Charsets.UTF_8).trim()
            if (line.isEmpty()) return
            onLine(line) { reply -> write(reply) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            synchronized(txQueue) { txBusy = false }
            pump()
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "addService 失败 status=$status")
                onState(false, "BLE 服务注册失败")
            }
        }
    }

    /**
     * API 32 及以下的 notify 入口。
     *
     * `notifyCharacteristicChanged(BluetoothDevice, BluetoothGattCharacteristic)` 这个两参重载
     * 在 compileSdk 33+ 的 android.jar 里已经被移除（只剩 33 才有的三参/四参版本），
     * 直接写会编译不过，所以这里用反射拿运行时仍然存在的方法。
     */
    @Suppress("DEPRECATION")
    private fun notifyLegacy(
        server: BluetoothGattServer,
        device: BluetoothDevice,
        char: BluetoothGattCharacteristic,
        packet: ByteArray
    ): Boolean = try {
        char.value = packet
        val m = BluetoothGattServer::class.java.getMethod(
            "notifyCharacteristicChanged",
            BluetoothDevice::class.java,
            BluetoothGattCharacteristic::class.java
        )
        m.invoke(server, device, char) as? Boolean ?: false
    } catch (t: Throwable) {
        Log.w(TAG, "旧版 notify 失败", t)
        false
    }

    private fun reply(device: BluetoothDevice, requestId: Int, status: Int) {
        try {
            gattServer?.sendResponse(device, requestId, status, 0, null)
        } catch (t: Throwable) {
            Log.w(TAG, "sendResponse 失败", t)
        }
    }

    private fun deviceName(device: BluetoothDevice): String = try {
        device.name?.takeIf { it.isNotBlank() } ?: "iPhone"
    } catch (_: SecurityException) {
        "iPhone"
    }

    // ---------------------------------------------------------------- 广播

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            Log.i(TAG, "广播已开启")
        }

        override fun onStartFailure(errorCode: Int) {
            Log.w(TAG, "广播失败 errorCode=$errorCode")
            onState(false, "蓝牙广播失败（错误码 $errorCode），请改用局域网或安卓蓝牙")
        }
    }

    private fun startAdvertising(adapter: android.bluetooth.BluetoothAdapter) {
        if (Build.VERSION.SDK_INT < MIN_SDK) return
        advertiser = adapter.bluetoothLeAdvertiser ?: run {
            onState(false, "本机没有 BLE 广播能力")
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)   // 0 = 永不超时，否则 5 分钟后 iOS 就扫不到了
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        // 主包只放 128 位服务 UUID（占 18 字节，名字再塞进去会被截断）
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(Protocol.BLE_SERVICE))
            .build()

        // 名字放 scanResponse，iOS 用 UUID 优先、名字兜底
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        try {
            advertiser?.startAdvertising(settings, data, scanResponse, advertiseCallback)
        } catch (t: Throwable) {
            Log.w(TAG, "startAdvertising 失败", t)
            onState(false, "蓝牙广播启动失败：${t.message}")
        }
    }

}
