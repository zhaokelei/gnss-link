package top.wxip.gpslink.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import top.wxip.gpslink.R
import top.wxip.gpslink.core.Gnss
import top.wxip.gpslink.core.SatInfo
import java.util.Locale

/**
 * 仿 GPS Test 的卫星信号条。
 *
 * 每行：星座标签 · 卫星编号 · C/N0 信号条 · 数值与频段。
 * 用自绘而不是 RecyclerView，是因为行数会随卫星数量剧烈变化（0~40），
 * 自绘不需要复用逻辑，也不会有一堆 View 的测量开销。
 */
class SatelliteBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var sats: List<SatInfo> = emptyList()

    private val d = resources.displayMetrics.density
    private val rowHeight = 21f * d
    private val padTop = 2f * d

    private val tagWidth = 34f * d
    private val prnWidth = 32f * d
    private val rightWidth = 72f * d
    private val barHeight = 8f * d

    /** 正文色从主题取，深色模式下自动变成浅色，否则黑字在深色卡片上看不见 */
    private val textColor = ContextCompat.getColor(context, R.color.text_primary)
    private val dimColor = ContextCompat.getColor(context, R.color.text_tertiary)
    private val barBgColor = ContextCompat.getColor(context, R.color.sky_circle)

    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * d
        color = textColor
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * d
        color = textColor
    }
    private val barBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = barBgColor
    }

    /** drawRoundRect(float×6) 是 API 21 才有的重载，用 RectF 版兜住低版本 */
    private val barRect = RectF()

    fun setSatellites(list: List<SatInfo>) {
        sats = list
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val rows = sats.size.coerceAtLeast(1)
        val h = (padTop * 2 + rows * rowHeight).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (sats.isEmpty()) {
            small.color = dimColor
            drawCenter(canvas, "等待卫星数据…", 0f, padTop + rowHeight / 2f, small)
            return
        }

        val w = width.toFloat()
        val barLeft = tagWidth + prnWidth
        val barRight = (w - rightWidth).coerceAtLeast(barLeft + 40f * d)

        var top = padTop
        for (s in sats) {
            val cy = top + rowHeight / 2f
            val color = Gnss.color(s.constellation)

            small.color = color
            small.isFakeBoldText = true
            drawCenter(canvas, Gnss.short(s.constellation), 0f, cy, small)
            small.isFakeBoldText = false

            text.color = textColor
            drawCenter(canvas, prn(s), tagWidth, cy, text)

            val barTop = cy - barHeight / 2f
            barRect.set(barLeft, barTop, barRight, barTop + barHeight)
            canvas.drawRoundRect(barRect, barHeight / 2f, barHeight / 2f, barBg)
            val ratio = (s.cn0 / 50f).coerceIn(0f, 1f)
            if (ratio > 0f) {
                small.color = color
                barRect.right = barLeft + (barRight - barLeft) * ratio
                canvas.drawRoundRect(barRect, barHeight / 2f, barHeight / 2f, small)
            }

            small.color = if (s.usedInFix) textColor else dimColor
            val label = String.format(Locale.US, "%.0f  %s", s.cn0, Gnss.bandLabel(s.constellation, s.freqHz))
            drawCenter(canvas, label, barRight + 8f * d, cy, small)

            top += rowHeight
        }
    }

    private fun drawCenter(canvas: Canvas, s: String, x: Float, cy: Float, p: Paint) {
        val y = cy - (p.descent() + p.ascent()) / 2f
        canvas.drawText(s, x, y, p)
    }

    private fun prn(s: SatInfo): String =
        String.format(Locale.US, "%s%02d", Gnss.prefix(s.constellation), s.svid)
}
