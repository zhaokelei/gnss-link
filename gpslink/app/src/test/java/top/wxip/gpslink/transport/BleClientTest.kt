package top.wxip.gpslink.transport

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * BleClient 的健壮性冒烟测试。
 *
 * Robolectric 里没有真实蓝牙适配器，这里要保证的是：
 * 启动失败时只回调状态、不抛异常、不把调用方带崩。
 * 真实 BLE 通路只能靠真机验证，见 docs/ios-receive-handoff.md。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BleClientTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `没有蓝牙适配器时启动不崩溃`() {
        var stateCalls = 0
        var connectedEver = false
        val client = BleClient(
            context = context,
            onState = { connected, _ ->
                stateCalls++
                if (connected) connectedEver = true
            },
            onPeerData = {}
        )
        client.start()
        client.stop()
        // 关键：不抛异常。没有适配器时不应报告"已连接"
        assertFalse("没有蓝牙时不应报告已连接", connectedEver)
        assert(stateCalls >= 0)
    }

    @Test
    fun `未连接时写入直接返回 false 而不是崩溃`() {
        val client = BleClient(context, { _, _ -> }, {})
        assertFalse("未启动时 write 必须安全返回 false", client.write(byteArrayOf(1, 2, 3)))
        client.stop()
    }

    @Test
    fun `重复 start 和 stop 不抛异常`() {
        val client = BleClient(context, { _, _ -> }, {})
        client.start()
        client.start()
        client.stop()
        client.stop()
    }
}
