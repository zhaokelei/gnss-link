package top.wxip.gpslink.transport

/**
 * 蓝牙 RFCOMM 链路健康判定（纯逻辑，便于单测）。
 *
 * 背景：Android 的 BluetoothSocket 在链路半开（对端已断但本端未收到 EOF）时，
 * 读线程会一直阻塞、写操作也可能卡在底层缓冲里不返回，表现为「发了几秒就断、日志却没有任何报错」。
 * 这里用三个时间阈值把这种状态识别出来，由 BtSender / BtReceiver 主动关掉旧 socket 并重连：
 *  - 写卡死：一次 write 超过 [WRITE_TIMEOUT_MS] 还没返回；
 *  - 发送端无应答：本端最近在发数据，但超过 [TX_NO_REPLY_MS] 没收到对端任何一行（接收端每 2 秒会发 BEAT）；
 *  - 接收端有数据后静默：这次连接里曾收到过对端数据，但超过 [RX_SILENT_MS] 再没收到任何一行。
 */
object BtLinkHealth {
    const val WRITE_TIMEOUT_MS = 3000L
    const val TX_NO_REPLY_MS = 8000L
    const val RX_SILENT_MS = 15000L

    /** 一次 write 超过 timeoutMs 还没结束 → 写卡死 */
    fun writeStuck(nowElapsed: Long, writeStartElapsed: Long, timeoutMs: Long = WRITE_TIMEOUT_MS): Boolean =
        writeStartElapsed > 0L && nowElapsed - writeStartElapsed > timeoutMs

    /**
     * 发送端无应答：最近 idleMs 内发过数据（lastSentAt 还有效），
     * 但从 connectedAt 或 lastRecvAt（取较晚者）算起已超过 idleMs 没收到对端任何一行。
     */
    fun txNoReply(
        now: Long,
        connectedAt: Long,
        lastSentAt: Long,
        lastRecvAt: Long,
        idleMs: Long = TX_NO_REPLY_MS
    ): Boolean {
        if (connectedAt <= 0L || lastSentAt <= 0L) return false
        if (now - lastSentAt > idleMs) return false
        val ref = if (lastRecvAt > 0L) lastRecvAt else connectedAt
        return now - ref > idleMs
    }

    /** 接收端：本次连接曾收到过数据，但之后静默超过 idleMs */
    fun rxSilent(now: Long, lastRecvAt: Long, idleMs: Long = RX_SILENT_MS): Boolean =
        lastRecvAt > 0L && now - lastRecvAt > idleMs
}
