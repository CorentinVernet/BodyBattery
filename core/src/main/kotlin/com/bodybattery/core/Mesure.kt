package com.bodybattery.core

/**
 * Une mesure agrégée envoyée par la montre.
 *
 * @param tHorlogeMontre horodatage de la montre (ms epoch).
 * @param fc fréquence cardiaque moyenne sur la fenêtre (bpm), 0 si inconnue.
 * @param rr intervalles RR en ms, si la montre a pu les mesurer.
 * @param activite écart-type de la norme d'accélération (m/s²) : c'est la
 *        mesure de mouvement. **Jamais la moyenne** — celle d'une montre
 *        immobile vaut ~9,8 (gravité) et saturerait la contrainte.
 * @param pas pas cumulés depuis le dernier envoi.
 * @param dureeS secondes couvertes par cette mesure.
 * @param temperatureCutanee température de peau (°C) si disponible, NaN sinon.
 * @param montrePortee faux quand le capteur signale que la montre n'est pas au
 *        poignet : la fréquence cardiaque est alors absente, ce qui n'est pas
 *        une panne et mérite d'être expliqué à l'écran.
 */
data class Mesure(
    val tHorlogeMontre: Long,
    val fc: Double,
    val rr: List<Double> = emptyList(),
    val activite: Double,
    val pas: Int = 0,
    val dureeS: Double = 10.0,
    val temperatureCutanee: Double = Double.NaN,
    val montrePortee: Boolean = true,
) {
    /** rmssd calculé sur les intervalles RR disponibles, 0 si trop peu. */
    val rmssd: Double
        get() {
            if (rr.size < 3) return 0.0
            var somme = 0.0
            var n = 0
            for (i in 1 until rr.size) {
                val d = rr[i] - rr[i - 1]
                somme += d * d
                n++
            }
            return if (n == 0) 0.0 else Math.sqrt(somme / n)
        }
}

/** État lisible de la jauge, exposé à l'interface. */
data class EtatBatterie(
    val niveau: Double,
    val contrainte: Double,
    val chargeParMin: Double,
    val dechargeParMin: Double,
    val phase: Phase,
    val fc: Double,
    val rmssd: Double,
    val activite: Double,
    val tMesureMs: Long,
    val tMajMs: Long,
    val ageDonneeS: Double,
    val donneesRecues: Boolean,
    val pointsChargesAujourdhui: Double,
    val pointsDechargesAujourdhui: Double,
    /** Qualité de la nuit en cours, ou de la dernière nuit si l'on est éveillé. */
    val qualiteNuit: Double = 1.0,
    /** Durée du sommeil en cours (heures), 0 si éveillé. */
    val dureeNuitHeures: Double = 0.0,
    /** Faux quand la montre n'est pas portée : la FC est alors absente. */
    val montrePortee: Boolean = true,
) {
    val bilanJour: Double get() = pointsChargesAujourdhui - pointsDechargesAujourdhui
    val tendanceParMin: Double get() = chargeParMin - dechargeParMin
    val pourcentage: Int get() = Math.round(niveau).toInt().coerceIn(0, 100)
}

enum class Phase { EVEIL, SOMMEIL }

/** Un point d'historique, pour tracer la courbe des dernières 24 h. */
data class PointHistorique(val tMs: Long, val niveau: Double)

/** Résumé du sommeil, utile pour l'affichage et les tests. */
data class QualiteSommeil(
    val enSommeil: Boolean,
    val debutMs: Long,
    val dureeHeures: Double,
    val qualite: Double,
)