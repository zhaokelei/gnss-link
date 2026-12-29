package top.wxip.gpslink.ui

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import top.wxip.gpslink.MainActivity
import top.wxip.gpslink.core.LinkStatus
import top.wxip.gpslink.core.Role

/**
 * 后台保活用的悬浮状态卡：折叠是一枚小胶囊，点「详情」向下展开成多行信息卡。
 *
 * 折叠态只占一枚胶囊（状态点 + 状态文案 + 帧率），不挡导航；
 * 展开态在下方挂一张约 220dp 宽的详情卡，给出坐标 / 运动 / 数据 / 链路四行。
 * 只要「开关打开 + 服务在跑 + 有悬浮窗权限」就显示：App 在前台（任意页签）和后台都保留悬浮窗，
 * 用户切到卫星 / 设置 / 关于等页面时也能随时看到运行状态。
 *
 * 交互：整张卡任意非按钮区域都能拖动；点胶囊主体回到应用；点「详情/收起」切换展开。
 *
 * 用 applicationContext 创建视图并挂到 WindowManager，和 Activity 生命周期解耦 ——
 * 界面被系统销毁时悬浮窗仍应继续存在，否则就失去了保活意义。
 * 全部外观用代码自绘（GradientDrawable + TextView），不引任何资源，兼容 API 19。
 */
object OverlayHud {

    private const val TAG = "OverlayHud"

    private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

    private const val PANEL_WIDTH_DP = 220f
    private const val TOGGLE_COLLAPSED = "详情 ▾"
    private const val TOGGLE_EXPANDED = "收起 ▴"
    private const val HINT_TEXT = "点胶囊回到应用 · 任意处可拖动"
    private const val DASH = "—"

    // 配色全部走 Color 常量，不引资源（getColor 要 API 23，这里 minSdk 19）
    private val CARD_BG = Color.argb(232, 24, 14, 44)
    private val STROKE = Color.argb(31, 255, 255, 255)
    private val DIVIDER = Color.argb(24, 255, 255, 255)
    private val TXT_SECONDARY = Color.parseColor("#BCB4D8")
    private val TXT_HINT = Color.argb(150, 188, 180, 216)
    private val DOT_ONLINE = Color.parseColor("#2ED47A")
    private val DOT_WARN = Color.parseColor("#F5A524")
    private val DOT_STOP = Color.parseColor("#8A94A8")
    private val DOT_INJECT = Color.parseColor("#A87BFF")

    private var manager: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var hud: Hud? = null

    /** 展开态记在模块里，hide 之后再 show 从折叠态开始 */
    private var expanded = false

    /** 最近一次运行状态：视图还没建好时先存着，show 之后补渲染一次 */
    private var lastStatus: LinkStatus? = null

    fun canDraw(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        // Android 6.0 已知问题：系统设置页已允许悬浮窗，但 Settings.canDrawOverlays() 可能仍返回 false；
        // 此时再用 AppOps 查一次 OPSTR_SYSTEM_ALERT_WINDOW 作为兜底，避免安卓 6 车机永远显示不出悬浮窗。
        val bySettings = try {
            Settings.canDrawOverlays(ctx)
        } catch (t: Throwable) {
            Log.w(TAG, "canDrawOverlays failed", t)
            false
        }
        if (bySettings) return true
        return try {
            val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ops.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, Process.myUid(), ctx.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(
                    AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, Process.myUid(), ctx.packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (t: Throwable) {
            Log.w(TAG, "overlay appops check failed", t)
            false
        }
    }

    fun isShowing(): Boolean = hud != null

    fun show(ctx: Context) {
        if (hud != null) return
        if (!canDraw(ctx)) {
            Log.i(TAG, "skip show: no overlay permission")
            return
        }
        val app = ctx.applicationContext
        try {
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val h = buildHud(app)
            val lp = WindowManager.LayoutParams(
                WRAP,
                WRAP,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                // 不抢焦点，车机导航照常操作；保留触摸用于拖动与点击
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(app, 14f)
                y = dp(app, 70f)
            }
            // 展开/收起、状态文案变长都会改变窗口尺寸：等布局落定后再夹回屏内，
            // 否则 END 对齐下窗口向左/向下生长时可能探出屏幕，且此时 v.width 还是旧值
            h.root.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob ->
                if (r - l != or - ol || b - t != ob - ot) {
                    v.post { keepInsideScreen(v) }
                }
            }
            attachTouch(h, wm, lp)
            wm.addView(h.root, lp)
            manager = wm
            params = lp
            hud = h
            expanded = false
            h.panel.visibility = View.GONE
            h.toggle.text = TOGGLE_COLLAPSED
            render(h, lastStatus ?: LinkStatus())
            Log.i(TAG, "overlay shown")
        } catch (t: Throwable) {
            // 部分车机禁用了悬浮叠加层，失败不能影响主流程
            Log.w(TAG, "addView failed", t)
            hud = null
            manager = null
            params = null
            expanded = false
        }
    }

    fun hide() {
        val h = hud ?: return
        try {
            manager?.removeView(h.root)
            Log.i(TAG, "overlay hidden")
        } catch (t: Throwable) {
            Log.w(TAG, "removeView failed", t)
        } finally {
            // 视图、WindowManager、LayoutParams 全部断开，不持有已移除窗口的引用
            hud = null
            manager = null
            params = null
            expanded = false
        }
    }

    fun update(status: LinkStatus) {
        lastStatus = status
        val h = hud ?: return
        try {
            render(h, status)
            keepInsideScreen(h.root)
        } catch (t: Throwable) {
            Log.w(TAG, "update failed", t)
        }
    }

    /** 横竖屏切换后窗口可能停在可视区外，顺手把它拉回来 */
    private fun keepInsideScreen(v: View) {
        val lp = params ?: return
        val wm = manager ?: return
        if (v.width == 0 || v.height == 0) return
        val dm = v.resources.displayMetrics
        val maxX = (dm.widthPixels - v.width - dp(v.context, 4f)).coerceAtLeast(0)
        val maxY = (dm.heightPixels - v.height - dp(v.context, 4f)).coerceAtLeast(0)
        val nx = lp.x.coerceIn(0, maxX)
        val ny = lp.y.coerceIn(0, maxY)
        if (nx != lp.x || ny != lp.y) {
            lp.x = nx
            lp.y = ny
            try {
                wm.updateViewLayout(v, lp)
            } catch (t: Throwable) {
                Log.w(TAG, "keepInside failed", t)
            }
        }
    }

    /**
     * 触摸统一挂在 root 上，子视图（胶囊、文案、详情行）都不可点击。
     *
     * 这样整张卡任意位置都能拖，也不用给每个子视图单独挂监听；
     * 抬手时按落指坐标判断点中了「详情/收起」还是胶囊主体。
     * 位移超过系统触摸阈值才算拖，否则算点击 —— 悬浮窗停在屏幕边缘时很容易误触，
     * 这个阈值能避免想拖却打开了应用或误切展开。
     */
    private fun attachTouch(
        h: Hud,
        wm: WindowManager,
        lp: WindowManager.LayoutParams
    ) {
        val app = h.root.context
        val slop = ViewConfiguration.get(app).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        // 落指位置记在 root 本地坐标，抬手时拿它做命中判断
        var downLocalX = 0f
        var downLocalY = 0f
        var originX = 0
        var originY = 0
        var dragging = false
        var multi = false

        h.root.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    downLocalX = e.x
                    downLocalY = e.y
                    originX = lp.x
                    originY = lp.y
                    dragging = false
                    multi = false
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // 第二根手指落下就作废整次手势，避免抬手时误触发点击
                    multi = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!multi && e.pointerCount == 1) {
                        val dx = e.rawX - downRawX
                        val dy = e.rawY - downRawY
                        if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                        if (dragging) {
                            // gravity 是 TOP|END，x 表示距右边缘的距离，所以向右拖是减法
                            val dm = h.root.resources.displayMetrics
                            val maxX = (dm.widthPixels - h.root.width - dp(app, 4f)).coerceAtLeast(0)
                            val maxY = (dm.heightPixels - h.root.height - dp(app, 4f)).coerceAtLeast(0)
                            lp.x = (originX - dx.toInt()).coerceIn(0, maxX)
                            lp.y = (originY + dy.toInt()).coerceIn(0, maxY)
                            try {
                                wm.updateViewLayout(h.root, lp)
                            } catch (t: Throwable) {
                                Log.w(TAG, "drag failed", t)
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging && !multi) onTap(h, downLocalX, downLocalY)
                    dragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    multi = false
                    true
                }
                else -> true
            }
        }
    }

    /** 没拖动才算点击：先判关闭 / 详情按钮，再判胶囊主体；详情面板空白区域不响应点击，避免误触跳转 */
    private fun onTap(h: Hud, x: Float, y: Float) {
        when {
            isHit(h.root, h.close, x, y) -> hide()
            isHit(h.root, h.toggle, x, y) -> toggleExpanded()
            isHit(h.root, h.openBtn, x, y) -> openApp(h.root.context)
            isHit(h.root, h.collapseBtn, x, y) -> toggleExpanded()
            isHit(h.root, h.capsule, x, y) -> openApp(h.root.context)
            else -> Unit
        }
    }

    /**
     * 命中测试：把目标视图的矩形换算到 root 坐标系再比对。
     *
     * 注意 Rect 必须先由 getDrawingRect 填成目标自身的绘制区域（0,0,w,h）——
     * 直接 new Rect() 是空矩形，换算后宽高仍然是 0，contains() 永远返回 false，
     * 表现就是「点详情没反应」。
     */
    private fun isHit(rootView: ViewGroup, target: View, x: Float, y: Float): Boolean {
        if (target.visibility != View.VISIBLE) return false
        return try {
            val r = Rect()
            target.getDrawingRect(r)
            rootView.offsetDescendantRectToMyCoords(target, r)
            r.contains(x.toInt(), y.toInt())
        } catch (t: Throwable) {
            false
        }
    }

    private fun toggleExpanded() {
        val h = hud ?: return
        expanded = !expanded
        try {
            val ctx = h.root.context
            if (expanded) {
                h.panel.visibility = View.VISIBLE
                h.panel.alpha = 0f
                h.panel.translationY = -dp(ctx, 6f).toFloat()
                h.panel.animate().alpha(1f).translationY(0f).setDuration(180L).start()
                h.toggle.text = TOGGLE_EXPANDED
            } else {
                h.toggle.text = TOGGLE_COLLAPSED
                h.panel.animate().alpha(0f).translationY(-dp(ctx, 6f).toFloat()).setDuration(140L)
                    .withEndAction {
                        h.panel.visibility = View.GONE
                        h.panel.alpha = 1f
                        h.panel.translationY = 0f
                    }.start()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "toggle failed", t)
        }
        // 尺寸变化由 show 里挂的 OnLayoutChangeListener 兜底，布局完成后会 keepInsideScreen
    }

    private fun openApp(app: Context) {
        try {
            app.startActivity(
                Intent(app, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "open activity failed", t)
        }
    }

    /** 悬浮卡片持有的全部视图引用，hide 时整体置空即可断干净 */
    private class Hud(
        val root: LinearLayout,
        val capsule: LinearLayout,
        val dotBg: GradientDrawable,
        val pill: TextView,
        val toggle: TextView,
        val close: TextView,
        val panel: LinearLayout,
        val openBtn: TextView,
        val collapseBtn: TextView,
        val coordVal: TextView,
        val motionVal: TextView,
        val dataVal: TextView,
        val peerVal: TextView,
        val tailVal: TextView,
        val statVal: TextView
    )

    private fun buildHud(ctx: Context): Hud {
        // ---- 折叠胶囊：状态圆点 + 状态文案 + 详情/收起 ----
        val dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(DOT_STOP)
        }
        val dot = View(ctx).apply {
            setBackground(dotBg)
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 8f), dp(ctx, 8f)).apply {
                rightMargin = dp(ctx, 8f)
            }
        }
        val pill = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            if (Build.VERSION.SDK_INT >= 21) ellipsize = TextUtils.TruncateAt.END
            // 固定点名字可能很长：限宽省略，同时保证胶囊最宽约 211dp，不超过下方 220dp 的详情卡，
            // 这样展开后胶囊不会被详情卡反超宽度而左右乱跳
            maxWidth = dp(ctx, 126f)
            gravity = Gravity.CENTER_VERTICAL
            text = "已停止"
        }
        val toggle = TextView(ctx).apply {
            setTextColor(TXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            includeFontPadding = false
            maxLines = 1
            gravity = Gravity.CENTER
            // 内边距同时充当点击热区，在胶囊高度内尽量好点
            setPadding(dp(ctx, 8f), dp(ctx, 5f), dp(ctx, 8f), dp(ctx, 5f))
            text = TOGGLE_COLLAPSED
        }
        // 关闭按钮：直接收起悬浮窗（回到应用后可再从保活开关唤出）
        val close = TextView(ctx).apply {
            setTextColor(TXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 7f), dp(ctx, 4f), dp(ctx, 7f), dp(ctx, 4f))
            text = "×"
        }
        val capsule = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 12f), dp(ctx, 8f), dp(ctx, 4f), dp(ctx, 8f))
            setBackground(cardBackground(ctx, 99f))
            addView(dot)
            addView(pill, LinearLayout.LayoutParams(WRAP, WRAP))
            addView(toggle, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(ctx, 4f) })
            addView(close, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(ctx, 2f) })
        }

        // ---- 展开详情卡：4 行信息 + 底部提示 ----
        val coordVal = valueView(ctx)
        val motionVal = valueView(ctx)
        val dataVal = valueView(ctx)
        val peerVal = valueView(ctx)
        // 链路行拆成两段：对端可能很长（IP），让它可省略；RTT / 丢包贴右固定，永远完整可见
        val tailVal = valueView(ctx).apply { text = "" }
        val statVal = valueView(ctx).apply { text = "" }

        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 10f), dp(ctx, 4f), dp(ctx, 10f), dp(ctx, 6f))
            setBackground(cardBackground(ctx, 16f))
            visibility = View.GONE
        }
        addRow(ctx, panel, "坐标", coordVal, null)
        addDivider(ctx, panel)
        addRow(ctx, panel, "运动", motionVal, null)
        addDivider(ctx, panel)
        addRow(ctx, panel, "数据", dataVal, null)
        addDivider(ctx, panel)
        addRow(ctx, panel, "链路", peerVal, tailVal)
        addDivider(ctx, panel)
        addRow(ctx, panel, "统计", statVal, null)
        panel.addView(hintView(ctx), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(ctx, 6f) })

        // 底部操作按钮：和竞品一样给出「打开应用」「收起」两个明确按钮，不用记点哪里
        val openBtn = actionButton(ctx, "打开应用", Color.parseColor("#A87BFF"))
        val collapseBtn = actionButton(ctx, "收起", Color.WHITE)
        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(ctx, 8f), 0, dp(ctx, 2f))
        }
        actionRow.addView(openBtn, LinearLayout.LayoutParams(0, dp(ctx, 32f), 1f).apply { rightMargin = dp(ctx, 6f) })
        actionRow.addView(collapseBtn, LinearLayout.LayoutParams(0, dp(ctx, 32f), 1f))
        panel.addView(actionRow, LinearLayout.LayoutParams(MATCH, WRAP))

        // 根容器：竖向排布，胶囊和详情卡都贴右 —— 窗口 gravity 是 TOP|END，右缘才是锚点
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(capsule, LinearLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.END })
        root.addView(panel, LinearLayout.LayoutParams(dp(ctx, PANEL_WIDTH_DP), WRAP).apply {
            gravity = Gravity.END
            topMargin = dp(ctx, 6f)
        })

        return Hud(
            root, capsule, dotBg, pill, toggle, close, panel,
            openBtn, collapseBtn, coordVal, motionVal, dataVal, peerVal, tailVal, statVal
        )
    }

    /** 详情卡底部的胶囊按钮（打开应用 / 收起） */
    private fun actionButton(ctx: Context, label: String, color: Int): TextView = TextView(ctx).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
        maxLines = 1
        gravity = Gravity.CENTER
        text = label
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 99f).toFloat()
            setColor(Color.argb(36, 255, 255, 255))
            setStroke(dp(ctx, 1f).coerceAtLeast(1), STROKE)
        }
    }

    /** 圆角深色卡底：底色 + 1dp 白色 12% 描边；胶囊传 99dp 成整圆，详情卡传 16dp */
    private fun cardBackground(ctx: Context, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(ctx, radiusDp).toFloat()
        setColor(CARD_BG)
        setStroke(dp(ctx, 1f).coerceAtLeast(1), STROKE)
    }

    /** 详情行 = 左侧次要标签 + 右侧等宽数值；标签都是两个汉字，wrap_content 天然对齐成一列 */
    private fun labelView(ctx: Context, label: String): TextView = TextView(ctx).apply {
        setTextColor(TXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        includeFontPadding = false
        maxLines = 1
        gravity = Gravity.CENTER_VERTICAL
        text = label
    }

    private fun valueView(ctx: Context): TextView = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.MONOSPACE
        includeFontPadding = false
        maxLines = 1
        if (Build.VERSION.SDK_INT >= 21) ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        text = DASH
    }

    private fun hintView(ctx: Context): TextView = TextView(ctx).apply {
        setTextColor(TXT_HINT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        includeFontPadding = false
        maxLines = 1
        if (Build.VERSION.SDK_INT >= 21) ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_HORIZONTAL
        text = HINT_TEXT
    }

    /**
     * 往详情卡里加一行。
     * second 为 null 时 first 占满数值列；不为 null 时 first 吃剩余空间可省略，second 贴右定宽。
     */
    private fun addRow(ctx: Context, parent: LinearLayout, label: String, first: TextView, second: TextView?) {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(ctx, 5f), 0, dp(ctx, 5f))
        }
        row.addView(labelView(ctx, label), LinearLayout.LayoutParams(WRAP, WRAP).apply { rightMargin = dp(ctx, 6f) })
        row.addView(first, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
            if (second != null) rightMargin = dp(ctx, 4f)
        })
        if (second != null) row.addView(second, LinearLayout.LayoutParams(WRAP, WRAP))
        parent.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    /** 行间发丝分隔线，1px 级别，只做结构提示不抢戏 */
    private fun addDivider(ctx: Context, parent: LinearLayout) {
        val line = View(ctx).apply { setBackgroundColor(DIVIDER) }
        parent.addView(line, LinearLayout.LayoutParams(MATCH, dp(ctx, 0.5f).coerceAtLeast(1)))
    }

    private fun render(h: Hud, s: LinkStatus) {
        h.pill.text = capsuleText(s)
        // 停止后文字降为次级色，和灰色状态点一起表达「不在工作」
        h.pill.setTextColor(if (s.running) Color.WHITE else TXT_SECONDARY)
        h.dotBg.setColor(dotColor(s))
        h.coordVal.text = coordText(s)
        h.motionVal.text = motionText(s)
        h.dataVal.text = dataText(s)
        h.peerVal.text = peerText(s)
        h.tailVal.text = linkTailText(s)
        h.statVal.text = statText(s)
    }

    /** 统计行：接收端看注入次数、发送端看发送包数；卫星给出 参与解算/可见 */
    private fun statText(s: LinkStatus): String {
        val frames = if (s.role == Role.RECEIVER) "注入 " + s.fixCount + " 次" else "发送 " + s.txCount + " 包"
        val sat = if (s.satTotal > 0) "卫星 " + s.satUsed + "/" + s.satTotal else "卫星 " + DASH
        return frames + " · " + sat
    }

    /** 固定点注入生效：链路还在，但发送端来的定位不再处理 */
    private fun injecting(s: LinkStatus): Boolean = s.fixedName.isNotBlank() && s.fixedOverride

    /** 折叠胶囊里的一句话：状态 + 关键数值，顺序按「越异常越靠前」排 */
    private fun capsuleText(s: LinkStatus): String = when {
        !s.running -> "已停止"
        injecting(s) -> "注入中 · " + s.fixedName.trim()
        s.bridging -> "断链保持"
        s.role == Role.RECEIVER && !s.online -> "等待发送端"
        s.rateHz > 0f -> (if (s.role == Role.SENDER) "发送中" else "接收中") +
            " · " + String.format(Locale.US, "%.1f Hz", s.rateHz)
        s.role == Role.SENDER -> "发送中"
        else -> "接收中"
    }

    /** 状态点配色：在线绿 / 等待与桥接黄 / 停止灰 / 固定点注入蓝 */
    private fun dotColor(s: LinkStatus): Int = when {
        !s.running -> DOT_STOP
        injecting(s) -> DOT_INJECT
        s.bridging -> DOT_WARN
        s.role == Role.RECEIVER && !s.online -> DOT_WARN
        s.online -> DOT_ONLINE
        else -> DOT_WARN
    }

    /** 坐标：5 位小数约 1 米精度；0,0 是「还没有定位」的哨兵值，直接给破折号 */
    private fun coordText(s: LinkStatus): String {
        val lat = s.lat
        val lon = s.lon
        if (!finite(lat) || !finite(lon)) return DASH
        if (lat == 0.0 && lon == 0.0) return DASH
        return String.format(Locale.US, "%.5f, %.5f", lat, lon)
    }

    /** 运动：0.5 m/s 以下算静止（GPS 低速噪声不值得显示成 1.3 km/h）；航向未知时不显示角度 */
    private fun motionText(s: LinkStatus): String {
        val speed = s.speed
        if (!finite(speed) || speed < 0.5f) return "静止"
        val kmh = String.format(Locale.US, "%.1f km/h", speed * 3.6f)
        val bearing = s.bearing
        if (!finite(bearing) || bearing < 0f) return kmh
        // 归一到 0..359，359.7° 四舍五入后不能变成 360°
        val deg = Math.round(bearing.toDouble()) % 360
        return kmh + " · 航向 " + deg + "°"
    }

    /** 数据：精度 · 帧龄 · 帧率；精度和帧龄缺失时各自显示破折号，不整行消失 */
    private fun dataText(s: LinkStatus): String {
        val acc = s.accuracy
        val accPart = if (!finite(acc) || acc <= 0f) DASH else String.format(Locale.US, "±%.0f m", acc)
        val agePart = if (s.fixAgeMs < 0L) "帧龄 " + DASH else String.format(Locale.US, "帧龄 %.1f s", s.fixAgeMs / 1000.0)
        val hzPart = String.format(Locale.US, "%.1f Hz", if (finite(s.rateHz)) s.rateHz else 0f)
        return accPart + " · " + agePart + " · " + hzPart
    }

    /** 链路左半段：对端标识；没握手成功时按角色给一句人话，而不是留空 */
    private fun peerText(s: LinkStatus): String {
        val peer = s.peer.trim()
        if (peer.isNotEmpty()) return peer
        return if (s.role == Role.SENDER && s.running) "等待接收端" else "未连接"
    }

    /** 链路右半段：RTT（未知为 -1 时不占位）+ 丢包率，永远贴右完整显示 */
    private fun linkTailText(s: LinkStatus): String {
        val loss = if (finite(s.lossPercent) && s.lossPercent > 0f) s.lossPercent else 0f
        val lossPart = String.format(Locale.US, "丢包 %.0f%%", loss)
        return if (s.rttMs >= 0L) "RTT " + s.rttMs + " ms · " + lossPart else lossPart
    }

    private fun finite(v: Double): Boolean = !v.isNaN() && !v.isInfinite()

    private fun finite(v: Float): Boolean = !v.isNaN() && !v.isInfinite()

    private fun dp(ctx: Context, value: Float): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
