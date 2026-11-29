package top.wxip.gpslink.core

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 取本机局域网 IPv4，用于界面显示、二维码和排障。
 *
 * 不能简单地「返回第一个 site-local 地址」：运营商蜂窝（rmnet/ccmni/pdp 等）
 * 也常用 10.x/172.16.x，本身就是 site-local。手机上同时开着流量和热点时，
 * 枚举顺序不保证 Wi-Fi 在前，二维码就会印成蜂窝地址，对方扫了必然连不上。
 *
 * 因此这里给网卡打分，优先 wlan/ap 这类真正承载局域网热点的接口。
 */
object NetInfo {

    /** 蜂窝网卡的典型前缀，出现时强烈降权 */
    private val CELLULAR_HINTS = listOf("rmnet", "ccmni", "pdp", "wwan", "clat", "v4-")

    /** 局域网网卡：热点、Wi-Fi、有线 */
    private val LAN_HINTS = listOf("wlan", "ap", "softap", "eth", "swlan", "p2p")

    data class Addr(val ifName: String, val ip: String, val isLan: Boolean)

    fun localIpv4(): String = best()?.ip ?: ""

    /** 供界面做多网卡提示：把所有候选按优先级排好 */
    fun candidates(): List<Addr> {
        val out = ArrayList<Addr>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = (nif.name ?: "").lowercase()
                val isCell = CELLULAR_HINTS.any { name.startsWith(it) || name.contains(it) }
                if (isCell) continue
                val isLan = LAN_HINTS.any { name.startsWith(it) || name.contains(it) }
                for (addr in nif.inetAddresses) {
                    if (addr !is Inet4Address) continue
                    if (addr.isLoopbackAddress) continue
                    // 链路本地 169.254.x 是没拿到 DHCP 的兜底地址，对方连不上
                    if (addr.isLinkLocalAddress) continue
                    if (!addr.isSiteLocalAddress) continue
                    out.add(Addr(nif.name ?: "", addr.hostAddress ?: "", isLan))
                }
            }
        } catch (_: Throwable) {
        }
        return out.sortedByDescending { it.isLan }
    }

    private fun best(): Addr? = candidates().firstOrNull()
}
