package top.wxip.gpslink.ui

import android.animation.Animator
import android.os.Build
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import java.util.WeakHashMap

/**
 * 全局交互动效工具：统一按压回弹、页面切换、卡片入场、展开收起与状态脉冲。
 *
 * 设计基准来自 Material Motion（FastOutSlowIn 0.4/0/0.2/1、进入 225ms、退出 195ms、
 * 按压反馈约 90ms、展开 220ms/收起 180ms），全部用 ViewPropertyAnimator / ValueAnimator
 * 实现，minSdk 19 可用，不依赖 API 21+ 的 Ripple / StateListAnimator。
 */
object UiFx {

    private val DECEL = DecelerateInterpolator(1.8f)
    private val bound = WeakHashMap<View, Boolean>()

    private fun dp(v: View, value: Float): Float = value * v.resources.displayMetrics.density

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

    /** 单独给可点击的卡片 / 行容器（LinearLayout 等）挂按压反馈 */
    fun attachPress(v: View) {
        if (bound.containsKey(v)) return
        bound[v] = true
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    view.animate()
                        .scaleX(0.96f).scaleY(0.96f)
                        .setDuration(90L)
                        .setInterpolator(DECEL)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().cancel()
                    view.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(170L)
                        .setInterpolator(DECEL)
                        .start()
                }
            }
            false
        }
    }

    /**
     * 页面切换入场：整页淡入 + 上移，竖屏下再让内容卡片按 30ms 步进依次入场。
     * 只做 alpha / translationY，全部走 GPU 合成属性，低端车机也不掉帧。
     */
    fun animatePageIn(page: View) {
        page.animate().cancel()
        page.alpha = 0f
        page.translationY = dp(page, 10f)
        page.animate().alpha(1f).translationY(0f).setDuration(220L).setInterpolator(DECEL).start()
        val wrapper = page as? ViewGroup ?: return
        val root = if (wrapper.childCount > 0) wrapper.getChildAt(0) else null
        val column = when {
            root is ScrollView -> root.getChildAt(0) as? ViewGroup
            else -> null
        } ?: return
        val count = minOf(column.childCount, 9)
        for (i in 0 until count) {
            val child = column.getChildAt(i)
            child.animate().cancel()
            child.alpha = 0f
            child.translationY = dp(page, 14f)
            child.animate()
                .alpha(1f).translationY(0f)
                .setStartDelay(24L * i)
                .setDuration(200L)
                .setInterpolator(DECEL)
                .start()
        }
    }

    /** 新出现的卡片 / 区域：轻微放大淡入 */
    fun popIn(v: View) {
        v.animate().cancel()
        v.alpha = 0f
        v.scaleX = 0.96f
        v.scaleY = 0.96f
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).setInterpolator(DECEL).start()
    }

    /** 状态变化脉冲：先轻缩再弹回，用于徽标/步骤圆点/参数瓦片的数值变化提示 */
    fun pulse(v: View) {
        v.animate().cancel()
        v.animate()
            .scaleX(0.90f).scaleY(0.90f).setDuration(70L)
            .withEndAction {
                v.animate().scaleX(1f).scaleY(1f).setDuration(180L).setInterpolator(DECEL).start()
            }
            .start()
    }

    /** 底部导航选中反馈：图标/整项轻弹一下 */
    fun bounce(v: View) {
        v.animate().cancel()
        v.animate()
            .scaleX(1.07f).scaleY(1.07f).setDuration(90L)
            .withEndAction {
                v.animate().scaleX(1f).scaleY(1f).setDuration(200L).setInterpolator(DECEL).start()
            }
            .start()
    }

    /**
     * 展开 / 收起动画（用于赞赏码面板等）：高度从 0 动画到内容高度再恢复 wrap_content。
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
                anim.duration = 220L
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
            anim.duration = 180L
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
