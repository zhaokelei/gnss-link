package top.wxip.gpslink.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import top.wxip.gpslink.R
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 车速半圆仪表：仿车机仪表盘，左侧 0、右侧量程上限，弧线随速度点亮。
 *
 * 全部自绘（Canvas + Paint），不依赖任何 API 21+ 的绘制接口，
 * 因此在 Android 4.4 上也能正常显示；颜色走主题色，深色模式自动适配。
 */
class SpeedGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val d = resources.displayMetrics.density
    private var kmh = 0f
    private var shownKmh = 0f
    private var speedAnim: ValueAnimator? = null

    private val trackColor = ContextCompat.getColor(context, R.color.sky_circle)
    private val accentColor = ContextCompat.getColor(context, R.color.brand)
    private val textColor = ContextCompat.getColor(context, R.color.text_primary)
    private val dimColor = ContextCompat.getColor(context, R.color.text_secondary)

    private val arcRect = RectF()
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 9f * d
        strokeCap = Paint.Cap.ROUND
        color = trackColor
    }
    private val value = Paint(track).apply { color = accentColor }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val unit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = dimColor
        textAlign = Paint.Align.CENTER
    }
    private val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = dimColor
        textAlign = Paint.Align.CENTER
    }

    fun setSpeed(v: Float) {
        val nv = if (v.isNaN() || v.isInfinite()) 0f else v.coerceAtLeast(0f)
        if (nv == kmh) return
        kmh = nv
        // 数值平滑过渡（约 260ms 减速曲线）：数字和弧线一起动，避免 10Hz 刷新时跳字
        speedAnim?.cancel()
        speedAnim = ValueAnimator.ofFloat(shownKmh, nv).apply {
            duration = 260L
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener {
                shownKmh = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else (150f * d).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w / 2f
        // 底部留出文字空间：圆心略低于中线，半径取宽高较小值
        val cy = h * 0.58f
        val r = min(w * 0.40f, h * 0.42f).coerceAtLeast(24f * d)
        arcRect.set(cx - r, cy - r, cx + r, cy + r)

        val startAngle = 160f
        val sweepTotal = 220f
        canvas.drawArc(arcRect, startAngle, sweepTotal, false, track)

        val max = maxOf(60f, if (shownKmh <= 120f) 120f else ((shownKmh / 40f).toInt() + 1) * 40f)
        val ratio = (shownKmh / max).coerceIn(0f, 1f)
        if (ratio > 0.005f) {
            canvas.drawArc(arcRect, startAngle, sweepTotal * ratio, false, value)
        }

        // 中心大数字
        number.textSize = 34f * d
        val numText = String.format(Locale.US, "%.0f", shownKmh)
        canvas.drawText(numText, cx, cy + 8f * d, number)
        // 单位与标题
        unit.textSize = 12f * d
        canvas.drawText("km/h", cx, cy + 26f * d, unit)
        caption.textSize = 12f * d
        canvas.drawText("实时车速", cx, h - 8f * d, caption)
    }
}

/**
 * 真北航向罗盘：外圈刻度 + 指向当前航向的指针 + 中心航向角。
 * bearing < 0 表示暂无航向，中心显示 "--"。
 */
class CompassView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val d = resources.displayMetrics.density
    private var bearing = -1f
    private var shownBearing = -1f
    private var bearingAnim: ValueAnimator? = null

    private val tickColor = ContextCompat.getColor(context, R.color.sky_cross)
    private val accentColor = ContextCompat.getColor(context, R.color.brand)
    private val textColor = ContextCompat.getColor(context, R.color.text_primary)
    private val dimColor = ContextCompat.getColor(context, R.color.text_secondary)

    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
        color = tickColor
    }
    private val needle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * d
        strokeCap = Paint.Cap.ROUND
        color = accentColor
    }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val unit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = dimColor
        textAlign = Paint.Align.CENTER
    }
    private val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = dimColor
        textAlign = Paint.Align.CENTER
    }
    private val north = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun setBearing(v: Float) {
        val nv = if (v.isNaN() || v.isInfinite() || v < 0f) -1f else ((v % 360f) + 360f) % 360f
        if (nv == bearing) return
        val old = bearing
        bearing = nv
        if (nv < 0f || old < 0f) {
            bearingAnim?.cancel()
            shownBearing = nv
            invalidate()
            return
        }
        // 走最短弧：跨 0°/360° 时不绕远路，指针平滑转向
        var delta = nv - old
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        val from = shownBearing
        bearingAnim?.cancel()
        bearingAnim = ValueAnimator.ofFloat(from, from + delta).apply {
            duration = 320L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                shownBearing = (((it.animatedValue as Float) % 360f) + 360f) % 360f
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else (150f * d).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w / 2f
        val cy = h * 0.50f
        val r = min(w * 0.36f, h * 0.34f).coerceAtLeast(22f * d)

        // 外圈与刻度：每 30° 一根，90° 主刻度更长
        canvas.drawCircle(cx, cy, r, tick)
        for (deg in 0 until 360 step 30) {
            val rad = Math.toRadians(deg.toDouble())
            val major = deg % 90 == 0
            val inner = r - (if (major) 8f else 5f) * d
            val sx = cx + (sin(rad) * inner).toFloat()
            val sy = cy - (cos(rad) * inner).toFloat()
            val ex = cx + (sin(rad) * r).toFloat()
            val ey = cy - (cos(rad) * r).toFloat()
            canvas.drawLine(sx, sy, ex, ey, tick)
        }
        // 北向标记：固定在顶部
        north.textSize = 10f * d
        canvas.drawText("N", cx, cy - r - 4f * d, north)

        // 指针：从中心指向当前航向（0° = 北 = 屏幕上方）
        if (shownBearing >= 0f) {
            val rad = Math.toRadians(shownBearing.toDouble())
            val len = r * 0.72f
            val ex = cx + (sin(rad) * len).toFloat()
            val ey = cy - (cos(rad) * len).toFloat()
            canvas.drawLine(cx, cy, ex, ey, needle)
            canvas.drawCircle(cx, cy, 3f * d, needle)
        }

        // 中心度数
        number.textSize = 30f * d
        val degText = if (shownBearing >= 0f) String.format(Locale.US, "%.0f°", shownBearing) else "--"
        canvas.drawText(degText, cx, cy + 8f * d, number)
        unit.textSize = 11f * d
        canvas.drawText("真北", cx, cy + 24f * d, unit)
        caption.textSize = 12f * d
        canvas.drawText("真北航向", cx, h - 8f * d, caption)
    }
}
