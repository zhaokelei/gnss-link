package top.wxip.gpslink.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 发送端链路就绪判断的纯 JVM 单测（重点覆盖 BLE 回归） */
class LinkReadyTest {

    @Test
    fun `BLE 只看 BleClient 连接状态不受 RFCOMM 影响`() {
        // BLE 模式下 bt 为 null（btConnected=false），只要 bleConnected=true 就应就绪
        assertTrue(LinkReady.isReady("ble", btConnected = false, bleConnected = true, hasPeer = false))
        assertFalse(LinkReady.isReady("ble", btConnected = true, bleConnected = false, hasPeer = true))
    }

    @Test
    fun `RFCOMM 只看经典蓝牙连接状态`() {
        assertTrue(LinkReady.isReady("rfcomm", btConnected = true, bleConnected = false, hasPeer = false))
        assertFalse(LinkReady.isReady("rfcomm", btConnected = false, bleConnected = true, hasPeer = true))
    }

    @Test
    fun `UDP 只看是否发现接收端`() {
        assertTrue(LinkReady.isReady("udp", btConnected = false, bleConnected = false, hasPeer = true))
        assertFalse(LinkReady.isReady("udp", btConnected = true, bleConnected = true, hasPeer = false))
    }
}
