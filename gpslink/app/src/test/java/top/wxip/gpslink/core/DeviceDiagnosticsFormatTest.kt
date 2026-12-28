package top.wxip.gpslink.core

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.wxip.gpslink.mock.InjectionProfile
import java.util.Calendar

/**
 * DeviceDiagnostics 纯文本报告格式的纯 JVM 单测。
 *
 * 不依赖 Robolectric：只喂数据给 [DeviceDiagnostics.formatText]（format 内部拼装用的纯函数），
 * 校验分组顺序、状态标记、运行状态段落、补充段落以及公开方法签名与 MainActivity 的约定。
 */
class DeviceDiagnosticsFormatTest {

    private val fixedTime: Long = Calendar.getInstance().apply {
        set(2026, Calendar.MAY, 20, 14, 30, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private val appLine = "GNSS Link v1.3.19 (versionCode 37)"
    private val devLine = "Xiaomi 23127PN0CC · Android 14 (API 34)"

    private fun sampleReport(): DeviceDiagnostics.Report = DeviceDiagnostics.Report(
        items = listOf(
            DeviceDiagnostics.Item(
                "perm.fine", "权限", "定位权限",
                DeviceDiagnostics.Status.OK, "已授予精确位置（粗略定位也已授予）"
            ),
            DeviceDiagnostics.Item(
                "perm.overlay", "权限", "悬浮窗权限",
                DeviceDiagnostics.Status.WARN, "未授予，后台保活只能依赖常驻通知",
                "到「授权」页授予悬浮窗权限"
            ),
            DeviceDiagnostics.Item(
                "mock.granted", "模拟位置", "模拟位置授权",
                DeviceDiagnostics.Status.BAD, "未被选为模拟位置应用；需到 设置 → 开发者选项 里选择本应用",
                "设置 → 开发者选项 → 选择模拟位置信息应用 → 选中「GNSS Link」"
            ),
            DeviceDiagnostics.Item(
                "env.android", "系统环境", "系统与机型",
                DeviceDiagnostics.Status.INFO, devLine
            )
        ),
        okCount = 1,
        warnCount = 1,
        badCount = 1,
        summary = "发现 1 项异常、1 项需注意",
        vendorHint = "MIUI/HyperOS：省电策略设为「无限制」并允许自启动。",
        generatedAt = fixedTime
    )

    private fun runningStatus(): LinkStatus = LinkStatus(
        running = true,
        role = Role.RECEIVER,
        peer = "192.168.1.9",
        online = true,
        rttMs = 3L,
        lossPercent = 0f,
        lat = 31.23040,
        lon = 121.47370,
        accuracy = 5f,
        fixCount = 128L,
        rateHz = 8.2f,
        fixAgeMs = 300L,
        bridging = false,
        verifyAvailable = true,
        verifyMock = true,
        verifyProvider = "gps",
        verifyDeltaM = 1.2,
        nmeaPort = 0,
        injectProfile = "auto"
    )

    @Test
    fun formatText_containsHeaderGroupsAndConclusion() {
        val text = DeviceDiagnostics.formatText(
            appLine, devLine, sampleReport(), runningStatus(), ""
        )
        val lines = text.split("\n")

        assertEquals("GNSS Link 设备诊断报告", lines[0])
        assertTrue(text.contains("生成时间: 2026-05-20 14:30:00\n"))
        assertTrue(text.contains("应用: GNSS Link v1.3.19 (versionCode 37)\n"))
        assertTrue(text.contains("设备: Xiaomi 23127PN0CC · Android 14 (API 34)\n"))
        assertTrue(text.contains("----------------------------------------\n"))

        assertTrue(text.contains("[OK] 定位权限 · 已授予精确位置"))
        assertTrue(text.contains("[!!] 悬浮窗权限 · 未授予，后台保活只能依赖常驻通知"))
        assertTrue(text.contains("    建议: 到「授权」页授予悬浮窗权限\n"))
        assertTrue(text.contains("[XX] 模拟位置授权 · 未被选为模拟位置应用"))
        assertTrue(text.contains("[i] 系统与机型 · Xiaomi 23127PN0CC · Android 14 (API 34)"))

        assertTrue(text.contains("体检结论: 发现 1 项异常、1 项需注意\n"))
        assertTrue(text.contains("厂商建议: MIUI/HyperOS：省电策略设为「无限制」并允许自启动。\n"))
        assertFalse("extra 为空时不应出现补充段", text.contains("[补充]"))
    }

    @Test
    fun formatText_keepsGroupOrderAndCheckOrder() {
        val text = DeviceDiagnostics.formatText(appLine, devLine, sampleReport())
        val iPerm = text.indexOf("[权限]")
        val iMock = text.indexOf("[模拟位置]")
        val iEnv = text.indexOf("[系统环境]")
        assertTrue(iPerm > 0 && iMock > iPerm && iEnv > iMock)

        // 同一分组内按传入顺序输出
        val iFine = text.indexOf("[OK] 定位权限")
        val iOverlay = text.indexOf("[!!] 悬浮窗权限")
        assertTrue(iFine in 1 until iOverlay)
        // 分组标题只出现一次
        assertEquals(iPerm, text.lastIndexOf("[权限]"))
    }

    @Test
    fun formatText_runtimeSectionMatchesRunningStatus() {
        val text = DeviceDiagnostics.formatText(appLine, devLine, sampleReport(), runningStatus())
        assertTrue(text.contains("[最近运行状态]\n"))
        assertTrue(text.contains("角色: 接收端\n"))
        assertTrue(text.contains("运行: 是 · 注入档案: auto\n"))
        assertTrue(text.contains("链路: 对端 192.168.1.9 · 在线 是 · RTT 3 ms · 丢包 0.0%\n"))
        assertTrue(
            text.contains(
                "定位: 31.23040, 121.47370 · 精度 ±5 m · 帧数 128 · 8.2 Hz · 源点年龄 0.3 s · 断链保持 否\n"
            )
        )
        assertTrue(text.contains("注入校验: 回读偏差 1.2 m · mock 是 · provider gps\n"))
        assertTrue(text.contains("NMEA: 未开启\n"))
        assertFalse(text.contains("固定点:"))
    }

    @Test
    fun formatText_defaultStatusIsIdle() {
        val text = DeviceDiagnostics.formatText(appLine, devLine, sampleReport(), LinkStatus(), "")
        assertTrue(text.contains("角色: 未开始\n"))
        assertTrue(text.contains("运行: 否 · 注入档案: 默认\n"))
        assertTrue(text.contains("链路: 对端 无 · 在线 否 · RTT 未知 · 丢包 0.0%\n"))
        assertTrue(text.contains("定位: 尚无定位数据 · 帧数 0\n"))
        assertTrue(text.contains("注入校验: 未进行（暂无系统回读数据）\n"))
        assertTrue(text.contains("NMEA: 未开启\n"))
    }

    @Test
    fun formatText_nmeaAndBridgeAndSenderDetails() {
        val status = LinkStatus(
            running = true,
            role = Role.SENDER,
            peer = "",
            online = false,
            rttMs = -1L,
            lossPercent = 2.5f,
            lat = 39.9042,
            lon = 116.4074,
            accuracy = 0f,
            fixCount = 7L,
            rateHz = 1.0f,
            fixAgeMs = -1L,
            bridging = true,
            rejectedFrames = 3L,
            fixedName = "天安门",
            fixedOverride = true,
            verifyAvailable = true,
            verifyMock = false,
            verifyProvider = "",
            verifyDeltaM = -1.0,
            nmeaPort = 10110,
            nmeaClients = 2,
            injectProfile = "gps_only"
        )
        val text = DeviceDiagnostics.formatText(appLine, devLine, sampleReport(), status)
        assertTrue(text.contains("角色: 发送端\n"))
        assertTrue(text.contains("运行: 是 · 注入档案: gps_only\n"))
        assertTrue(text.contains("链路: 对端 无 · 在线 否 · RTT 未知 · 丢包 2.5%\n"))
        assertTrue(
            text.contains(
                "定位: 39.90420, 116.40740 · 精度 未知 · 帧数 7 · 1.0 Hz · 源点年龄 未知 · 断链保持 是\n"
            )
        )
        assertTrue(text.contains("固定点: 天安门（接收已暂停）\n"))
        assertTrue(text.contains("注入校验: 回读偏差 未知 · mock 否 · provider 无\n"))
        assertTrue(text.contains("NMEA: 端口 10110 · 客户端 2\n"))
    }

    @Test
    fun formatText_appendsExtraBlockOnlyWhenPresent() {
        val withExtra = DeviceDiagnostics.formatText(
            appLine, devLine, sampleReport(), runningStatus(), "动态写入自检：回读偏差 1.2 米"
        )
        assertTrue(withExtra.contains("[补充]\n动态写入自检：回读偏差 1.2 米\n"))
        assertTrue(withExtra.indexOf("[补充]") > withExtra.indexOf("NMEA: 未开启"))

        val blankExtra = DeviceDiagnostics.formatText(
            appLine, devLine, sampleReport(), runningStatus(), "   "
        )
        assertFalse(blankExtra.contains("[补充]"))
    }

    @Test
    fun formatText_handlesEmptyReportAndBlankFields() {
        val empty = DeviceDiagnostics.Report(
            items = emptyList(), okCount = 0, warnCount = 0, badCount = 0,
            summary = "", vendorHint = "", generatedAt = fixedTime
        )
        val text = DeviceDiagnostics.formatText(appLine, devLine, empty)
        assertTrue(text.contains("（无体检条目）\n"))
        // summary 为空时按计数回算；vendorHint 为空时给出占位
        assertTrue(text.contains("体检结论: 全部 0 项检查通过\n"))
        assertTrue(text.contains("厂商建议: 无\n"))
        assertTrue(text.endsWith("\n"))
    }

    @Test
    fun lineOf_usesStatusMarkAndMiddleDot() {
        val item = DeviceDiagnostics.Item(
            "perm.fine", "权限", "定位权限",
            DeviceDiagnostics.Status.OK, "已授予精确位置"
        )
        assertEquals("[OK] 定位权限 · 已授予精确位置", DeviceDiagnostics.lineOf(item))
        // action 默认空串；Item 字段契约保持不变
        assertEquals("", item.action)
        assertEquals("就绪", DeviceDiagnostics.Status.OK.label)
        assertEquals("[XX]", DeviceDiagnostics.Status.BAD.mark)
        assertEquals("[!!]", DeviceDiagnostics.Status.WARN.mark)
        assertEquals("[i]", DeviceDiagnostics.Status.INFO.mark)
    }

    @Test
    fun summaryOf_followsPriorityRules() {
        assertEquals("发现 2 项异常、3 项需注意", DeviceDiagnostics.summaryOf(5, 3, 2))
        assertEquals("发现 1 项异常、0 项需注意", DeviceDiagnostics.summaryOf(5, 0, 1))
        assertEquals("3 项需注意，其余 5 项就绪", DeviceDiagnostics.summaryOf(5, 3, 0))
        assertEquals("全部 9 项检查通过", DeviceDiagnostics.summaryOf(9, 0, 0))
    }

    @Test
    fun vendorHintFor_mapsManufacturers() {
        val xiaomi = DeviceDiagnostics.vendorHintFor("Xiaomi")
        assertTrue(xiaomi.contains("无限制") && xiaomi.contains("自启动"))
        assertTrue(DeviceDiagnostics.vendorHintFor("Redmi").contains("无限制"))

        val huawei = DeviceDiagnostics.vendorHintFor("HUAWEI")
        assertTrue(huawei.contains("应用启动管理") && huawei.contains("手动管理"))
        assertTrue(DeviceDiagnostics.vendorHintFor("HONOR").contains("手动管理"))

        val oppo = DeviceDiagnostics.vendorHintFor("OPPO")
        assertTrue(oppo.contains("不优化") || oppo.contains("允许后台运行"))
        assertTrue(DeviceDiagnostics.vendorHintFor("OnePlus").contains("ColorOS"))
        assertTrue(DeviceDiagnostics.vendorHintFor("realme").contains("ColorOS"))

        val vivo = DeviceDiagnostics.vendorHintFor("vivo")
        assertTrue(vivo.contains("后台高耗电") && vivo.contains("自启动"))
        assertTrue(DeviceDiagnostics.vendorHintFor("iQOO").contains("后台高耗电"))

        assertTrue(DeviceDiagnostics.vendorHintFor("samsung").contains("不受限制"))

        val fallback = DeviceDiagnostics.vendorHintFor("SomeBrand")
        assertTrue(fallback.contains("不受限制") && fallback.contains("后台运行"))
        assertTrue(DeviceDiagnostics.vendorHintFor(null).contains("不受限制"))
        // 建议里不允许出现 emoji（补充平面符号或常见 emoji 区）
        for (m in listOf("Xiaomi", "HUAWEI", "OPPO", "vivo", "samsung", "Other")) {
            val hint = DeviceDiagnostics.vendorHintFor(m)
            assertFalse(hint.any { it.code >= 0x1F000 || it.code in 0x2600..0x27BF })
        }
    }

    @Test
    fun publicApi_matchesMainActivityContract() {
        val c = DeviceDiagnostics::class.java
        assertNotNull(DeviceDiagnostics::class.java.getField("INSTANCE"))

        val inspect = c.getMethod("inspect", Context::class.java)
        assertEquals(DeviceDiagnostics.Report::class.java, inspect.returnType)

        val slot = c.getMethod("slotTest", Context::class.java, InjectionProfile::class.java)
        assertEquals(List::class.java, slot.returnType)

        val format = c.getMethod(
            "format",
            Context::class.java,
            DeviceDiagnostics.Report::class.java,
            LinkStatus::class.java,
            String::class.java
        )
        assertEquals(String::class.java, format.returnType)

        val export = c.getMethod("export", Context::class.java, String::class.java)
        assertEquals(java.io.File::class.java, export.returnType)

        val line = c.getMethod("lineOf", DeviceDiagnostics.Item::class.java)
        assertEquals(String::class.java, line.returnType)

        // Report / Item / Status 字段名与顺序契约
        val reportFields = DeviceDiagnostics.Report::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
        assertEquals(
            listOf("items", "okCount", "warnCount", "badCount", "summary", "vendorHint", "generatedAt"),
            reportFields
        )
        val itemFields = DeviceDiagnostics.Item::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
        assertEquals(listOf("key", "group", "title", "status", "detail", "action"), itemFields)
    }
}
