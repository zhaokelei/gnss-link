package top.wxip.gpslink.core

/**
 * 发送端链路是否已就绪（可以发定位帧 / 应显示在线）。
 *
 * 三条链路的连接依据互相独立：
 *  - ble：BleClient 已连上接收端（iOS / 鸿蒙 / 安卓均可）；
 *  - rfcomm：BtSender 经典蓝牙已连上；
 *  - udp：已发现接收端（peer 非空）。
 *
 * 之前 BLE 链路误用 RFCOMM 的 bt.connected 判断（BLE 时 bt 为 null），
 * 导致通用蓝牙（BLE）发送端定位帧发不出去、在线状态恒为离线。
 */
object LinkReady {
    fun isReady(link: String, btConnected: Boolean, bleConnected: Boolean, hasPeer: Boolean): Boolean = when (link) {
        "ble" -> bleConnected
        "rfcomm" -> btConnected
        else -> hasPeer
    }
}
