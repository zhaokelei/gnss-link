package top.wxip.gpslink.transport

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.1：蓝牙 RFCOMM 半开链路看门狗与断线重连回归 */
class BtLinkHealthTest {

    @Test
    fun `写卡死超过阈值才判异常`() {
        assertFalse(BtLinkHealth.writeStuck(nowElapsed = 3500L, writeStartElapsed = 1000L))
        assertTrue(BtLinkHealth.writeStuck(nowElapsed = 4001L, writeStartElapsed = 1000L))
        assertFalse("没有写操作在途时不判", BtLinkHealth.writeStuck(nowElapsed = 99999L, writeStartElapsed = 0L))
    }

    @Test
    fun `发送端发了数据但长时间收不到对端任何一行才判无应答`() {
        // 刚连上 8.5 秒、一直在发、从未收到回包 → 超过 8 秒判无应答
        assertTrue(BtLinkHealth.txNoReply(now = 9500L, connectedAt = 1000L, lastSentAt = 9000L, lastRecvAt = 0L))
        // 还没发过数据不判
        assertFalse(BtLinkHealth.txNoReply(now = 9500L, connectedAt = 1000L, lastSentAt = 0L, lastRecvAt = 0L))
        // 最近 8 秒没在发（对端本来就没定位可发）不判
        assertFalse(BtLinkHealth.txNoReply(now = 20000L, connectedAt = 1000L, lastSentAt = 9000L, lastRecvAt = 0L))
        // 5 秒前刚收到过回包（BEAT/ACK）不判
        assertFalse(BtLinkHealth.txNoReply(now = 12000L, connectedAt = 1000L, lastSentAt = 11900L, lastRecvAt = 5000L))
        // 超过 8 秒没收到回包且仍在发 → 判无应答
        assertTrue(BtLinkHealth.txNoReply(now = 13100L, connectedAt = 1000L, lastSentAt = 12900L, lastRecvAt = 5000L))
    }

    @Test
    fun `接收端曾收到数据后静默超过阈值才判超时`() {
        assertFalse("本次连接还没收到过数据时不判", BtLinkHealth.rxSilent(now = 99999L, lastRecvAt = 0L))
        assertFalse(BtLinkHealth.rxSilent(now = 16000L, lastRecvAt = 1000L))
        assertTrue(BtLinkHealth.rxSilent(now = 16001L, lastRecvAt = 1000L))
    }

    @Test
    fun `蓝牙收发端与发送服务已接入看门狗与失败重连`() {
        val sender = java.io.File("src/main/java/top/wxip/gpslink/transport/BtSender.kt").readText()
        assertTrue("发送端应有看门狗线程", sender.contains("watchdogLoop"))
        assertTrue("发送端写失败应主动关 socket 重连", sender.contains("蓝牙发送失败，正在重连…"))
        assertTrue("发送端应检查无应答", sender.contains("BtLinkHealth.txNoReply"))
        assertTrue("发送端应检查写卡死", sender.contains("BtLinkHealth.writeStuck"))

        val receiver = java.io.File("src/main/java/top/wxip/gpslink/transport/BtReceiver.kt").readText()
        assertTrue("接收端应有看门狗线程", receiver.contains("watchdogLoop"))
        assertTrue("接收端应检查静默超时", receiver.contains("BtLinkHealth.rxSilent"))
        assertTrue("接收端回写失败应关旧 socket", receiver.contains("蓝牙回写失败，等待发送端重连…"))
        assertTrue("接收端 accept 异常应退避", receiver.contains("ACCEPT_RETRY_DELAY_MS"))

        val sendService = java.io.File("src/main/java/top/wxip/gpslink/service/SendService.kt").readText()
        assertTrue("发送失败不能再静默", sendService.contains("蓝牙发送失败：链路可能已断开，正在自动重连…"))
    }
}
