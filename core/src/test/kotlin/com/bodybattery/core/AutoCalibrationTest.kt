package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * L'app doit fonctionner **sans aucune configuration** : quelqu'un qui
 * l'installe ne connaît ni sa FC de repos, ni sa FC max.
 *
 * Ces tests verrouillent cette propriété : les réglages par défaut doivent être
 * génériques, et le moteur doit apprendre ce qui lui manque à partir des mesures.
 */
class AutoCalibrationTest {

    private fun t0(): Long {
        val c = java.util.Calendar.getInstance()
        c.set(2026, java.util.Calendar.JUNE, 1, 0, 0, 0)
        c.set(java.util.Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    @Test
    fun `les reglages par defaut ne contiennent aucune valeur personnelle`() {
        val reg = Reglages()
        assertTrue(reg.fcRepos == 0.0, "la FC de repos doit être auto par défaut")
        assertTrue(reg.fcMax == 0.0, "la FC max doit être auto par défaut")
        assertTrue(reg.age in 18..80, "l'âge par défaut doit être neutre (${reg.age})")
        assertTrue(!reg.fcReposFournie, "aucune FC de repos ne doit être imposée")
        assertTrue(!reg.fcMaxFournie, "aucune FC max ne doit être imposée")
    }

    @Test
    fun `la FC max est estimee par l age quand elle n est pas fournie`() {
        val reg = Reglages(age = 40)
        assertTrue(
            kotlin.math.abs(reg.fcMaxEstimee - 180.0) < 0.01,
            "220 − 40 = 180 (obtenu ${reg.fcMaxEstimee})",
        )
        val fournie = Reglages(fcMax = 195.0)
        assertTrue(fournie.fcMaxFournie, "une FC max renseignée doit être retenue")
    }

    @Test
    fun `la FC de repos est apprise a partir des mesures`() {
        val moteur = MoteurBodyBattery(Reglages())
        var t = t0()
        // Repos strict à 48 bpm, avec quelques passages plus élevés.
        repeat(600) { i ->
            val fc = if (i % 50 == 0) 80.0 else 48.0
            moteur.ajouter(Mesure(t, fc = fc, activite = 0.05), t)
            t += 60_000
        }
        val apprise = moteur.fcReposEffectif
        assertTrue(
            apprise < 55.0,
            "après 10 h de repos à 48 bpm, la FC de repos apprise doit s'en approcher " +
                "(obtenu $apprise)",
        )
    }

    @Test
    fun `une valeur aberrante ne fausse pas la FC de repos apprise`() {
        val moteur = MoteurBodyBattery(Reglages())
        var t = t0()
        repeat(300) {
            moteur.ajouter(Mesure(t, fc = 60.0, activite = 0.05), t)
            t += 60_000
        }
        val avant = moteur.fcReposEffectif
        // Une mesure manifestement fausse : le capteur décroche.
        moteur.ajouter(Mesure(t, fc = 12.0, activite = 0.05), t)
        t += 60_000
        val apres = moteur.fcReposEffectif
        assertTrue(
            apres > 40.0,
            "une FC de 12 bpm doit être ignorée comme artefact (obtenu $apres, avant $avant)",
        )
    }

    @Test
    fun `la contrainte reste exploitable sans aucun etalonnage`() {
        // Aucune valeur fournie : on vérifie que le repos et la marche restent
        // distinguables, donc que la jauge a un sens dès la première journée.
        val repos = MoteurBodyBattery(Reglages())
        var t = t0()
        repeat(120) {
            repos.ajouter(Mesure(t, fc = 58.0, activite = 0.08), t)
            t += 60_000
        }
        val cRepos = repos.etat(t).contrainte

        val marche = MoteurBodyBattery(Reglages())
        t = t0()
        repeat(120) {
            marche.ajouter(Mesure(t, fc = 105.0, activite = 1.3), t)
            t += 60_000
        }
        val cMarche = marche.etat(t).contrainte

        assertTrue(cRepos < 20.0, "au repos la contrainte doit rester basse ($cRepos)")
        assertTrue(cMarche > 45.0, "en marche la contrainte doit monter ($cMarche)")
    }

    @Test
    fun `les reglages se mettent a jour sans perdre l etat de la jauge`() {
        val moteur = MoteurBodyBattery(Reglages(age = 30))
        var t = t0()
        repeat(120) {
            moteur.ajouter(Mesure(t, fc = 70.0, activite = 0.3), t)
            t += 60_000
        }
        val niveauAvant = moteur.etat(t).niveau

        moteur.mettreAJourReglages(Reglages(age = 45, fcMax = 180.0, dechargeParHeure = 3.0))
        val niveauApres = moteur.etat(t).niveau

        assertTrue(
            kotlin.math.abs(niveauApres - niveauAvant) < 0.001,
            "changer les réglages ne doit pas réinitialiser la jauge " +
                "($niveauAvant -> $niveauApres)",
        )
        assertTrue(
            kotlin.math.abs(moteur.fcMaxEffective - 180.0) < 0.01,
            "la nouvelle FC max doit être prise en compte",
        )
    }
}