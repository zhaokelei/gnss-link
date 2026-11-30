package top.wxip.gpslink

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.LocationFrame
import top.wxip.gpslink.transport.BleCodec

/**
 * 与 iOS 端的跨实现兼容性测试。
 *
 * 数据来源：`tools/proto-verify/verify.py` 按 iOS 源码的分片规则
 * （BleLink.swift:256-277 / LinkReceiver.swift:447-475）生成，
 * 导出到 `src/test/resources/ios_ble_packets.txt`。
 *
 * 也就是说：这里喂给安卓的是**按 Swift 逻辑真算出来的字节**，
 * 不是安卓自己造的，能证明"iOS 发的包安卓接得住"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IosCompatTest {

    private fun loadPackets(): Pair<String, List<ByteArray>> {
        val stream = javaClass.classLoader?.getResourceAsStream("ios_ble_packets.txt")
        assertNotNull("缺少测试数据文件 ios_ble_packets.txt", stream)
        val lines = stream!!.bufferedReader().readLines().filter { it.isNotBlank() }
        val json = lines.first()
        val packets = lines.drop(1).map { hex ->
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
        return json to packets
    }

    @Test
    fun `iOS 分片能被安卓完整重组`() {
        val (json, packets) = loadPackets()
        assertEquals("样本应当是 2 片，用于覆盖多片路径", 2, packets.size)

        val reassembler = BleCodec.Reassembler()
        var out: ByteArray? = null
        for (p in packets) {
            reassembler.accept(p)?.let { out = it }
        }
        assertNotNull("两片喂完应当拼出完整帧", out)
        assertEquals("重组结果必须与发送端原始 JSON 完全一致", json, String(out!!, Charsets.UTF_8))
    }

    @Test
    fun `iOS 分片头符合约定`() {
        val (_, packets) = loadPackets()
        val total = packets.first()[2].toInt() and 0xFF
        packets.forEachIndexed { i, p ->
            assertEquals("每片长度必须 > 头长度", true, p.size > BleCodec.HEADER)
            assertEquals("frameId 必须一致", packets.first()[0], p[0])
            assertEquals("index 必须递增", i, p[1].toInt() and 0xFF)
            assertEquals("total 必须一致", total, p[2].toInt() and 0xFF)
        }
    }

    @Test
    fun `iOS 帧能被安卓解析成 LocationFrame`() {
        val (json, packets) = loadPackets()
        val reassembler = BleCodec.Reassembler()
        var out: ByteArray? = null
        for (p in packets) reassembler.accept(p)?.let { out = it }

        val obj = JSONObject(String(out!!, Charsets.UTF_8))
        assertEquals("帧类型必须是 LOC", "LOC", obj.getString("t"))
        assertEquals("房间码", "8888", obj.getString("sid"))

        val frame = LocationFrame.fromJson(obj)
        assertNotNull("LocationFrame.fromJson 不能返回 null", frame)
        assertEquals(39.908692123456789, frame!!.lat, 1e-9)
        assertEquals(116.397476912345678, frame.lon, 1e-9)
        assertEquals(45.23456789, frame.altitude, 1e-6)
        assertEquals(8.123456789f, frame.accuracy, 1e-4f)
        assertEquals(120L, frame.srcAgeMs)
        assertEquals(1796000000000L, frame.timeMs)
    }

    @Test
    fun `安卓分片规则与 iOS 保持同一分片数`() {
        val (json, packets) = loadPackets()
        val bytes = json.toByteArray(Charsets.UTF_8)

        // iOS 在 MTU185 下 chunk = 179（= 182 - 3）
        val android = BleCodec.fragment(bytes, frameId = 13, chunk = 179)
        assertEquals("同一条帧两端切片数必须相同", packets.size, android.size)
        assertEquals(
            "分片内容必须逐字节一致（头 + 负载）",
            packets.map { it.toList() },
            android.map { it.toList() }
        )
    }

    @Test
    fun `大 MTU 下单包即可承载整帧`() {
        val (json, _) = loadPackets()
        val bytes = json.toByteArray(Charsets.UTF_8)
        // MTU 244 -> chunk 238 > 234，应当一片发完
        val one = BleCodec.fragment(bytes, frameId = 1, chunk = 238)
        assertEquals(1, one.size)
        val out = BleCodec.Reassembler().accept(one[0])
        assertEquals(json, String(out!!, Charsets.UTF_8))
    }
}
