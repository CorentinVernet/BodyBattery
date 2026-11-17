package com.bodybattery.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.bodybattery.R

/**
 * Hand-drawn battery: casing, positive terminal, proportional fill.
 *
 * Rendering choices:
 *  - fill from left to right, with tick marks every 25 %;
 *  - colour according to the level, and **purple** during sleep;
 *  - percentage drawn **inside** the battery;
 *  - colours read from the theme, so they stay legible in light and dark alike.
 */
class BatteryView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    private var level = 0f
    private var asleep = false
    private var anime = 0f

    private val contour = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val remplissage = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val reperes = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val plot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val unite = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private val boitier = RectF()
    private val interieur = RectF()

    private val couleurBord: Int get() = ContextCompat.getColor(
        context, if (asleep) R.color.level_sleep else R.color.text_secondary_light,
    )

    fun maj(level: Double, asleep: Boolean) {
        val n = level.toFloat().coerceIn(0f, 100f)
        if (n == this.level && asleep == this.asleep) return
        this.level = n
        this.asleep = asleep
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Smooth animation: the bar eases towards its target instead of jumping.
        anime += (level - anime) * 0.25f
        if (kotlin.math.abs(level - anime) < 0.2f) anime = level else postInvalidateOnAnimation()

        val l = paddingLeft.toFloat()
        val t = paddingTop.toFloat()
        val r = (width - paddingRight).toFloat()
        val b = (height - paddingBottom).toFloat()

        // Positive terminal on the right, casing on the left.
        val largeurPlot = (r - l) * 0.035f
        val hauteurPlot = (b - t) * 0.30f
        val hautPlot = t + (b - t - hauteurPlot) / 2f
        boitier.set(l, t, r - largeurPlot - (r - l) * 0.015f, b)

        val epaisseur = (b - t) * 0.07f
        val rayon = (b - t) * 0.16f

        plot.color = couleurBord
        canvas.drawRoundRect(
            RectF(boitier.right + (r - l) * 0.008f, hautPlot, r, hautPlot + hauteurPlot),
            hauteurPlot * 0.28f, hauteurPlot * 0.28f, plot,
        )

        contour.color = couleurBord
        contour.strokeWidth = epaisseur
        contour.alpha = 140
        canvas.drawRoundRect(boitier, rayon, rayon, contour)

        val marge = epaisseur * 1.7f
        interieur.set(
            boitier.left + marge, boitier.top + marge,
            boitier.right - marge, boitier.bottom - marge,
        )
        val largeurUtile = interieur.width()
        val remplie = largeurUtile * (anime / 100f)
        if (remplie > 0.5f) {
            remplissage.color = couleurNiveau(anime)
            remplissage.alpha = 235
            canvas.drawRoundRect(
                RectF(interieur.left, interieur.top, interieur.left + remplie, interieur.bottom),
                rayon * 0.45f, rayon * 0.45f, remplissage,
            )
        }

        // 25 % tick marks: the value can be read even without the text.
        reperes.color = ContextCompat.getColor(context, R.color.text_secondary_light)
        reperes.alpha = 70
        reperes.strokeWidth = epaisseur * 0.55f
        for (i in 1..3) {
            val x = interieur.left + largeurUtile * (i / 4f)
            canvas.drawLine(x, interieur.top + marge * 0.6f, x, interieur.bottom - marge * 0.6f, reperes)
        }

        // Percentage centred, with a small "%" next to it.
        val taille = (b - t) * 0.42f
        value.textSize = taille
        value.color = couleurTexteSur(anime)
        val cx = (l + r) / 2f
        val baseline = (t + b) / 2f + taille * 0.34f
        canvas.drawText("${anime.toInt()}", cx - taille * 0.10f, baseline, value)

        unite.textSize = taille * 0.42f
        unite.color = value.color
        canvas.drawText("%", cx + taille * 0.62f, baseline, unite)
    }

    /** Legible text: white on a coloured fill, otherwise the text colour. */
    private fun couleurTexteSur(n: Float): Int {
        if (n < 8f) {
            return ContextCompat.getColor(context, R.color.text_light)
        }
        return Color.WHITE
    }

    private fun couleurNiveau(n: Float): Int = ContextCompat.getColor(
        context,
        when {
            asleep -> R.color.level_sleep
            n >= 75f -> R.color.level_high
            n >= 50f -> R.color.level_good
            n >= 30f -> R.color.level_medium
            n >= 15f -> R.color.level_low
            else -> R.color.level_critical
        },
    )
}