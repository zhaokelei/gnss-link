package top.wxip.gpslink

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.wxip.gpslink.core.SatMirrorServer
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/** 1.5.2：接收端卫星镜像（模块接入判定 + 卫星快照转发）回归 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SatMirrorServerTest {

    @Test
    fun `模块HELLO接入后可发布卫星快照且断开后清理`() {
        val got = AtomicReference<String>()
        SatMirrorServer.start { pkg -> got.set(pkg) }
        try {
            val s = Socket()
            s.connect(InetSocketAddress("127.0.0.1", SatMirrorServer.PORT), 1500)
            val out = s.getOutputStream()
            out.write("{\"t\":\"HELLO\",\"pkg\":\"com.autotest.navi\"}\n".toByteArray(Charsets.UTF_8))
            out.flush()

            val deadline = System.currentTimeMillis() + 2500
            while (!SatMirrorServer.hasModuleClient() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue("收到 HELLO 后应判定模块已接入", SatMirrorServer.hasModuleClient())
            assertTrue(SatMirrorServer.modulePackages().contains("com.autotest.navi"))
            Thread.sleep(150)
            assertTrue("应回调模块包名", got.get() == "com.autotest.navi")

            val sat = "{\"v\":1,\"t\":\"SAT\",\"s\":[[1,1,35.0,1575.42,1,45,120]]}"
            SatMirrorServer.publish(sat)
            s.soTimeout = 2500
            val line = BufferedReader(InputStreamReader(s.inputStream)).readLine()
            assertTrue("模块客户端应收到 T_SAT 快照: $line", line != null && line.contains("\"SAT\""))

            assertTrue("连接期间应判定模块在线", SatMirrorServer.isModuleOnline())
            s.close()
            val deadline2 = System.currentTimeMillis() + 2500
            while (SatMirrorServer.hasModuleClient() && System.currentTimeMillis() < deadline2) Thread.sleep(20)
            assertFalse("模块断开后实时接入应为空", SatMirrorServer.hasModuleClient())
            assertTrue("断开后的宽限期内仍视为在线，避免按钮与模块状态闪断", SatMirrorServer.isModuleOnline())
        } finally {
            SatMirrorServer.stop()
        }
        assertFalse("停止镜像后不应残留模块客户端", SatMirrorServer.hasModuleClient())
    }
}
