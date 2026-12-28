package top.wxip.gpslink.core

import android.content.Context
import android.location.LocationManager
import android.os.Build
import top.wxip.gpslink.mock.InjectionProfile
import top.wxip.gpslink.mock.MockLocationEngine

/**
 * 本机导航能力深度检测：只读环境体检 + 动态轨迹连续移动 + 4 注入策略对照。
 *
 * 对应竞品的「本机导航能力深度检测（含动态移动与策略对照）」：
 *  - 先跑只读体检（权限 / 模拟位置 / 定位服务 / 硬件 / 传感器 / Shizuku 等）；
 *  - 有模拟位置授权时，依次用 4 个注入策略各跑 6 个连续移动坐标，
 *    每一步从系统回读，判断「首点是否生效」与「能否持续跟随移动」；
 *  - 输出各策略结果、推荐档案与完整文本报告。
 */
object DeepNavTest {

    enum class StrategyState(val label: String) { OK("正常"), PARTIAL("部分"), FAIL("未通过"), SKIPPED("未测") }

    data class StrategyResult(
        val profile: InjectionProfile,
        val state: StrategyState,
        val firstFollow: Boolean,
        val followSteps: Int,
        val totalSteps: Int,
        val maxOffsetM: Double,
        val note: String
    )

    data class Outcome(
        val usedMock: Boolean,
        val strategies: List<StrategyResult>,
        val checks: List<DeviceDiagnostics.Item>,
        val conclusion: String,
        val advice: String,
        val recommended: InjectionProfile?,
        val report: String,
        val finishedAt: Long
    )

    /** 与竞品一致的 4 个对照策略（A 纯 GPS / B 融合直通优先 / C 无 GPS 零硬件全通道 / D 标准 GNSS 全通道） */
    val STRATEGIES: List<InjectionProfile> = listOf(
        InjectionProfile.GPS_ONLY,
        InjectionProfile.FUSED_PRIORITY,
        InjectionProfile.NO_GNSS_COMPAT,
        InjectionProfile.STANDARD_GNSS
    )

    const val TOTAL_STEPS = 11
    private const val STEPS = 6
    private const val STEP_MS = 320L
    private const val FOLLOW_TOLERANCE_M = 35.0
    private const val BASE_LAT = 39.9042
    private const val BASE_LON = 116.4074

    fun run(
        ctx: Context,
        onProgress: (step: Int, total: Int, label: String) -> Unit = { _, _, _ -> },
        cancelled: () -> Boolean = { false }
    ): Outcome {
        val total = TOTAL_STEPS
        val checks = ArrayList<DeviceDiagnostics.Item>()
        val report = StringBuilder()
        val tf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        report.append("GNSS Link 本机导航能力检测报告\n")
        report.append("检测时间: ${tf.format(java.util.Date())}\n")
        report.append("设备: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        report.append("应用: GNSS Link v").append(appVersion(ctx)).append("\n\n")

        onProgress(1, total, "读取设备型号与 ROM 信息…")
        if (cancelled()) return aborted(ctx, false, emptyList(), checks, report, "检测已取消")

        onProgress(2, total, "检查定位运行时权限与模拟位置授权…")
        val inspect = try { DeviceDiagnostics.inspect(ctx).items } catch (_: Throwable) { emptyList() }
        checks.addAll(inspect)

        onProgress(3, total, "检查系统定位服务与 provider 槽位…")
        val engine = MockLocationEngine(ctx)
        val model = try { DeviceModel.detect(ctx) } catch (_: Throwable) { null }
        val mockGranted = try { engine.isSelectedAsMockApp() } catch (_: Throwable) { false }
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locOn = try {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Throwable) {
            false
        }

        val strategies = ArrayList<StrategyResult>()
        if (!mockGranted || !locOn) {
            val reason = when {
                !mockGranted -> "未授权模拟位置，跳过动态实测"
                else -> "系统定位总开关未开启，跳过动态实测"
            }
            for (p in STRATEGIES) {
                strategies.add(StrategyResult(p, StrategyState.SKIPPED, false, 0, STEPS, -1.0, reason))
            }
        } else {
            onProgress(4, total, "探测 gps / network / fused / passive 通道…")
            if (cancelled()) return aborted(ctx, mockGranted, strategies, checks, report, "检测已取消")
            STRATEGIES.forEachIndexed { idx, profile ->
                if (cancelled()) return aborted(ctx, mockGranted, strategies, checks, report, "检测已取消")
                onProgress(5 + idx, total, "动态轨迹与策略对照：正在实测「${profile.label}」（${idx + 1}/${STRATEGIES.size}）…")
                strategies.add(runStrategy(engine, profile))
                try {
                    Thread.sleep(200)
                } catch (_: InterruptedException) {
                }
            }
        }

        onProgress(9, total, "动态实测完成，正在汇总结果…")
        val ran = strategies.filter { it.state != StrategyState.SKIPPED }
        val okOnes = ran.filter { it.state == StrategyState.OK }
        val partial = ran.filter { it.state == StrategyState.PARTIAL }
        val dynamicRecommended: InjectionProfile? = when {
            okOnes.isNotEmpty() -> okOnes.minByOrNull { it.maxOffsetM }?.profile
            partial.isNotEmpty() -> partial.maxByOrNull { it.followSteps }?.profile
            else -> null
        }
        // 动态实测没有可用策略（或未授权只读）时，退回「机型适配」的推荐档案
        val recommended: InjectionProfile? = dynamicRecommended ?: model?.recommendedProfile
        val conclusion = when {
            !mockGranted -> "尚未授予模拟位置权限，仅完成只读层探测。" +
                (if (recommended != null) "已按机型适配推荐「${recommended.label}」。" else "")
            !locOn -> "系统定位总开关未开启，无法完成动态实测。"
            strategies.all { it.state == StrategyState.SKIPPED } -> "未执行动态写入对比（需要开启系统定位并授予模拟位置权限）。"
            okOnes.isNotEmpty() -> "${okOnes.size}/${STRATEGIES.size} 个策略动态跟随正常，系统能持续跟进注入位置。"
            partial.isNotEmpty() -> "部分策略能让首点生效但无法持续跟随移动（疑似被系统网络/融合定位拉回）。"
            else -> "所有测试策略均未能让系统持续跟随注入位置，请检查模拟位置授权与系统定位设置。"
        }
        onProgress(10, total, "生成结论与针对性建议…")
        val baseAdvice = buildAdvice(ctx, mockGranted, locOn, okOnes.size, partial.size, recommended, strategies)
        val advice = if (model == null) baseAdvice else buildString {
            append("• 机型识别：").append(model.brief()).append("\n")
            append("• 机型适配（").append(model.brandLabel).append(" / ").append(model.romName).append("）：")
                .append(model.recommendReason).append("\n")
            model.steps.forEach { append("  - ").append(it).append("\n") }
            append("• Shizuku：").append(model.shizukuHint).append("\n")
            append(baseAdvice)
        }
        onProgress(11, total, "生成 11 节完整诊断文本报告…")
        val fullReport = try {
            DeepReport.build(ctx, strategies, conclusion, recommended?.label, mockGranted, locOn, advice)
        } catch (t: Throwable) {
            report.append("\n[完整报告生成异常：${t.message ?: t.javaClass.simpleName}]\n").toString()
        }

        return Outcome(
            usedMock = mockGranted,
            strategies = strategies,
            checks = checks,
            conclusion = conclusion,
            advice = advice,
            recommended = recommended,
            report = fullReport,
            finishedAt = System.currentTimeMillis()
        )
    }

    private fun appVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "未知"
    } catch (_: Throwable) {
        "未知"
    }

    private fun shizukuLabel(ctx: Context): String {
        val installed = top.wxip.gpslink.mock.ShizukuHelper.isInstalled(ctx)
        val available = top.wxip.gpslink.mock.ShizukuHelper.isAvailable()
        val granted = available && top.wxip.gpslink.mock.ShizukuHelper.hasPermission()
        val enabled = Prefs.loadShizukuEnabled(ctx)
        return when {
            granted && enabled -> "已授权并启用"
            granted -> "已授权（未启用）"
            available -> "待授权"
            installed -> "已安装但服务未启动"
            else -> "未安装"
        }
    }

    private fun buildAdvice(
        ctx: Context,
        mockGranted: Boolean,
        locOn: Boolean,
        okCount: Int,
        partialCount: Int,
        recommended: InjectionProfile?,
        strategies: List<StrategyResult>
    ): String {
        val sb = StringBuilder()
        sb.append("• 检测结论：")
        sb.append(
            when {
                !mockGranted -> "尚未授予模拟位置权限，仅完成只读层探测。请在开发者选项里把本应用设为「模拟位置信息应用」，或使用 Shizuku 一键授权后重新检测。"
                !locOn -> "系统定位总开关未开启，地图不会分发任何位置；请先打开位置信息再重新检测。"
                okCount > 0 -> "有 $okCount 个注入策略能被系统持续跟随，推荐设为「${recommended?.label ?: "智能适配"}」。"
                partialCount > 0 -> "有策略只能让首点生效、后续移动不跟随，常见原因是系统网络/融合定位把位置拉回；可尝试「${recommended?.label ?: "纯 GPS 透传"}」并开启 Shizuku 的「关闭系统融合定位」。"
                else -> "所有策略都未能在系统层生效：请确认已授予模拟位置、关闭 WLAN/蓝牙扫描干扰，或安装 Shizuku 使用「Shell 通道兜底」。"
            }
        ).append("\n")
        sb.append("• 使用建议：优先在「设置 → 注入档案」里选择推荐档案；接收端保持前台或开启「后台保活（悬浮窗 + 常驻通知）」，避免切到地图后被系统冻结。\n")
        val gpsItem = strategies.firstOrNull { it.profile == InjectionProfile.NO_GNSS_COMPAT }
        if (gpsItem != null && gpsItem.state == StrategyState.OK) {
            sb.append("• 无 GPS 硬件兼容：本机「无 GPS 平板兼容」策略也能持续跟随，可作为无 GNSS 设备的首选。\n")
        }
        sb.append("• 干扰排查：若地图蓝点偶发跳回真实位置，请检查系统「WLAN/蓝牙扫描」是否开启、定位模式是否为高精度融合；Shizuku 增强可一键关闭这些干扰。\n")
        sb.append("• 地图验证：在「信号与卫星详情」里点「地图查看」可直接打开当前注入坐标核对蓝点落位。\n")
        return sb.toString()
    }

    private fun aborted(
        ctx: Context,
        usedMock: Boolean,
        strategies: List<StrategyResult>,
        checks: List<DeviceDiagnostics.Item>,
        report: StringBuilder,
        conclusion: String
    ): Outcome {
        report.append("\n[检测在用户取消后终止]\n")
        return Outcome(
            usedMock = usedMock,
            strategies = strategies,
            checks = checks,
            conclusion = conclusion,
            advice = "检测已取消，可随时点击「重新检测」。",
            recommended = null,
            report = report.toString(),
            finishedAt = System.currentTimeMillis()
        )
    }

    private fun runStrategy(engine: MockLocationEngine, profile: InjectionProfile): StrategyResult {
        try {
            engine.release()
            engine.prepare(profile)
        } catch (t: Throwable) {
            return StrategyResult(profile, StrategyState.FAIL, false, 0, STEPS, -1.0, "启用失败：${t.message ?: "未知原因"}")
        }
        var firstFollow = false
        var follow = 0
        var maxOffset = 0.0
        var anyRead = false
        try {
            for (i in 0 until STEPS) {
                // 沿东北方向每步约 8 米，模拟连续移动（区分「首点改掉」与「后续持续动」）
                val lat = BASE_LAT + i * 0.000052
                val lon = BASE_LON + i * 0.000090
                val frame = LocationFrame(
                    lat = lat,
                    lon = lon,
                    altitude = 30.0,
                    accuracy = 5f,
                    speed = 5.5f,
                    bearing = 45f,
                    verticalAccuracy = 5f,
                    speedAccuracy = 0.6f,
                    bearingAccuracy = 15f,
                    timeMs = System.currentTimeMillis(),
                    srcAgeMs = 0L
                )
                engine.inject(frame, null)
                try {
                    Thread.sleep(STEP_MS)
                } catch (_: InterruptedException) {
                }
                val rb = engine.readBack()
                if (rb != null) {
                    anyRead = true
                    val d = Geo.distanceMeters(lat, lon, rb.lat, rb.lon)
                    if (i == 0) firstFollow = d <= FOLLOW_TOLERANCE_M
                    if (d <= FOLLOW_TOLERANCE_M) follow++
                    if (d > maxOffset) maxOffset = d
                }
            }
        } catch (t: Throwable) {
            try {
                engine.release()
            } catch (_: Throwable) {
            }
            return StrategyResult(profile, StrategyState.FAIL, firstFollow, follow, STEPS, maxOffset, "注入异常：${t.message ?: t.javaClass.simpleName}")
        } finally {
            try {
                engine.release()
            } catch (_: Throwable) {
            }
        }
        val state = when {
            !anyRead -> StrategyState.FAIL
            follow >= STEPS -> StrategyState.OK
            follow > 0 -> StrategyState.PARTIAL
            else -> StrategyState.FAIL
        }
        val loc = java.util.Locale.US
        val note = when (state) {
            StrategyState.OK -> "首点生效且 $STEPS 步连续跟随正常"
            StrategyState.PARTIAL ->
                if (firstFollow) "首点生效，但后续只跟随 $follow/$STEPS 步（可能被系统融合定位拉回）"
                else "仅部分步骤跟随（$follow/$STEPS 步）"
            StrategyState.FAIL ->
                if (!anyRead) "未从系统回读到注入坐标（通道未生效或被更高优先级来源覆盖）"
                else "回读与注入点偏差过大（最大 ${"%.0f".format(loc, maxOffset)} 米）"
            StrategyState.SKIPPED -> "未执行"
        }
        return StrategyResult(profile, state, firstFollow, follow, STEPS, if (anyRead) maxOffset else -1.0, note)
    }
}
