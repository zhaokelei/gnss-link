package top.wxip.gpslink.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BLE 分片编解码的回归测试。
 *
 * 这块逻辑在真机上出错只会表现为"帧解析失败"，很难定位，
 * 所以把边界情况全部锁在纯 JVM 测试里。
 */
class BleCodecTest {

    private val sample = (
        """{"v":1,"t":"LOC","sid":"8888","seq":12,"lat":39.908692,"lon":116.397477,""" +
            """"alt":45.2,"acc":8.0,"spd":0.0,"brg":0.0,"vacc":3.0,"sacc":0.5,""" +
            """"bacc":0.0,"tms":1796000000000,"age":120}"""
        ).toByteArray(Charsets.UTF_8)

    @Test
    fun `单包时直接还原`() {
        val packets = BleCodec.fragment(sample, frameId = 7, chunk = 512)
        assertEquals(1, packets.size)
        assertEquals(7, packets[0][0].toInt() and 0xFF)
        assertEquals(0, packets[0][1].toInt() and 0xFF)
        assertEquals(1, packets[0][2].toInt() and 0xFF)

        val out = BleCodec.Reassembler().accept(packets[0])
        assertArrayEquals(sample, out)
    }

    @Test
    fun `分片再重组可以还原原始数据`() {
        // MTU 23 的默认场景：单片只能带 20 字节，减掉 3 字节头剩 17
        val chunk = BleCodec.HEADER.let { 20 - it }
        val packets = BleCodec.fragment(sample, frameId = 3, chunk = chunk)
        assertTrue("应当切成多片", packets.size > 1)

        val reassembler = BleCodec.Reassembler()
        var result: ByteArray? = null
        for (p in packets) {
            reassembler.accept(p)?.let { result = it }
        }
        assertArrayEquals(sample, result)
    }

    @Test
    fun `乱序到达也能拼好`() {
        val packets = BleCodec.fragment(sample, frameId = 9, chunk = 40)
        val reassembler = BleCodec.Reassembler()
        var result: ByteArray? = null
        for (p in packets.reversed()) {
            reassembler.accept(p)?.let { result = it }
        }
        assertArrayEquals(sample, result)
    }

    @Test
    fun `缺片时不出半截数据`() {
        val packets = BleCodec.fragment(sample, frameId = 1, chunk = 40)
        val reassembler = BleCodec.Reassembler()
        for (p in packets.dropLast(1)) {
            assertNull("没收齐不应该返回数据", reassembler.accept(p))
        }
    }

    @Test
    fun `两帧交错不会被串在一起`() {
        val a = BleCodec.fragment(sample, frameId = 1, chunk = 40)
        val b = BleCodec.fragment("{\"t\":\"BEAT\"}".toByteArray(), frameId = 2, chunk = 40)
        val reassembler = BleCodec.Reassembler()

        var outA: ByteArray? = null
        var outB: ByteArray? = null
        val max = maxOf(a.size, b.size)
        for (i in 0 until max) {
            if (i < a.size) reassembler.accept(a[i])?.let { outA = it }
            if (i < b.size) reassembler.accept(b[i])?.let { outB = it }
        }
        assertArrayEquals(sample, outA)
        assertArrayEquals("{\"t\":\"BEAT\"}".toByteArray(), outB)
    }

    @Test
    fun `空包与残包直接忽略`() {
        val reassembler = BleCodec.Reassembler()
        assertNull(reassembler.accept(ByteArray(0)))
        assertNull(reassembler.accept(byteArrayOf(1, 0, 2)))          // 只有头，没有负载
        assertNull(reassembler.accept(byteArrayOf(1, 5, 2, 9, 9)))    // index 越界
    }

    @Test
    fun `空数据不产生分片`() {
        assertTrue(BleCodec.fragment(ByteArray(0), 1, 20).isEmpty())
    }

    @Test
    fun `长期不齐的分片会被计入丢弃`() {
        // 模拟对端每帧只发出第一片就换下一帧：分片永远拼不齐，最终整批被清掉
        val reassembler = BleCodec.Reassembler()
        for (frameId in 0 until 10) {
            val lonely = byteArrayOf(frameId.toByte(), 0, 3, 1, 2, 3)
            assertNull(reassembler.accept(lonely))
        }
        assertTrue("应当统计到被丢弃的帧", reassembler.droppedFrames > 0)
    }
}
