package com.bodybattery.wear

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Body-battery gauge drawn for a round watch.
 *
 * A battery shell with its positive terminal and a proportional fill, with the
 * percentage **inside the body**: the screen is small, so the number is the
 * gauge rather than a caption next to it.
 *
 * Two details matter for legibility on a watch:
 *
 *  - the geometry is driven by the **width** of the view, not by its smallest
 *    side, so the drawing fills the disc instead of shrinking to a stamp;
 *  - the percentage is outlined in the background colour before being filled in
 *    white, so it stays readable on top of a bright yellow or orange fill,
 *    where plain white text would disappear.
 *
 * Nothing is allocated while drawing: the rectangles and the gradient are
 * prepared once and reused, because a watch redraws this on every screen wake.
 */
class WearBatteryView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    private var level = 0f
    private var asleep = false

    // Colours, parsed once.
    private val trackColor = Color.parseColor("#223040")
    private val borderColor = Color.parseColor("#CFD8DC")
    private val borderSleepColor = Color.parseColor("#B39DDB")
    private val textOutlineColor = Color.parseColor("#0E1621")
    private val sleepColor = Color.parseColor("#7E57C2")
    private val levelColors = intArrayOf(
        Color.parseColor("#E53935"),   // below 15
        Color.parseColor("#FB8C00"),   // 15 to 30
        Color.parseColor("#FDD835"),   // 30 to 50
        Color.parseColor("#7CB342"),   // 50 to 75
        Color.parseColor("#43A047"),   // 75 and above
    )

    private val case = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = borderColor
    }
    private val terminal = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = trackColor
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** White text, over a dark outline drawn with [outline]. */
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
        isFakeBoldText = true
    }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        style = Paint.Style.STROKE
        color = textOutlineColor
        isFakeBoldText = true
    }

    private val body = RectF()
    private val inner = RectF()
    private val terminalRect = RectF()

    /** Fill gradient, rebuilt only when the colour or the size changes. */
    private var gradient: LinearGradient? = null
    private var gradientColor = 0
    private var gradientTop = 0f
    private var gradientBottom = 0f

    fun maj(level: Double, asleep: Boolean) {
        val n = level.toFloat().coerceIn(0f, 100f)
        if (n == this.level && asleep == this.asleep) return
        this.level = n
        this.asleep = asleep
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Width-driven geometry: the gauge should use the width of the screen.
        // The height is clamped so that a very wide, short view keeps a
        // believable battery shape.
        val bodyH = minOf(h * 0.74f, w * 0.30f)
        val bodyW = bodyH * 2.5f
        val termW = bodyH * 0.16f
        val gap = bodyH * 0.03f
        val totalW = bodyW + gap + termW
        val left = (w - totalW) / 2f
        val top = (h - bodyH) / 2f
        body.set(left, top, left + bodyW, top + bodyH)

        val stroke = bodyH * 0.10f
        val radius = bodyH * 0.22f
        val accent = couleurNiveau(level)

        // Terminal of the battery, slightly narrower than the body.
        val termH = bodyH * 0.34f
        terminal.color = accent
        terminal.alpha = 190
        terminalRect.set(
            body.right + gap,
            top + (bodyH - termH) / 2f,
            body.right + gap + termW,
            top + (bodyH + termH) / 2f,
        )
        canvas.drawRoundRect(terminalRect, termH * 0.3f, termH * 0.3f, terminal)

        // Empty track, then the fill on top of it.
        val marge = stroke * 1.4f
        inner.set(body.left + marge, body.top + marge, body.right - marge, body.bottom - marge)
        val r = minOf(radius, inner.height() * 0.45f)
        canvas.drawRoundRect(inner, r, r, track)

        val remplie = inner.width() * (level / 100f)
        if (remplie > 0.5f) {
            fill.shader = gradientFor(accent, inner.top, inner.bottom)
            canvas.save()
            canvas.clipRect(inner.left, inner.top, inner.left + remplie, inner.bottom)
            canvas.drawRoundRect(inner, r, r, fill)
            canvas.restore()
            fill.shader = null
        }

        // Shell on top, so the fill never bleeds over the outline.
        case.color = if (asleep) borderSleepColor else borderColor
        case.strokeWidth = stroke
        canvas.drawRoundRect(body, radius, radius, case)

        drawPercentage(canvas)
    }

    /** The percentage, centred in the body, white over a dark outline. */
    private fun drawPercentage(canvas: Canvas) {
        val value = level.toInt().toString()
        val centerX = body.centerX()
        val usable = inner.width() * 0.94f

        var size = body.height() * 0.70f
        var valueWidth: Float
        var signWidth: Float
        var gap = 0f
        do {
            label.textSize = size
            valueWidth = label.measureText(value)
            label.textSize = size * 0.46f
            signWidth = label.measureText("%")
            gap = size * 0.06f
            if (valueWidth + gap + signWidth <= usable) break
            size *= 0.90f
        } while (size > body.height() * 0.24f)

        val signSize = size * 0.46f
        label.textSize = size
        outline.textSize = size
        outline.strokeWidth = size * 0.055f

        val baseline = body.centerY() - (label.ascent() + label.descent()) / 2f
        val start = centerX - (valueWidth + gap + signWidth) / 2f

        canvas.drawText(value, start + valueWidth / 2f, baseline, outline)
        canvas.drawText(value, start + valueWidth / 2f, baseline, label)

        label.textSize = signSize
        outline.textSize = signSize
        outline.strokeWidth = signSize * 0.055f
        val signX = start + valueWidth + gap + signWidth / 2f
        val signBaseline = baseline - size * 0.06f
        canvas.drawText("%", signX, signBaseline, outline)
        canvas.drawText("%", signX, signBaseline, label)
    }

    /** Horizontal-invariant gradient: the fill is lighter at the top. */
    private fun gradientFor(color: Int, top: Float, bottom: Float): LinearGradient {
        val cached = gradient
        if (cached != null && gradientColor == color &&
            gradientTop == top && gradientBottom == bottom
        ) {
            return cached
        }
        val created = LinearGradient(
            0f, top, 0f, bottom,
            eclaircir(color, 1.18f), color,
            Shader.TileMode.CLAMP,
        )
        gradient = created
        gradientColor = color
        gradientTop = top
        gradientBottom = bottom
        return created
    }

    /** Level colour: sleep is purple, then the usual green to red ramp. */
    private fun couleurNiveau(n: Float): Int = when {
        asleep -> sleepColor
        n >= 75f -> levelColors[4]
        n >= 50f -> levelColors[3]
        n >= 30f -> levelColors[2]
        n >= 15f -> levelColors[1]
        else -> levelColors[0]
    }

    /** Same hue, lighter or darker, for the fill gradient. */
    private fun eclaircir(color: Int, factor: Float): Int {
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}