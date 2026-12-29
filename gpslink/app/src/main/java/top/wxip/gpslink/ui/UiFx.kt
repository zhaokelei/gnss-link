package top.wxip.gpslink.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.os.Build
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import java.util.WeakHashMap

/**
 * 全局交互动效工具：按压回弹（带过冲）、切页错峰入场、徽章闪入、展开收起与状态脉冲。
 *
 * 动效参数吸收自交互原型《GNSS Link 可点击交互原型 / UiFx 动效参数表》：
 *  - 时长、几何、插值器统一收在 [UiFxSpec]，便于对照与调参；
 *  - 所有时长经 [duration] 读取系统「动画程序时长缩放」：用户关闭动画时直接落终态；
 *  - 主曲线 MOTION（cubic-bezier(.2,.8,.2,1)）在 API 21+ 用 PathInterpolator，
 *    Android 4.4 自动回退为 DecelerateInterpolator，保证 minSdk 19 兼容（隔离在 [Motion21]）。
 */
object UiFx {

    /** 动效参数表（与原型参数表对齐） */
    object UiFxSpec {
        const val PRESS_IN = 90L
        const val PRESS_OUT = 180L
        const val PAGE_CARD = 460L
        const val PAGE_STAGGER = 52L
        const val PAGE_IN = 200L
        const val FLASH = 340L
        const val EXPAND = 220L
        const val COLLAPSE = 180L
        const val PULSE_IN = 70L
        const val PULSE_OUT = 180L
        const val SCALE_PRESSED = 0.95f
        const val SCALE_CARD_FROM = 0.985f
        const val SCALE_BADGE_FROM = 0.86f
        const val TRANSLATE_CARD_DP = 16f
        const val TRANSLATE_PAGE_DP = 8f
    }

    /** 主曲线：API 21+ 的真实 PathInterpolator，低版本用减速曲线近似 */
    val MOTION: Interpolator =
        if (Build.VERSION.SDK_INT >= 21) Motion21.create() else DecelerateInterpolator(1.6f)

    private val OVERSHOOT = OvershootInterpolator(0.9f)
    private val DECEL = DecelerateInterpolator(1.8f)
    private val bound = WeakHashMap<View, Boolean>()

    /** API 21 才有的 PathInterpolator 单独隔离：Android 4.4 上不会执行也不会解析这个对象 */
    @android.annotation.TargetApi(21)
    private object Motion21 {
        fun create(): Interpolator = android.view.animation.PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
    }

    /** 尊重系统「动画程序时长缩放」；为 0 时返回 0，调用方动画瞬时到终态 */
    fun duration(v: View, baseMs: Long): Long {
        return try {
            val scale = Settings.Global.getFloat(
                v.context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
            if (scale <= 0f) 0L else (baseMs * scale).toLong()
        } catch (_: Throwable) {
            baseMs
        }
    }

    private fun dp(v: View, value: Float): Float = value * v.resources.displayMetrics.density

    /** 统一取消一批视图上的属性动画（切页、重排前调用） */
    fun cancelAll(vararg views: View) {
        for (v in views) {
            try {
                v.animate().cancel()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Android 4.4（API 19）框架缺陷规避：TextUtils.ellipsize 在单行可用宽度小于省略号宽度时
     * 会写越界内部 char 数组（ArrayIndexOutOfBoundsException），导致布局初次测量/横屏启动直接闪退。
     * 这里在 API < 21 时统一清掉 ellipsize，仅保留 singleLine / maxLines（超长时边界裁剪），
     * 不影响原文内容与复制功能；Android 5.0 及以上保持原生省略号效果不变。
     */
    fun protectKitKatFromEllipsize(root: View?) {
        if (root == null || Build.VERSION.SDK_INT >= 21) return
        if (root is TextView && root.ellipsize != null) {
            root.ellipsize = null
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) protectKitKatFromEllipsize(root.getChildAt(i))
        }
    }

    /**
     * 给整棵视图树里的按钮与可点击文本挂上「按下缩小回弹」反馈。
     * OnTouchListener 返回 false，不拦截原有点击逻辑；只改 scale 不动 alpha，
     * 避免覆盖代码里设置的禁用透明度。
     */
    fun bindPressFeedback(root: View) {
        when {
            root is Button -> attachPress(root)
            root is TextView && root !is EditText && root.isClickable -> attachPress(root)
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) bindPressFeedback(root.getChildAt(i))
        }
    }

    /**
     * 单独给可点击的卡片 / 行容器（LinearLayout 等）挂按压反馈。
     * 按下 90ms 收到 0.95；抬起 180ms 用 OvershootInterpolator 回弹（从 0.95 回到 1 中途轻微过冲）。
     */
    fun attachPress(v: View) {
        if (bound.containsKey(v)) return
        bound[v] = true
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    view.animate()
                        .scaleX(UiFxSpec.SCALE_PRESSED).scaleY(UiFxSpec.SCALE_PRESSED)
                        .setDuration(duration(view, UiFxSpec.PRESS_IN))
                        .setInterpolator(MOTION)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().cancel()
                    view.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(duration(view, UiFxSpec.PRESS_OUT))
                        .setInterpolator(OVERSHOOT)
                        .start()
                }
            }
            false
        }
    }

    /**
     * 页面切换入场：整页淡入上移 + 当前页内容卡片依次错峰入场（单卡 460ms、步进 52ms、
     * alpha 0→1 / translationY 16dp→0 / scale 0.985→1）。横屏双列时两列卡片同时依次错峰。
     */
    fun animatePageIn(page: View) {
        cancelAll(page)
        page.alpha = 0f
        page.translationY = dp(page, UiFxSpec.TRANSLATE_PAGE_DP)
        page.animate()
            .alpha(1f).translationY(0f)
            .setDuration(duration(page, UiFxSpec.PAGE_IN))
            .setInterpolator(MOTION)
            .start()
        val wrapper = page as? ViewGroup ?: return
        val root = if (wrapper.childCount > 0) wrapper.getChildAt(0) else null
        // 竖屏：根 ScrollView → 内容列；横屏：根水平 LinearLayout → 若干 ScrollView → 各列
        val columns = ArrayList<ViewGroup>()
        if (root is ScrollView) {
            (root.getChildAt(0) as? ViewGroup)?.let { columns.add(it) }
        } else if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val sv = root.getChildAt(i) as? ScrollView ?: continue
                (sv.getChildAt(0) as? ViewGroup)?.let { columns.add(it) }
            }
        }
        var order = 0
        val cardDur = duration(page, UiFxSpec.PAGE_CARD)
        val step = duration(page, UiFxSpec.PAGE_STAGGER)
        val trans = dp(page, UiFxSpec.TRANSLATE_CARD_DP)
        for (col in columns) {
            val count = minOf(col.childCount, 9)
            for (i in 0 until count) {
                val child = col.getChildAt(i)
                child.animate().cancel()
                child.alpha = 0f
                child.translationY = trans
                child.scaleX = UiFxSpec.SCALE_CARD_FROM
                child.scaleY = UiFxSpec.SCALE_CARD_FROM
                child.animate()
                    .alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                    .setStartDelay(order * step)
                    .setDuration(cardDur)
                    .setInterpolator(MOTION)
                    .start()
                order++
            }
        }
    }

    /** 新出现的卡片 / 区域：轻微放大淡入 */
    fun popIn(v: View) {
        cancelAll(v)
        v.alpha = 0f
        v.scaleX = 0.96f
        v.scaleY = 0.96f
        v.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(duration(v, 220L))
            .setInterpolator(MOTION)
            .start()
    }

    /** 状态变化脉冲：先轻缩再弹回，用于徽标/步骤圆点/参数瓦片的数值变化提示 */
    fun pulse(v: View) {
        cancelAll(v)
        v.animate()
            .scaleX(0.90f).scaleY(0.90f)
            .setDuration(duration(v, UiFxSpec.PULSE_IN))
            .setInterpolator(DECEL)
            .withEndAction {
                v.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(duration(v, UiFxSpec.PULSE_OUT))
                    .setInterpolator(OVERSHOOT)
                    .start()
            }
            .start()
    }

    /** 徽章闪入：状态徽章 / 对端在线文字切换时轻缩淡入（scale 0.86→1、alpha 0.3→1，340ms） */
    fun flashBadge(v: View) {
        cancelAll(v)
        v.alpha = 0.3f
        v.scaleX = UiFxSpec.SCALE_BADGE_FROM
        v.scaleY = UiFxSpec.SCALE_BADGE_FROM
        v.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(duration(v, UiFxSpec.FLASH))
            .setInterpolator(OVERSHOOT)
            .start()
    }

    /** 底部导航选中反馈：图标/整项轻弹一下 */
    fun bounce(v: View) {
        cancelAll(v)
        v.animate()
            .scaleX(1.07f).scaleY(1.07f)
            .setDuration(duration(v, 90L))
            .withEndAction {
                v.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(duration(v, 200L))
                    .setInterpolator(OVERSHOOT)
                    .start()
            }
            .start()
    }

    /**
     * 展开 / 收起动画（用于步骤卡、二维码、折叠卡片等）：高度从 0 动画到内容高度再恢复 wrap_content。
     * 展开时立刻置 VISIBLE，保证无障碍与测试能立即看到状态；收起结束后才置 GONE。
     */
    fun expand(panel: View, show: Boolean) {
        if (show) {
            if (panel.visibility == View.VISIBLE && panel.layoutParams?.height == ViewGroup.LayoutParams.WRAP_CONTENT) return
            panel.visibility = View.VISIBLE
            panel.alpha = 0f
            panel.post {
                val target = panel.height
                if (target <= 0) {
                    panel.alpha = 1f
                    return@post
                }
                panel.layoutParams.height = 0
                panel.requestLayout()
                val anim = ValueAnimator.ofInt(0, target)
                anim.duration = duration(panel, UiFxSpec.EXPAND)
                anim.interpolator = DECEL
                anim.addUpdateListener {
                    val h = it.animatedValue as Int
                    panel.layoutParams.height = if (h >= target) ViewGroup.LayoutParams.WRAP_CONTENT else h
                    panel.requestLayout()
                    panel.alpha = (h.toFloat() / target).coerceIn(0f, 1f)
                }
                anim.start()
            }
        } else {
            if (panel.visibility != View.VISIBLE) return
            val start = panel.height
            if (start <= 0) {
                panel.visibility = View.GONE
                panel.alpha = 1f
                return
            }
            val anim = ValueAnimator.ofInt(start, 0)
            anim.duration = duration(panel, UiFxSpec.COLLAPSE)
            anim.interpolator = DECEL
            anim.addUpdateListener {
                val h = it.animatedValue as Int
                panel.layoutParams.height = h
                panel.requestLayout()
                panel.alpha = (h.toFloat() / start).coerceIn(0f, 1f)
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    panel.visibility = View.GONE
                    panel.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    panel.alpha = 1f
                    panel.requestLayout()
                }
            })
            anim.start()
        }
    }
}
