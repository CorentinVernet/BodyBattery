package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Le niveau au réveil doit refléter la qualité de la nuit.
 *
 * C'est l'exigence fonctionnelle du modèle : une bonne nuit doit permettre de
 * démarrer près de 100 %, une mauvaise nuit nettement en dessous. Sans le
 * plafond lié à la qualité, une nuit assez longue finissait toujours par
 * saturer à 100 — la jauge ne distinguait alors plus rien.
 */
class QualiteSommeilTest {

    private fun t0(): Long {
        val c = java.util.Calendar.getInstance()
        c.set(2026, java.util.Calendar.MARCH, 1, 0, 0, 0)
        c.set(java.util.Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    /**
     * Joue une nuit complète puis renvoie le niveau au réveil.
     *
     * @param heuresSommeil durée de la nuit.
     * @param rmssd valeur de VFC nocturne : haute = bonne récupération.
     * @param niveauCoucher niveau au moment de se coucher.
     */
    private fun simulerNuit(
        heuresSommeil: Double,
        rmssd: Double,
        niveauCoucher: Double,
        temperature: Double = Double.NaN,
    ): Double {
        val moteur = MoteurBodyBattery()
        var t = t0()

        // On force le niveau de départ pour que tous les cas partent du même
        // point, sinon on ne compare pas ce qui est comparable.
        moteur.ajouter(Mesure(t, fc = 70.0, activite = 0.2), t)
        moteur.restaurer(niveauCoucher, t)
        t += 10_000

        // Nuit : immobile, FC basse, VFC contrôlée.
        val fin = t + (heuresSommeil * 3600_000).toLong()
        while (t < fin) {
            val rr = List(12) { 60000.0 / 52.0 }
            moteur.ajouter(
                Mesure(
                    tHorlogeMontre = t,
                    fc = 52.0,
                    rr = rr,
                    activite = 0.03,
                    temperatureCutanee = temperature,
                ),
                t,
            )
            t += 60_000
        }
        return moteur.etat(t).niveau
    }

    @Test
    fun `une nuit complete et reposante approche 100 pourcent`() {
        // Depuis 30 % au coucher : 9 h de bon sommeil doivent ramener la jauge
        // très haut, sans forcément la saturer (un vrai réveil est rarement à 100).
        val huit = simulerNuit(heuresSommeil = 8.0, rmssd = 70.0, niveauCoucher = 30.0)
        val neuf = simulerNuit(heuresSommeil = 9.0, rmssd = 70.0, niveauCoucher = 30.0)
        assertTrue(
            neuf >= 95.0,
            "après 9 h de sommeil, la jauge devrait frôler 100 (obtenu $neuf)",
        )
        assertTrue(
            huit in 85.0..100.0,
            "après 8 h, la jauge devrait être haute (obtenu $huit)",
        )
    }

    @Test
    fun `une nuit courte laisse la jauge nettement plus basse`() {
        val bonne = simulerNuit(heuresSommeil = 8.0, rmssd = 70.0, niveauCoucher = 35.0)
        val courte = simulerNuit(heuresSommeil = 4.0, rmssd = 70.0, niveauCoucher = 35.0)
        assertTrue(
            courte < bonne - 15.0,
            "4 h de sommeil doivent laisser au moins 15 points de moins " +
                "que 8 h (4 h=$courte, 8 h=$bonne)",
        )
    }

    @Test
    fun `une nuit tres courte ne descend pas sous le plancher`() {
        val niveau = simulerNuit(heuresSommeil = 3.0, rmssd = 70.0, niveauCoucher = 35.0)
        val reg = Reglages()
        assertTrue(
            niveau >= reg.plafondNuitMin - 1.0,
            "même après 3 h, la jauge doit rester au-dessus du plancher " +
                "($niveau vs ${reg.plafondNuitMin})",
        )
    }

    @Test
    fun `une mauvaise nuit puis une bonne nuit remontent la jauge`() {
        val moteur = MoteurBodyBattery()
        var t = t0()
        moteur.ajouter(Mesure(t, fc = 70.0, activite = 0.2), t)
        moteur.restaurer(30.0, t)

        // Nuit de 3 h.
        repeat(180) {
            t += 60_000
            moteur.ajouter(Mesure(t, fc = 52.0, rr = List(12) { 1150.0 }, activite = 0.03), t)
        }
        val apresMauvaise = moteur.etat(t).niveau

        // Journée brève puis nuit de 9 h.
        repeat(120) {
            t += 60_000
            moteur.ajouter(Mesure(t, fc = 70.0, activite = 0.2), t)
        }
        repeat(540) {
            t += 60_000
            moteur.ajouter(Mesure(t, fc = 52.0, rr = List(12) { 1150.0 }, activite = 0.03), t)
        }
        val apresBonne = moteur.etat(t).niveau

        assertTrue(
            apresBonne > apresMauvaise,
            "une nuit de 9 h doit remonter la jauge par rapport à une nuit de 3 h " +
                "($apresBonne vs $apresMauvaise)",
        )
    }

    @Test
    fun `la qualite de nuit est exposee dans l etat`() {
        val moteur = MoteurBodyBattery()
        var t = t0()
        moteur.ajouter(Mesure(t, fc = 70.0, activite = 0.2), t)
        repeat(60) {
            t += 60_000
            moteur.ajouter(Mesure(t, fc = 52.0, activite = 0.03), t)
        }
        val e = moteur.etat(t)
        assertTrue(e.phase == Phase.SOMMEIL, "le sommeil devrait être détecté")
        assertTrue(
            e.qualiteNuit in 0.0..1.0,
            "la qualité de nuit doit être normalisée (obtenu ${e.qualiteNuit})",
        )
        assertTrue(
            e.dureeNuitHeures > 0.0,
            "la durée de la nuit doit être renseignée (obtenu ${e.dureeNuitHeures})",
        )
    }

    @Test
    fun `la duree de la nuit reste affichable apres le reveil`() {
        val moteur = MoteurBodyBattery()
        var t = t0()
        moteur.ajouter(Mesure(t, fc = 70.0, activite = 0.2), t)
        t += 60_000

        // Nuit de 7 h.
        repeat(420) {
            moteur.ajouter(Mesure(t, fc = 52.0, rr = List(12) { 1150.0 }, activite = 0.03), t)
            t += 60_000
        }
        val pendant = moteur.etat(t).dureeNuitHeures

        // Réveil : mouvement franc et FC qui remonte.
        repeat(20) {
            moteur.ajouter(Mesure(t, fc = 85.0, activite = 1.5), t)
            t += 60_000
        }
        val apres = moteur.etat(t)

        assertTrue(apres.phase == Phase.EVEIL, "le réveil devrait être détecté")
        assertTrue(
            pendant > 6.0,
            "pendant la nuit, la durée doit être de ~7 h (obtenu $pendant)",
        )
        assertTrue(
            apres.dureeNuitHeures > 6.0,
            "après le réveil, la durée de la dernière nuit doit rester affichable " +
                "(obtenu ${apres.dureeNuitHeures}) — sinon l'écran annonce « 0 h 00 »",
        )
    }
}
