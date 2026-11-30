package com.bodybattery.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.bodybattery.R
import com.bodybattery.core.GaugePoint
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The gauge over time: a line with a light fill, a grid, and the last value
 * marked.
 *
 * Used twice: small on the main screen for the day, large on the history screen
 * for the chosen range. The drawing is in code, like the battery: it keeps the
 * colours of the level, follows the theme, and needs no library.
 *
 * A run of points is broken where the data is missing for more than [GAP_MS]
 * instead of being drawn straight across: a gap is information, not a slope.
 */
class TrendChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    private var points: List<GaugePoint> = emptyList()
    private var fromMs = 0L
    private var toMs = 0L

    /** Tick labels, prepared with the data: nothing is formatted while drawing. */
    private var tickFrom = ""
    private var tickTo = ""

    /** Draws the scales. Turned off on the small card of the main screen. */
    var showAxis: Boolean = true

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.8f)
    }
    private val labels = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.RIGHT }
    private val tickLabel = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val path = Path()
    private val area = Path()
    private val runX = ArrayList<Float>()
    private val runY = ArrayList<Float>()

    /** Gradient of the fill, rebuilt only when the colour or the height changes. */
    private var gradient: LinearGradient? = null
    private var gradientColor = 0
    private var gradientTop = 0f
    private var gradientBottom = 0f

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dayFormat = SimpleDateFormat("dd/MM", Locale.getDefault())

    /** True when at least two points can be joined. */
    val hasData: Boolean get() = points.size >= 2

    fun setData(points: List<GaugePoint>, fromMs: Long, toMs: Long) {
        this.points = points.sortedBy { it.tMs }
        this.fromMs = fromMs
        this.toMs = toMs
        val spanH = (toMs - fromMs) / 3_600_000.0
        val format = if (spanH > 36.0) dayFormat else timeFormat
        tickFrom = format.format(Date(fromMs))
        tickTo = format.format(Date(toMs))
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || toMs <= fromMs) return

        val left = if (showAxis) dp(30f) else dp(2f)
        val right = w - dp(6f)
        val top = dp(8f)
        val bottom = h - if (showAxis) dp(18f) else dp(2f)
        if (right <= left || bottom <= top) return

        val accent = ContextCompat.getColor(context, levelColor(points.lastOrNull()?.level ?: 0.0))
        val gridColor = themeColor(com.google.android.material.R.attr.colorOutlineVariant, Color.GRAY)
        val textColor = themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY)

        // Grid: 0, 25, 50, 75 and 100.
        grid.color = gridColor
        grid.alpha = 90
        listOf(0, 25, 50, 75, 100).forEach { level ->
            val y = yFor(level.toFloat(), top, bottom)
            canvas.drawLine(left, y, right, y, grid)
        }

        if (showAxis) {
            labels.color = textColor
            labels.textSize = dp(9f)
            labels.textAlign = Paint.Align.LEFT
            canvas.drawText("100", dp(1f), yFor(100f, top, bottom) + dp(3f), labels)
            canvas.drawText("50", dp(1f), yFor(50f, top, bottom) + dp(3f), labels)
            canvas.drawText("0", dp(1f), yFor(0f, top, bottom), labels)

            tickLabel.color = textColor
            tickLabel.textSize = dp(9f)
            tickLabel.textAlign = Paint.Align.LEFT
            canvas.drawText(tickFrom, left, h - dp(4f), tickLabel)
            tickLabel.textAlign = Paint.Align.RIGHT
            canvas.drawText(tickTo, right, h - dp(4f), tickLabel)
        }

        if (points.isEmpty()) return

        var previousT = Long.MIN_VALUE
        points.forEach { p ->
            if (p.tMs < fromMs - GAP_MS || p.tMs > toMs + GAP_MS) return@forEach
            val gap = previousT != Long.MIN_VALUE && p.tMs - previousT > GAP_MS
            if (gap) flushRun(canvas, bottom, accent)
            runX.add(xFor(p.tMs, left, right))
            runY.add(yFor(p.level.toFloat(), top, bottom))
            previousT = p.tMs
        }
        flushRun(canvas, bottom, accent)

        // The present: a dot on the last point inside the range.
        val last = points.lastOrNull { it.tMs in fromMs..toMs } ?: return
        val cx = xFor(last.tMs, left, right)
        val cy = yFor(last.level.toFloat(), top, bottom)
        dot.color = accent
        canvas.drawCircle(cx, cy, dp(4f), dot)
        dot.color = Color.WHITE
        canvas.drawCircle(cx, cy, dp(1.8f), dot)
    }

    /** Draws one unbroken run of points, then empties it. */
    private fun flushRun(canvas: Canvas, bottom: Float, accent: Int) {
        val n = runX.size
        if (n == 0) return
        if (n >= 2) {
            path.reset()
            path.moveTo(runX[0], runY[0])
            for (i in 1 until n) path.lineTo(runX[i], runY[i])
            line.color = accent
            canvas.drawPath(path, line)

            area.reset()
            area.moveTo(runX[0], bottom)
            for (i in 0 until n) area.lineTo(runX[i], runY[i])
            area.lineTo(runX[n - 1], bottom)
            area.close()
            fill.shader = gradientFor(accent, runY.min(), bottom)
            canvas.drawPath(area, fill)
            fill.shader = null
        }
        runX.clear()
        runY.clear()
    }

    private fun gradientFor(accent: Int, top: Float, bottom: Float): LinearGradient {
        val cached = gradient
        if (cached != null && gradientColor == accent &&
            gradientTop == top && gradientBottom == bottom
        ) {
            return cached
        }
        val created = LinearGradient(
            0f, top, 0f, bottom,
            withAlpha(accent, 90), withAlpha(accent, 6),
            Shader.TileMode.CLAMP,
        )
        gradient = created
        gradientColor = accent
        gradientTop = top
        gradientBottom = bottom
        return created
    }

    private fun xFor(tMs: Long, left: Float, right: Float): Float {
        val ratio = ((tMs - fromMs).toDouble() / (toMs - fromMs).toDouble()).coerceIn(0.0, 1.0)
        return left + (right - left) * ratio.toFloat()
    }

    private fun yFor(level: Float, top: Float, bottom: Float): Float {
        val ratio = (level.coerceIn(0f, 100f) / 100f)
        return bottom - (bottom - top) * ratio
    }

    private fun levelColor(level: Double): Int = when {
        level >= 75 -> R.color.level_high
        level >= 50 -> R.color.level_good
        level >= 30 -> R.color.level_medium
        level >= 15 -> R.color.level_low
        else -> R.color.level_critical
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private fun themeColor(attr: Int, fallback: Int): Int {
        val a = context.obtainStyledAttributes(intArrayOf(attr))
        return try {
            a.getColor(0, fallback)
        } finally {
            a.recycle()
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private companion object {
        /** Beyond this silence, the curve is broken rather than extrapolated. */
        const val GAP_MS = 45 * 60_000L
    }
}