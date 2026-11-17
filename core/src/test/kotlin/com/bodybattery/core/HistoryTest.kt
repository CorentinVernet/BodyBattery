package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertEquals

class HistoriqueTest {

    @Test
    fun `one point every 5 minutes over 24 h`() {
        val h = History(24L * 60 * 60 * 1000)
        val t0 = 1_700_000_000_000L
        var t = t0
        var n = 0
        // 3 days of readings every 10 s
        while (t < t0 + 3L * 24 * 3600_000) {
            h.add(t, 50.0)
            t += 10_000
            n++
        }
        val items = h.items()
        val etendueMin = (items.last().tMs - items.first().tMs) / 60_000.0
        assertEquals(true, n > 25000, "the test must really inject 3 days of readings")
        // 24 h at one point every 5 min => 288 points
        assertEquals(true, items.size in 285..290, "expected ~288 points, got ${items.size}")
        assertEquals(true, etendueMin in 1435.0..1445.0, "expected a 24 h window, got $etendueMin min")
    }

    @Test
    fun `readings in the same 5-min bucket create only one point`() {
        val h = History(60 * 60 * 1000L)
        // origin aligned on a bucket boundary, like an epoch time
        val t0 = 1_700_000_000_000L - (1_700_000_000_000L % History.TRANCHE_MS)
        var t = t0
        // 25 readings spanning 0 to 240 s: a single 5-minute bucket
        repeat(25) {
            h.add(t, 10.0)
            t += 10_000
        }
        assertEquals(1, h.items().size, "less than 5 min => a single point")
        // we cross the bucket boundary (300 s)
        repeat(7) {
            h.add(t, 20.0)
            t += 10_000
        }
        assertEquals(2, h.items().size, "beyond 5 min => a second point")
    }

    @Test
    fun `points outside the window are dropped`() {
        val h = History(10 * 60 * 1000L)      // 10-minute window
        val t0 = 1_700_000_000_000L
        var t = t0
        repeat(120) {                            // 20 minutes of readings
            h.add(t, 50.0)
            t += 10_000
        }
        val items = h.items()
        assertEquals(true, items.size <= 4, "10 min window => at most 3-4 points, got ${items.size}")
        assertEquals(true, t - 1 - items.first().tMs <= 10 * 60_000L, "first point outside the window")
    }
}
