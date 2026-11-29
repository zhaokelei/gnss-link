package top.wxip.gpslink.transport

import top.wxip.gpslink.core.Protocol
import java.io.ByteArrayOutputStream

/**
 * BLE 分片编解码。
 *
 * 单包有效载荷默认只有 20 字节（MTU 23 - 3 字节 ATT 头），一帧 LOC JSON 约 200 字节，
 * 必须切片。每片头部固定 3 字节：
 *
 * ```
 * [frameId] [index] [total] + payload
 * ```
 *
 * 抽成纯逻辑对象是为了能脱离蓝牙硬件做单元测试 —— 分片错位这类 bug 在真机上
 * 表现为"帧解析失败"，很难定位，先在这里锁住。
 *
 * 必须与 iOS 端 `BleLink.swift` 的 fragment / handleIncoming 逐字对齐。
 */
object BleCodec {

    const val HEADER = Protocol.BLE_HEADER

    /** 单帧最多缓存的分片数，超过直接丢，避免对端丢片时内存持续增长 */
    private const val MAX_FRAMES = 8

    /**
     * 把一帧切成若干包。
     *
     * @param chunk 单片可承载的业务字节数（不含 3 字节头），由 MTU - 3 得出
     */
    fun fragment(data: ByteArray, frameId: Int, chunk: Int): List<ByteArray> {
        if (data.isEmpty()) return emptyList()
        val size = chunk.coerceAtLeast(1)
        val total = (data.size + size - 1) / size
        if (total <= 0 || total > 255) return emptyList()

        val out = ArrayList<ByteArray>(total)
        for (index in 0 until total) {
            val start = index * size
            val end = minOf(start + size, data.size)
            val packet = ByteArray(HEADER + (end - start))
            packet[0] = frameId.toByte()
            packet[1] = index.toByte()
            packet[2] = total.toByte()
            System.arraycopy(data, start, packet, HEADER, end - start)
            out.add(packet)
        }
        return out
    }

    /**
     * 分片重组器。
     *
     * 收到 `total == 1` 的包直接返回 payload，不占用缓存；
     * 多片时按 index 补齐后按序拼接，收齐才返回，否则返回 null。
     */
    class Reassembler {

        private val frames = HashMap<Int, HashMap<Int, ByteArray>>()

        /** 因分片长期不齐被整批丢弃的帧数，用于诊断对端是否在"发一半就换帧" */
        var droppedFrames = 0
            private set

        /** 喂一片，收齐返回完整帧，否则 null */
        fun accept(packet: ByteArray): ByteArray? {
            if (packet.size <= HEADER) return null

            val frameId = packet[0].toInt() and 0xFF
            val index = packet[1].toInt() and 0xFF
            val total = packet[2].toInt() and 0xFF
            if (total <= 0 || index >= total) return null

            val payload = packet.copyOfRange(HEADER, packet.size)
            if (total == 1) return payload

            val bucket = frames.getOrPut(frameId) { HashMap() }
            bucket[index] = payload

            if (bucket.size < total) {
                // 对端丢片时这里会堆积，只保留最近几帧
                if (frames.size > MAX_FRAMES) {
                    droppedFrames += frames.size
                    frames.clear()
                }
                return null
            }

            val joined = ByteArrayOutputStream()
            for (i in 0 until total) {
                val piece = bucket[i] ?: return null
                joined.write(piece)
            }
            frames.remove(frameId)
            return joined.toByteArray()
        }

        fun reset() = frames.clear()
    }
}
