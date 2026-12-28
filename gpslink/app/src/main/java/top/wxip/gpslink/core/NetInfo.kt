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

    data class Addr(
        val ifName: String,
        val ip: String,
        val isLan: Boolean,
        val siteLocal: Boolean = true
    )

    /** 网卡名翻成人话，给「本机局域网地址」列表用 */
    fun ifLabel(ifName: String): String {
        val n = ifName.lowercase()
        return when {
            n.contains("wlan") || n.contains("swlan") || n.startsWith("wifi") -> "Wi-Fi"
            n.startsWith("ap") || n.contains("softap") -> "热点"
            n.startsWith("eth") -> "有线"
            n.contains("p2p") -> "Wi-Fi 直连"
            n.contains("rndis") || n.contains("usb") -> "USB 共享"
            n.contains("tun") || n.contains("ppp") || n.contains("vpn") -> "VPN"
            else -> ifName.ifBlank { "网卡" }
        }
    }

    /**
     * 列出当前拿到的所有本机局域网地址（IPv4）。
     *
     * 与 [localIpv4] 只取一个最优地址不同，这里保留全部候选：
     * 车机/手机可能同时开着 Wi-Fi 与热点、插着网线或 USB 共享，
     * 对方连的是哪个网就填哪个地址。已排除蜂窝网卡（rmnet/ccmni 等）与
     * 169.254.x 链路本地地址（没拿到 DHCP 的兜底值，连不通）。
     * 排序：局域网网卡优先 → site-local 优先 → 名字靠前的优先。
     */
    fun allIpv4(): List<Addr> {
        val out = ArrayList<Addr>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = (nif.name ?: "").lowercase()
                if (CELLULAR_HINTS.any { name.startsWith(it) || name.contains(it) }) continue
                val isLan = LAN_HINTS.any { name.startsWith(it) || name.contains(it) }
                for (addr in nif.inetAddresses) {
                    if (addr !is Inet4Address) continue
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    out.add(
                        Addr(
                            ifName = nif.name ?: "",
                            ip = addr.hostAddress ?: "",
                            isLan = isLan,
                            siteLocal = addr.isSiteLocalAddress
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return out
            .distinctBy { it.ip }
            .sortedWith(
                compareByDescending<Addr> { it.isLan }
                    .thenByDescending { it.siteLocal }
                    .thenBy { it.ifName }
            )
    }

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
        return out
            .distinctBy { it.ip }
            .sortedByDescending { it.isLan }
    }

    private fun best(): Addr? = candidates().firstOrNull()

    fun localIpv4(): String = best()?.ip ?: ""

    /** 不仅给出主地址，还给全部候选 */
    fun localIpv4Of() = best()

    /**
     * 自动发现探测目标：兼容普通路由器局域网、手机热点、车机热点。
     *
     *  - 各网卡的子网定向广播（InterfaceAddress.broadcast 为 null 时按 IP + 前缀长度自算）；
     *  - 网关候选 x.x.x.1：手机/车机热点的「主机」本身就是网关，部分热点会屏蔽客户端广播，
     *    但客户端单播给网关（也就是热点主机上的对端 App）一定可达；
     *  - 255.255.255.255 全网广播兜底。
     * 已排除蜂窝网卡与 169.254 链路本地地址，不会把发现包发到移动网络。
     */
    fun probeTargets(): List<java.net.InetAddress> {
        val out = LinkedHashSet<java.net.InetAddress>()
        val selfIps = HashSet<String>()
        val nets = ArrayList<Triple<String, Long, Int>>() // ip, networkBase, prefix
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = (nif.name ?: "").lowercase()
                if (CELLULAR_HINTS.any { name.startsWith(it) || name.contains(it) }) continue
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    if (addr !is Inet4Address) continue
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val host = addr.hostAddress ?: continue
                    selfIps.add(host)
                    val prefix = ia.networkPrefixLength.toInt()
                    val ipLong = ipToLong(addr)
                    val mask = if (prefix in 1..32) (-1L shl (32 - prefix)) and 0xFFFFFFFFL else 0xFFFFFF00L
                    val base = ipLong and mask
                    nets.add(Triple(host, base, prefix))
                    val bcast: java.net.InetAddress? = ia.broadcast ?: runCatching {
                        longToInet(base or (mask.inv() and 0xFFFFFFFFL))
                    }.getOrNull()
                    if (bcast != null && bcast.hostAddress != host) out.add(bcast)
                }
            }
            for ((_, base, prefix) in nets) {
                if (prefix !in 8..30) continue
                val gw = runCatching { longToInet(base or 1L) }.getOrNull() ?: continue
                if (gw.hostAddress !in selfIps) out.add(gw)
            }
        } catch (_: Throwable) {
        }
        try {
            out.add(java.net.InetAddress.getByName("255.255.255.255"))
        } catch (_: Throwable) {
        }
        return out.toList()
    }

    private fun ipToLong(a: Inet4Address): Long {
        val b = a.address
        return ((b[0].toLong() and 0xFF) shl 24) or ((b[1].toLong() and 0xFF) shl 16) or
            ((b[2].toLong() and 0xFF) shl 8) or (b[3].toLong() and 0xFF)
    }

    private fun longToInet(v: Long): java.net.InetAddress? = try {
        java.net.InetAddress.getByAddress(
            byteArrayOf(
                ((v shr 24) and 0xFF).toByte(),
                ((v shr 16) and 0xFF).toByte(),
                ((v shr 8) and 0xFF).toByte(),
                (v and 0xFF).toByte()
            )
        )
    } catch (_: Throwable) {
        null
    }
}
