package top.wxip.gpslink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import top.wxip.gpslink.core.DeepNavTest
import top.wxip.gpslink.core.DeviceDiagnostics
import top.wxip.gpslink.core.LinkBus
import top.wxip.gpslink.core.Prefs
import top.wxip.gpslink.mock.MockLocationEngine
import top.wxip.gpslink.mock.ShizukuHelper
import top.wxip.gpslink.ui.UiFx
import kotlin.concurrent.thread

/**
 * 本机导航能力检测（深度检测页）。
 *
 * 对齐竞品「本机导航能力检测」的交互：
 *  - 顶部进度主卡：步骤计数（1/11）+ 当前步骤说明 + 进度条 + 取消；
 *  - 结果摘要卡：只读/完整检测徽章、机型、结论、4 项指标（原生GPS / 动态融合 / 模拟授权 / Shizuku）；
 *  - 概览卡片：结论与建议 + 动态轨迹与 4 策略实测（每策略结果、推荐档案、一键应用）+ 权限保活干扰源体检；
 *  - 完整文本报告：复制 / 导出分享 .txt。
 *
 * 检测在后台线程进行，销毁页面即取消；任何异常都降级成结果说明，不崩溃。
 */
class DeepTestActivity : AppCompatActivity() {

    private var running = false
    @Volatile
    private var cancelled = false
    private var lastOutcome: DeepNavTest.Outcome? = null
    @Volatile
    private var lastStep = 0
    @Volatile
    private var lastStatusText = ""
    private var showReport = false

    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = nightModeOf(Prefs.loadTheme(this))
        super.onCreate(savedInstanceState)
        bindViews()
        UiFx.bindPressFeedback(window.decorView)
        // 进页面自动跑一次；横竖屏切换走 onConfigurationChanged 重排，不会回到这里重复检测
        window.decorView.post {
            if (!running && lastOutcome == null && !isFinishing && !isDestroyed) startTest()
        }
    }

    /**
     * 横竖屏切换 / 系统夜间模式变化时不重建 Activity（manifest 已声明 configChanges），
     * 这里重新加载布局并重放当前进度或检测结果，避免检测进行到一半被中断重跑。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        try {
            bindViews()
            UiFx.bindPressFeedback(window.decorView)
        } catch (t: Throwable) {
            android.util.Log.w("DeepTestActivity", "onConfigurationChanged failed", t)
        }
    }

    override fun onDestroy() {
        cancelled = true
        super.onDestroy()
    }

    /** 加载布局并绑定所有控件监听；onCreate 与 onConfigurationChanged 共用，重复调用安全 */
    private fun bindViews() {
        setContentView(R.layout.activity_deep_test)
        UiFx.protectKitKatFromEllipsize(window.decorView)
        findViewById<TextView>(R.id.deep_back)?.setOnClickListener { finish() }
        findViewById<Button>(R.id.btn_deep_cancel)?.setOnClickListener {
            if (running) {
                cancelled = true
                findViewById<TextView>(R.id.deep_status_title)?.text = "正在取消…"
            }
        }
        findViewById<Button>(R.id.btn_deep_grant)?.setOnClickListener {
            val engine = MockLocationEngine(this)
            if (!engine.openMockSettings()) {
                toast("本机没有开发者选项页面，请用「授权」页的命令行方案授权")
            }
        }
        findViewById<Button>(R.id.btn_deep_rerun)?.setOnClickListener { startTest() }
        findViewById<Button>(R.id.btn_deep_apply)?.setOnClickListener { applyRecommended() }
        findViewById<Button>(R.id.btn_deep_copy)?.setOnClickListener { copyReport() }
        findViewById<Button>(R.id.btn_deep_share)?.setOnClickListener { shareReport() }
        findViewById<RadioGroup>(R.id.deep_tabs)?.setOnCheckedChangeListener { _, id ->
            showReport = id == R.id.deep_tab_report
            applyTabs()
        }
        findViewById<TextView>(R.id.deep_report_text)?.movementMethod =
            android.text.method.ScrollingMovementMethod.getInstance()
        val model = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
        findViewById<TextView>(R.id.deep_model)?.text = model
        // 按当前状态（检测中 / 已有结果 / 初始）重放界面；布局重排后同样调用
        restoreTabs()
        when {
            running -> renderRunningUi()
            lastOutcome != null -> renderOutcome(lastOutcome!!)
        }
    }

    private fun restoreTabs() {
        val target = if (showReport) R.id.deep_tab_report else R.id.deep_tab_overview
        val group = findViewById<RadioGroup>(R.id.deep_tabs)
        if (group != null && group.checkedRadioButtonId != target) {
            // 直接设置可见性，避免依赖监听器的触发时序
            group.check(target)
        }
        applyTabs()
    }

    private fun applyTabs() {
        findViewById<View>(R.id.deep_overview)?.visibility = if (showReport) View.GONE else View.VISIBLE
        findViewById<View>(R.id.deep_report)?.visibility = if (showReport) View.VISIBLE else View.GONE
    }

    /** 检测进行中的界面态（横竖屏重排后恢复用） */
    private fun renderRunningUi() {
        findViewById<TextView>(R.id.deep_status_title)?.text =
            if (cancelled) "正在取消…" else "深度检测进行中（${lastStep.coerceAtLeast(1)}/${DeepNavTest.TOTAL_STEPS}）"
        findViewById<TextView>(R.id.deep_status_text)?.text = lastStatusText.ifBlank { "准备开始…" }
        findViewById<android.widget.ProgressBar>(R.id.deep_progress)?.progress = lastStep
        findViewById<Button>(R.id.btn_deep_cancel)?.visibility = View.VISIBLE
        findViewById<Button>(R.id.btn_deep_rerun)?.isEnabled = false
        findViewById<Button>(R.id.btn_deep_apply)?.isEnabled = false
        findViewById<Button>(R.id.btn_deep_copy)?.isEnabled = false
        findViewById<Button>(R.id.btn_deep_share)?.isEnabled = false
        findViewById<TextView>(R.id.deep_advice)?.text = "正在检测，请稍候…"
        findViewById<TextView>(R.id.deep_recommend)?.text = "推荐注入档案：检测中…"
        findViewById<LinearLayout>(R.id.deep_strategy_list)?.removeAllViews()
        findViewById<LinearLayout>(R.id.deep_check_list)?.removeAllViews()
        findViewById<TextView>(R.id.deep_report_text)?.text = "正在生成报告…"
        findViewById<TextView>(R.id.deep_conclusion)?.text = "正在检测：权限、通道槽位与 4 种注入策略动态对照…"
    }

    private fun nightModeOf(value: String): Int = when (value) {
        "light" -> AppCompatDelegate.MODE_NIGHT_NO
        "dark" -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun startTest() {
        if (running) return
        if (LinkBus.status.running) {
            toast("请先在主界面停止共享或接收，再运行深度检测")
            findViewById<TextView>(R.id.deep_status_text)?.text = "当前有共享/接收任务在运行，请先停止后再点「重新检测」。"
            return
        }
        running = true
        cancelled = false
        lastOutcome = null
        lastStep = 0
        lastStatusText = "准备开始…"
        renderRunningUi()

        thread {
            val outcome = try {
                DeepNavTest.run(
                    ctx = applicationContext,
                    onProgress = { step, total, label ->
                        lastStep = step
                        lastStatusText = label
                        runOnUiThread {
                            if (isFinishing || isDestroyed || cancelled) return@runOnUiThread
                            // 每次从当前视图树取控件：横竖屏重排后新布局也能继续刷新进度
                            findViewById<TextView>(R.id.deep_status_title)?.text = "深度检测进行中（$step/$total）"
                            findViewById<TextView>(R.id.deep_status_text)?.text = label
                            findViewById<android.widget.ProgressBar>(R.id.deep_progress)?.progress = step
                        }
                    },
                    cancelled = { cancelled }
                )
            } catch (t: Throwable) {
                DeepNavTest.Outcome(
                    usedMock = false,
                    strategies = emptyList(),
                    checks = emptyList(),
                    conclusion = "检测过程异常：${t.message ?: t.javaClass.simpleName}",
                    advice = "请重试；若持续失败请截图反馈机型与系统版本。",
                    recommended = null,
                    report = "检测过程异常：${t.message ?: t.javaClass.simpleName}",
                    finishedAt = System.currentTimeMillis()
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                running = false
                renderOutcome(outcome)
            }
        }
    }

    private fun renderOutcome(o: DeepNavTest.Outcome) {
        lastOutcome = o
        val bar = findViewById<android.widget.ProgressBar>(R.id.deep_progress)
        bar?.progress = DeepNavTest.TOTAL_STEPS
        findViewById<Button>(R.id.btn_deep_cancel)?.visibility = View.GONE
        findViewById<Button>(R.id.btn_deep_rerun)?.isEnabled = true
        val full = o.usedMock && o.strategies.any { it.state != DeepNavTest.StrategyState.SKIPPED }

        val title = findViewById<TextView>(R.id.deep_status_title)
        val status = findViewById<TextView>(R.id.deep_status_text)
        title?.text = if (full) "深度检测完成" else if (o.usedMock) "已完成只读检测" else "仅完成只读检测"
        status?.text = o.conclusion

        // 徽章
        findViewById<TextView>(R.id.deep_badge)?.apply {
            text = when {
                full && o.strategies.any { it.state == DeepNavTest.StrategyState.OK } -> "检测完成"
                full -> "检测完成 · 需调整"
                else -> "仅完成只读检测"
            }
            val ok = full && o.strategies.any { it.state == DeepNavTest.StrategyState.OK }
            setTextColor(ContextCompat.getColor(context, if (ok) R.color.ok else R.color.warn))
            setBackgroundResource(if (ok) R.drawable.bg_tag_ok else R.drawable.bg_tag_warn)
        }
        findViewById<TextView>(R.id.deep_conclusion)?.text = o.conclusion

        // 4 项指标
        val gpsItem = o.checks.firstOrNull { it.key == "hw.gps" }
        val gpsText = when (gpsItem?.status) {
            DeviceDiagnostics.Status.OK -> "有"
            DeviceDiagnostics.Status.WARN, DeviceDiagnostics.Status.BAD -> "无"
            else -> "—"
        }
        findViewById<TextView>(R.id.deep_kv_gps)?.text = gpsText
        val fusedText = when {
            !full -> "未测"
            o.strategies.any { it.state == DeepNavTest.StrategyState.OK } -> "正常"
            o.strategies.any { it.state == DeepNavTest.StrategyState.PARTIAL } -> "部分"
            else -> "未通过"
        }
        findViewById<TextView>(R.id.deep_kv_fused)?.text = fusedText
        findViewById<TextView>(R.id.deep_kv_mock)?.text = if (o.usedMock) "已授" else "未授"
        val shizukuText = when {
            ShizukuHelper.isAvailable() && ShizukuHelper.hasPermission() ->
                if (Prefs.loadShizukuEnabled(this)) "已启用" else "已授权"
            ShizukuHelper.isAvailable() -> "待授权"
            ShizukuHelper.isInstalled(this) -> "未开"
            else -> "未装"
        }
        findViewById<TextView>(R.id.deep_kv_shizuku)?.text = shizukuText

        // 建议
        findViewById<TextView>(R.id.deep_advice)?.text = o.advice

        // 动态实测徽章与推荐
        val dynBadge = findViewById<TextView>(R.id.deep_dynamic_badge)
        val ranAny = o.strategies.any { it.state != DeepNavTest.StrategyState.SKIPPED }
        dynBadge?.apply {
            text = when {
                ranAny && o.strategies.any { it.state == DeepNavTest.StrategyState.OK } -> "有可用策略"
                ranAny -> "已完成 · 未通过"
                else -> "未运行"
            }
            setTextColor(ContextCompat.getColor(context, if (ranAny && o.strategies.any { it.state == DeepNavTest.StrategyState.OK }) R.color.ok else R.color.warn))
            setBackgroundResource(if (ranAny && o.strategies.any { it.state == DeepNavTest.StrategyState.OK }) R.drawable.bg_tag_ok else R.drawable.bg_tag_warn)
        }
        findViewById<TextView>(R.id.deep_recommend)?.text =
            "推荐注入档案：" + (o.recommended?.label ?: if (ranAny) "暂无（先解决授权或系统限制）" else "未测（需模拟位置授权）")
        findViewById<TextView>(R.id.deep_strategy_note)?.text = when {
            ranAny -> "判定口径：注入点与系统回读相差 ≤ 35 米视为跟随成功；首点生效但后续不跟随通常是被网络/融合定位拉回。"
            o.usedMock -> "系统定位关闭或策略未执行，打开系统定位开关后重新检测。"
            else -> "未运行动态写入对比：需要开启系统定位、授予模拟位置权限，且共享/接收服务处于停止状态。"
        }

        // 策略结果行
        val host = findViewById<LinearLayout>(R.id.deep_strategy_list)
        host?.removeAllViews()
        if (!ranAny) {
            host?.addView(makeInfoRow("未执行", "授予模拟位置权限后重新检测，即可得到 4 种策略的动态对照结果。", R.color.text_secondary))
        } else {
            o.strategies.forEach { r ->
                val color = when (r.state) {
                    DeepNavTest.StrategyState.OK -> R.color.ok
                    DeepNavTest.StrategyState.PARTIAL -> R.color.warn
                    DeepNavTest.StrategyState.FAIL -> R.color.error
                    DeepNavTest.StrategyState.SKIPPED -> R.color.text_secondary
                }
                val mark = when (r.state) {
                    DeepNavTest.StrategyState.OK -> "✓"
                    DeepNavTest.StrategyState.PARTIAL -> "!"
                    DeepNavTest.StrategyState.FAIL -> "✕"
                    DeepNavTest.StrategyState.SKIPPED -> "–"
                }
                val metrics = buildString {
                    append(r.state.label)
                    append(" · 跟随 ").append(r.followSteps).append("/").append(r.totalSteps)
                    if (r.maxOffsetM >= 0) append(" · 最大偏差 ").append("%.0f m".format(java.util.Locale.US, r.maxOffsetM))
                }
                host?.addView(makeResultRow(mark, color, r.profile.label, r.note, metrics))
            }
        }

        // 体检项列表
        val checkHost = findViewById<LinearLayout>(R.id.deep_check_list)
        checkHost?.removeAllViews()
        o.checks.forEach { item ->
            val color = when (item.status) {
                DeviceDiagnostics.Status.OK -> R.color.ok
                DeviceDiagnostics.Status.WARN -> R.color.warn
                DeviceDiagnostics.Status.BAD -> R.color.error
                DeviceDiagnostics.Status.INFO -> R.color.text_secondary
            }
            val mark = when (item.status) {
                DeviceDiagnostics.Status.OK -> "✓"
                DeviceDiagnostics.Status.WARN -> "!"
                DeviceDiagnostics.Status.BAD -> "✕"
                DeviceDiagnostics.Status.INFO -> "i"
            }
            checkHost?.addView(makeCheckRow(mark, color, item.title, item.detail))
        }

        // 报告
        findViewById<TextView>(R.id.deep_report_text)?.text = o.report
        findViewById<Button>(R.id.btn_deep_copy)?.isEnabled = true
        findViewById<Button>(R.id.btn_deep_share)?.isEnabled = true
        findViewById<Button>(R.id.btn_deep_apply)?.apply {
            isEnabled = o.recommended != null
            text = if (o.recommended != null) "把「${o.recommended!!.label}」设为当前注入档案" else "把推荐档案设为当前注入档案"
        }
        findViewById<View>(R.id.deep_summary_card)?.let { UiFx.popIn(it) }
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun makeInfoRow(mark: String, msg: String, colorRes: Int): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            setBackgroundResource(R.drawable.bg_tile)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
        }
        val dot = TextView(this).apply {
            text = mark
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, colorRes))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(22f), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val body = TextView(this).apply {
            text = msg
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setLineSpacing(dp(2f).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(dot)
        row.addView(body)
        return row
    }

    /** 单个策略结果行：状态点 + 策略名/说明 + 右侧指标 */
    private fun makeResultRow(mark: String, colorRes: Int, title: String, note: String, metrics: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            setBackgroundResource(R.drawable.bg_tile)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
        }
        val dot = TextView(this).apply {
            text = mark
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, colorRes))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(24f), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        mid.addView(TextView(this).apply {
            text = title
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setSingleLine(true)
        })
        mid.addView(TextView(this).apply {
            text = note
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setPadding(0, dp(2f), 0, 0)
            setLineSpacing(dp(2f).toFloat(), 1f)
        })
        val right = TextView(this).apply {
            text = metrics
            textSize = 11f
            gravity = Gravity.END
            setTextColor(ContextCompat.getColor(context, colorRes))
            setPadding(dp(8f), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        row.addView(dot)
        row.addView(mid)
        row.addView(right)
        return row
    }

    private fun makeCheckRow(mark: String, colorRes: Int, title: String, detail: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, dp(6f))
        }
        val dot = TextView(this).apply {
            text = mark
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, colorRes))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(22f), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        mid.addView(TextView(this).apply {
            text = title
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        })
        mid.addView(TextView(this).apply {
            text = detail
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        })
        row.addView(dot)
        row.addView(mid)
        return row
    }

    private fun applyRecommended() {
        val p = lastOutcome?.recommended ?: return toast("暂无推荐档案，请先完成检测")
        Prefs.saveInjectProfile(this, p.key)
        LinkBus.log("深度检测：已把推荐档案「${p.label}」设为当前注入档案（重新开始接收后生效）")
        toast("已设为当前注入档案：${p.label}")
    }

    private fun copyReport() {
        val text = lastOutcome?.report.orEmpty()
        if (text.isBlank()) return toast("暂无报告，请先开始检测")
        try {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("gpslink-deep-test", text))
            toast("完整检测报告已复制到剪贴板")
        } catch (t: Throwable) {
            toast("复制失败：${t.message}")
        }
    }

    private fun shareReport() {
        val text = lastOutcome?.report.orEmpty()
        if (text.isBlank()) return toast("暂无报告，请先开始检测")
        val file = DeviceDiagnostics.export(this, text)
        if (file == null) {
            copyReport()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "GNSS Link 本机导航能力检测报告")
                putExtra(Intent.EXTRA_TEXT, text.take(3000))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "导出 / 分享检测报告"))
        } catch (t: Throwable) {
            copyReport()
            toast("分享失败，已复制到剪贴板")
        }
    }
}
