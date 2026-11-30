package top.wxip.gpslink

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 横竖屏布局一致性检查。
 *
 * `layout/` 与 `layout-land/` 是两套文件，同一个页面在两边必须暴露同样的控件 id。
 * 少一个 id 的后果不是"少显示一个控件"，而是 `findViewById` 返回 null 抛异常，
 * 被 render 的 try/catch 吞掉后界面**静默不响应**——线上表现就是"点了没反应"。
 *
 * 1.3.13 之前就踩过：横屏 page_settings 少了 mode_ble / link_hint。
 */
class LayoutParityTest {

    private val resDir = File("src/main/res")

    private fun idsOf(file: File): Set<String> =
        Regex("""@\+id/(\w+)""")
            .findAll(file.readText())
            .map { it.groupValues[1] }
            .toSet()

    @Test
    fun `每个布局限定符目录都与竖屏保持同样的 id`() {
        val base = File(resDir, "layout")
        assertTrue("找不到 layout 目录：${base.absolutePath}", base.isDirectory)

        val qualifierDirs = resDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("layout-") }
            .orEmpty()
        assertTrue("应当至少存在 layout-land", qualifierDirs.any { it.name == "layout-land" })

        val problems = mutableListOf<String>()
        for (dir in qualifierDirs) {
            for (file in dir.listFiles()?.filter { it.name.endsWith(".xml") }.orEmpty()) {
                val portrait = File(base, file.name)
                if (!portrait.exists()) continue
                val a = idsOf(portrait)
                val b = idsOf(file)
                val missing = a - b
                val extra = b - a
                if (missing.isNotEmpty()) problems += "${dir.name}/${file.name} 缺少 id: $missing"
                if (extra.isNotEmpty()) problems += "${dir.name}/${file.name} 多出 id: $extra"
            }
        }
        assertTrue("横竖屏布局 id 不一致：\n" + problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `所有页面布局都被 onConfigurationChanged 重载覆盖`() {
        // 重载逻辑在 MainActivity.onConfigurationChanged，这里只确认资源层面存在两套
        val required = listOf("page_link", "page_sat", "page_access", "page_settings", "page_about")
        for (name in required) {
            assertTrue("缺少竖屏 $name", File(resDir, "layout/$name.xml").exists())
        }
        // about 页只有一套也允许，其余页面横屏必须存在
        for (name in listOf("page_link", "page_sat", "page_access", "page_settings")) {
            assertTrue("缺少横屏 $name", File(resDir, "layout-land/$name.xml").exists())
        }
    }
}
