package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertEquals

class HistoriqueTest {

    @Test
    fun `un point toutes les 5 minutes sur 24 h`() {
        val h = Historique(24L * 60 * 60 * 1000)
        val t0 = 1_700_000_000_000L
        var t = t0
        var n = 0
        // 3 jours de mesures toutes les 10 s
        while (t < t0 + 3L * 24 * 3600_000) {
            h.ajouter(t, 50.0)
            t += 10_000
            n++
        }
        val liste = h.liste()
        val etendueMin = (liste.last().tMs - liste.first().tMs) / 60_000.0
        assertEquals(true, n > 25000, "le test doit bien injecter 3 jours de mesures")
        // 24 h à un point par 5 min => 288 points
        assertEquals(true, liste.size in 285..290, "attendu ~288 points, obtenu ${liste.size}")
        assertEquals(true, etendueMin in 1435.0..1445.0, "fenêtre de 24 h attendue, obtenue $etendueMin min")
    }

    @Test
    fun `les mesures d une meme tranche de 5 min ne creent qu un point`() {
        val h = Historique(60 * 60 * 1000L)
        // origine alignée sur un multiple de la tranche, comme un temps epoch
        val t0 = 1_700_000_000_000L - (1_700_000_000_000L % Historique.TRANCHE_MS)
        var t = t0
        // 25 mesures couvrant 0 à 240 s : une seule tranche de 5 minutes
        repeat(25) {
            h.ajouter(t, 10.0)
            t += 10_000
        }
        assertEquals(1, h.liste().size, "moins de 5 min => un seul point")
        // on franchit la frontière de tranche (300 s)
        repeat(7) {
            h.ajouter(t, 20.0)
            t += 10_000
        }
        assertEquals(2, h.liste().size, "au-delà de 5 min => un second point")
    }

    @Test
    fun `les points hors fenetre sont elagues`() {
        val h = Historique(10 * 60 * 1000L)      // fenêtre de 10 minutes
        val t0 = 1_700_000_000_000L
        var t = t0
        repeat(120) {                            // 20 minutes de mesures
            h.ajouter(t, 50.0)
            t += 10_000
        }
        val liste = h.liste()
        assertEquals(true, liste.size <= 4, "fenêtre de 10 min => au plus 3-4 points, obtenu ${liste.size}")
        assertEquals(true, t - 1 - liste.first().tMs <= 10 * 60_000L, "premier point hors fenêtre")
    }
}
