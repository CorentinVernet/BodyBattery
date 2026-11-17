package com.bodybattery.wear

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Battery drawn for the round screen: a horizontal shell with its positive
 * terminal and a proportional fill.
 *
 * On a round watch, the drawing is kept inside a centered square so that
 * nothing is clipped by the edge.
 */
class WearBatteryView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    private var level = 0f
    private var asleep = false

    private val bord = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val remplissage = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val plot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
        isFakeBoldText = true
    }

    private val boitier = RectF()
    private val interieur = RectF()

    fun maj(level: Double, asleep: Boolean) {
        val n = level.toFloat().coerceIn(0f, 100f)
        if (n == this.level && asleep == this.asleep) return
        this.level = n
        this.asleep = asleep
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Centered square, to stay inside the screen's disc.
        val cote = minOf(width, height).toFloat() * 0.92f
        val cx = width / 2f
        val cy = height / 2f
        val gauche = cx - cote / 2f
        val droite = cx + cote / 2f
        val haut = cy - cote * 0.22f
        val bas = cy + cote * 0.22f

        val largeurPlot = cote * 0.045f
        val hauteurPlot = (bas - haut) * 0.34f
        val hautPlot = haut + (bas - haut - hauteurPlot) / 2f

        boitier.set(gauche, haut, droite - largeurPlot - cote * 0.01f, bas)

        val epaisseur = (bas - haut) * 0.10f
        val rayon = (bas - haut) * 0.20f
        val couleurBord = if (asleep) Color.parseColor("#B39DDB") else Color.parseColor("#CFD8DC")

        plot.color = couleurBord
        canvas.drawRoundRect(
            RectF(boitier.right + cote * 0.008f, hautPlot, droite, hautPlot + hauteurPlot),
            hauteurPlot * 0.25f, hauteurPlot * 0.25f, plot,
        )

        bord.color = couleurBord
        bord.strokeWidth = epaisseur
        canvas.drawRoundRect(boitier, rayon, rayon, bord)

        val marge = epaisseur * 1.5f
        interieur.set(
            boitier.left + marge, boitier.top + marge,
            boitier.right - marge, boitier.bottom - marge,
        )
        val largeurUtile = interieur.width()
        val remplie = largeurUtile * (level / 100f)
        if (remplie > 0.5f) {
            remplissage.color = couleurNiveau(level)
            canvas.drawRoundRect(
                RectF(interieur.left, interieur.top, interieur.left + remplie, interieur.bottom),
                rayon * 0.55f, rayon * 0.55f, remplissage,
            )
        }

        text.textSize = (bas - haut) * 0.66f
        val baseline = cy + text.textSize * 0.36f
        canvas.drawText("${level.toInt()}", cx, baseline, text)
    }

    private fun couleurNiveau(n: Float): Int = when {
        asleep -> Color.parseColor("#7E57C2")
        n >= 75f -> Color.parseColor("#43A047")
        n >= 50f -> Color.parseColor("#7CB342")
        n >= 30f -> Color.parseColor("#FDD835")
        n >= 15f -> Color.parseColor("#FB8C00")
        else -> Color.parseColor("#E53935")
    }
}