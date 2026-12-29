package top.wxip.gpslink

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 深度检测页旋转不重建的配置回归测试（避免检测中途被中断重跑） */
class DeepTestRotationConfigTest {

    @Test
    fun `DeepTestActivity 声明了横竖屏 configChanges`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val idx = manifest.indexOf("DeepTestActivity")
        assertTrue("Manifest 中找不到 DeepTestActivity", idx >= 0)
        val block = manifest.substring(idx, (idx + 500).coerceAtMost(manifest.length))
        assertTrue("DeepTestActivity 应声明 configChanges 避免旋转重建", block.contains("configChanges"))
        assertTrue(block.contains("orientation"))
        assertTrue(block.contains("screenSize"))
    }
}
