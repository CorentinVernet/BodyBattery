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
 * Batterie dessinée à la main : boîtier, plot positif, remplissage proportionnel.
 *
 * Choix de rendu :
 *  - remplissage de gauche à droite, avec des repères tous les 25 % ;
 *  - couleur selon le niveau, et **violet** pendant le sommeil ;
 *  - pourcentage dessiné **dans** la batterie ;
 *  - couleurs lues dans le thème, donc lisibles en clair comme en sombre.
 */
class BatterieView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    private var niveau = 0f
    private var enSommeil = false
    private var anime = 0f

    private val contour = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val remplissage = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val reperes = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val plot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val valeur = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val unite = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private val boitier = RectF()
    private val interieur = RectF()

    private val couleurBord: Int get() = ContextCompat.getColor(
        context, if (enSommeil) R.color.jauge_sommeil else R.color.texte_secondaire_clair,
    )

    fun maj(niveau: Double, enSommeil: Boolean) {
        val n = niveau.toFloat().coerceIn(0f, 100f)
        if (n == this.niveau && enSommeil == this.enSommeil) return
        this.niveau = n
        this.enSommeil = enSommeil
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Animation douce : la barre rejoint sa cible au lieu de sauter.
        anime += (niveau - anime) * 0.25f
        if (kotlin.math.abs(niveau - anime) < 0.2f) anime = niveau else postInvalidateOnAnimation()

        val l = paddingLeft.toFloat()
        val t = paddingTop.toFloat()
        val r = (width - paddingRight).toFloat()
        val b = (height - paddingBottom).toFloat()

        // Plot positif à droite, boîtier à gauche.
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

        // Repères de 25 % : on lit la valeur même sans le texte.
        reperes.color = ContextCompat.getColor(context, R.color.texte_secondaire_clair)
        reperes.alpha = 70
        reperes.strokeWidth = epaisseur * 0.55f
        for (i in 1..3) {
            val x = interieur.left + largeurUtile * (i / 4f)
            canvas.drawLine(x, interieur.top + marge * 0.6f, x, interieur.bottom - marge * 0.6f, reperes)
        }

        // Pourcentage centré, avec un petit « % » à côté.
        val taille = (b - t) * 0.42f
        valeur.textSize = taille
        valeur.color = couleurTexteSur(anime)
        val cx = (l + r) / 2f
        val baseline = (t + b) / 2f + taille * 0.34f
        canvas.drawText("${anime.toInt()}", cx - taille * 0.10f, baseline, valeur)

        unite.textSize = taille * 0.42f
        unite.color = valeur.color
        canvas.drawText("%", cx + taille * 0.62f, baseline, unite)
    }

    /** Texte lisible : blanc sur remplissage coloré, couleur du texte sinon. */
    private fun couleurTexteSur(n: Float): Int {
        if (n < 8f) {
            return ContextCompat.getColor(context, R.color.texte_clair)
        }
        return Color.WHITE
    }

    private fun couleurNiveau(n: Float): Int = ContextCompat.getColor(
        context,
        when {
            enSommeil -> R.color.jauge_sommeil
            n >= 75f -> R.color.jauge_haute
            n >= 50f -> R.color.jauge_bonne
            n >= 30f -> R.color.jauge_moyenne
            n >= 15f -> R.color.jauge_basse
            else -> R.color.jauge_critique
        },
    )
}