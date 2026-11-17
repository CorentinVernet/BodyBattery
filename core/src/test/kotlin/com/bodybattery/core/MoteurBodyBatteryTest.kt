package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Simule des journées réalistes et vérifie que la jauge se comporte comme le
 * modèle validé : elle monte la nuit, descend le jour, ne sature pas et ne
 * dérive pas.
 *
 * Profil type d'une journée (écart-type d'accélération en m/s²) :
 * immobile 0,02-0,1 · bureau 0,1-0,4 · marche 1-2.
 */
class MoteurBodyBatteryTest {

    /** Profil de la journée : heures de marche (début, fin). */
    private data class Profil(
        val reveilH: Double = 7.0,
        val coucherH: Double = 23.0,
        val marches: List<Pair<Double, Double>> = listOf(8.0 to 8.5, 12.5 to 13.0, 18.0 to 19.0),
        val activiteAssis: Double = 0.15,
        val activiteMarche: Double = 0.9,
        val activiteNuit: Double = 0.03,
    )

    private fun simuler(
        moteur: MoteurBodyBattery,
        t0: Long,
        jours: Double,
        p: Profil = Profil(),
        pasS: Long = 10,
    ): MoteurBodyBattery {
        var t = t0
        val fin = t0 + (jours * 24 * 3600_000).toLong()
        while (t < fin) {
            val h = ((t - t0) / 3600_000.0) % 24.0
            val eveille = h in p.reveilH..p.coucherH
            val enMarche = p.marches.any { h >= it.first && h < it.second }
            val act = when {
                !eveille -> p.activiteNuit
                enMarche -> p.activiteMarche
                else -> p.activiteAssis
            }
            val fc = when {
                !eveille -> 52.0
                enMarche -> 98.0
                else -> 72.0
            }
            moteur.ajouter(
                Mesure(tHorlogeMontre = t, fc = fc, activite = act, dureeS = pasS.toDouble()),
                t + 300,
            )
            t += pasS * 1000
        }
        return moteur
    }

    private fun t0(): Long {
        val c = java.util.Calendar.getInstance()
        c.set(2026, java.util.Calendar.JANUARY, 1, 0, 0, 0)
        c.set(java.util.Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    @Test
    fun `une semaine realiste reste dans les bornes et ne derive pas`() {
        val moteur = MoteurBodyBattery()
        simuler(moteur, t0(), jours = 7.0)

        val hist = moteur.historique()
        assertTrue(hist.size > 250, "l'historique doit se remplir (taille=${hist.size})")

        val niveaux = hist.map { it.niveau }
        assertTrue(niveaux.min() >= 0.0 && niveaux.max() <= 100.0,
            "niveau hors bornes : ${niveaux.min()} .. ${niveaux.max()}")
        assertTrue(niveaux.max() - niveaux.min() > 15.0,
            "la jauge doit bouger, amplitude=${niveaux.max() - niveaux.min()}")

        // le dernier jour ne doit être ni collé à 0 ni collé à 100
        val fin = niveaux.takeLast(niveaux.size / 7)
        val moyenne = fin.average()
        assertTrue(moyenne > 25.0, "jauge durablement vide (moyenne=$moyenne)")
        assertTrue(moyenne < 95.0, "jauge durablement pleine (moyenne=$moyenne)")
    }

    @Test
    fun `la nuit recharge et la journee decharge`() {
        val moteur = MoteurBodyBattery()
        simuler(moteur, t0(), jours = 4.0)

        val hist = moteur.historique()
        val tRef = hist.first().tMs
        val nuit = hist.filter { ((it.tMs - tRef) / 3600_000.0) % 24.0 in 3.0..5.0 }
            .map { it.niveau }
        val soir = hist.filter { ((it.tMs - tRef) / 3600_000.0) % 24.0 in 20.0..22.0 }
            .map { it.niveau }
        assertTrue(nuit.isNotEmpty() && soir.isNotEmpty(), "fenêtres vides")
        assertTrue(nuit.average() > soir.average(),
            "la nuit doit être plus haute que le soir (${nuit.average()} vs ${soir.average()})")
    }

    @Test
    fun `une journee active vide davantage qu une journee calme`() {
        val calme = MoteurBodyBattery()
        simuler(calme, t0(), jours = 2.0,
            p = Profil(marches = listOf(12.0 to 12.3)))
        val actif = MoteurBodyBattery()
        simuler(actif, t0(), jours = 2.0,
            p = Profil(marches = listOf(8.0 to 10.0, 12.0 to 14.0, 17.0 to 19.0)))

        val chuteCalme = calme.etat().pointsDechargesAujourdhui
        val chuteActif = actif.etat().pointsDechargesAujourdhui
        assertTrue(chuteActif > chuteCalme,
            "une journée active doit dépenser plus ($chuteActif vs $chuteCalme)")
    }

    @Test
    fun `un trou de donnees ne vide pas la jauge`() {
        val moteur = MoteurBodyBattery()
        simuler(moteur, t0(), jours = 1.0)
        val avant = moteur.etat().niveau

        // 6 heures sans aucun paquet (montre posée)
        val tApres = t0() + 24 * 3600_000L + 6 * 3600_000L
        moteur.ajouter(Mesure(tHorlogeMontre = tApres, fc = 60.0, activite = 0.1), tApres)
        val apres = moteur.etat().niveau
        assertTrue(apres > avant - 5.0,
            "un trou ne doit pas coûter plus de 5 points ($avant -> $apres)")
    }

    @Test
    fun `le sommeil est detecte apres une periode calme`() {
        val moteur = MoteurBodyBattery()
        var t = t0()
        repeat(240) {                       // 40 minutes de repos strict
            moteur.ajouter(
                Mesure(tHorlogeMontre = t, fc = 50.0, activite = 0.03), t)
            t += 10_000
        }
        assertTrue(moteur.etat(t).phase == Phase.SOMMEIL,
            "un repos de 40 min avec FC basse doit être vu comme du sommeil")
    }

    @Test
    fun `une journee de bureau n est pas prise pour du sommeil`() {
        val moteur = MoteurBodyBattery()
        var t = t0()
        // 4 heures assis : mouvement faible mais réel, FC de veille
        repeat(4 * 360) {
            moteur.ajouter(Mesure(tHorlogeMontre = t, fc = 72.0, activite = 0.15), t)
            t += 10_000
        }
        assertTrue(moteur.etat(t).phase == Phase.EVEIL,
            "rester assis ne doit pas être détecté comme du sommeil")
    }

    @Test
    fun `l etat signale l age de la donnee`() {
        val moteur = MoteurBodyBattery()
        val t = t0()
        moteur.ajouter(Mesure(tHorlogeMontre = t, fc = 70.0, activite = 1.0), t)
        assertTrue(moteur.etat(t + 30_000).donneesRecues,
            "des données de 30 s doivent être fraîches")
        assertTrue(!moteur.etat(t + 40 * 60_000L).donneesRecues,
            "40 min sans donnée doit être signalé comme périmé")
    }

    @Test
    fun `la contrainte d une marche est nettement superieure au repos`() {
        val repos = MoteurBodyBattery()
        var t = t0()
        repeat(60) { repos.ajouter(Mesure(t, 65.0, emptyList(), 0.1), t); t += 10_000 }
        val cRepos = repos.etat().contrainte

        val marche = MoteurBodyBattery()
        t = t0()
        repeat(60) { marche.ajouter(Mesure(t, 100.0, emptyList(), 1.2), t); t += 10_000 }
        val cMarche = marche.etat().contrainte

        assertTrue(cRepos < 15.0, "au repos la contrainte doit rester basse ($cRepos)")
        assertTrue(cMarche > 50.0, "en marche la contrainte doit monter ($cMarche)")
    }
}
