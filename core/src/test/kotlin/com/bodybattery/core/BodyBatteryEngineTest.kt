package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Simulates realistic days and checks that the gauge behaves like the
 * validated model: it rises at night, falls during the day, never saturates and
 * never drifts.
 *
 * Typical profile of a day (standard deviation of acceleration in m/s²):
 * still 0.02-0.1 · desk 0.1-0.4 · walking 1-2.
 */
class MoteurBodyBatteryTest {

    /** Day profile: walking hours (start, end). */
    private data class Profil(
        val reveilH: Double = 7.0,
        val coucherH: Double = 23.0,
        val marches: List<Pair<Double, Double>> = listOf(8.0 to 8.5, 12.5 to 13.0, 18.0 to 19.0),
        val activiteAssis: Double = 0.15,
        val activiteMarche: Double = 0.9,
        val activiteNuit: Double = 0.03,
    )

    private fun simuler(
        engine: BodyBatteryEngine,
        t0: Long,
        jours: Double,
        p: Profil = Profil(),
        pasS: Long = 10,
    ): BodyBatteryEngine {
        var t = t0
        val fin = t0 + (jours * 24 * 3600_000).toLong()
        while (t < fin) {
            val h = ((t - t0) / 3600_000.0) % 24.0
            val eveille = h in p.reveilH..p.coucherH
            val running = p.marches.any { h >= it.first && h < it.second }
            val act = when {
                !eveille -> p.activiteNuit
                running -> p.activiteMarche
                else -> p.activiteAssis
            }
            val heartRate = when {
                !eveille -> 52.0
                running -> 98.0
                else -> 72.0
            }
            engine.add(
                Reading(watchTimeMs = t, heartRate = heartRate, activity = act, durationS = pasS.toDouble()),
                t + 300,
            )
            t += pasS * 1000
        }
        return engine
    }

    private fun t0(): Long {
        val c = java.util.Calendar.getInstance()
        c.set(2026, java.util.Calendar.JANUARY, 1, 0, 0, 0)
        c.set(java.util.Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    @Test
    fun `a realistic week stays in bounds and does not drift`() {
        val engine = BodyBatteryEngine()
        simuler(engine, t0(), jours = 7.0)

        val hist = engine.history()
        assertTrue(hist.size > 250, "the history must fill up (size=${hist.size})")

        val niveaux = hist.map { it.level }
        assertTrue(niveaux.min() >= 0.0 && niveaux.max() <= 100.0,
            "level out of bounds: ${niveaux.min()} .. ${niveaux.max()}")
        assertTrue(niveaux.max() - niveaux.min() > 15.0,
            "the gauge must move, amplitude=${niveaux.max() - niveaux.min()}")

        // the last day must be neither stuck at 0 nor stuck at 100
        val fin = niveaux.takeLast(niveaux.size / 7)
        val moyenne = fin.average()
        assertTrue(moyenne > 25.0, "gauge persistently empty (mean=$moyenne)")
        assertTrue(moyenne < 95.0, "gauge persistently full (mean=$moyenne)")
    }

    @Test
    fun `the night recharges and the day drains`() {
        val engine = BodyBatteryEngine()
        simuler(engine, t0(), jours = 4.0)

        val hist = engine.history()
        val tRef = hist.first().tMs
        val nuit = hist.filter { ((it.tMs - tRef) / 3600_000.0) % 24.0 in 3.0..5.0 }
            .map { it.level }
        val soir = hist.filter { ((it.tMs - tRef) / 3600_000.0) % 24.0 in 20.0..22.0 }
            .map { it.level }
        assertTrue(nuit.isNotEmpty() && soir.isNotEmpty(), "empty windows")
        assertTrue(nuit.average() > soir.average(),
            "the night must be higher than the evening (${nuit.average()} vs ${soir.average()})")
    }

    @Test
    fun `an active day drains more than a calm day`() {
        val calme = BodyBatteryEngine()
        simuler(calme, t0(), jours = 2.0,
            p = Profil(marches = listOf(12.0 to 12.3)))
        val actif = BodyBatteryEngine()
        simuler(actif, t0(), jours = 2.0,
            p = Profil(marches = listOf(8.0 to 10.0, 12.0 to 14.0, 17.0 to 19.0)))

        val chuteCalme = calme.state().pointsSpentToday
        val chuteActif = actif.state().pointsSpentToday
        assertTrue(chuteActif > chuteCalme,
            "an active day must spend more ($chuteActif vs $chuteCalme)")
    }

    @Test
    fun `a normal waking day does not empty the gauge`() {
        // Measured on the device: a waking day runs at an acceleration standard
        // deviation around 1 m/s2 (light activity, with walks), which this model
        // puts at a strain near 65. At the previous calibration the gauge fell by
        // eight points an hour and went from 72 % at five in the morning to 0 %
        // in the early afternoon — for an ordinary day.
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 70.0, activity = 0.2), t)
        // A good night leaves the gauge full: that is the state to defend.
        engine.restore(100.0, t)

        var midDay = 0.0
        for (minute in 1..(17 * 60)) {
            t += 60_000
            val hour = minute / 60.0
            val walking = hour in 8.0..8.5 || hour in 12.0..12.5
            engine.add(
                Reading(
                    watchTimeMs = t,
                    heartRate = if (walking) 100.0 else 80.0,
                    activity = if (walking) 2.0 else 1.0,
                ),
                t,
            )
            if (minute == 8 * 60) midDay = engine.state(t).level
        }
        val evening = engine.state(t).level

        assertTrue(
            midDay > 50.0,
            "eight hours into an ordinary day the gauge must still be usable (got $midDay)",
        )
        assertTrue(
            evening > 20.0,
            "an ordinary day must leave something for the evening (got $evening)",
        )
    }

    @Test
    fun `a heavy day costs clearly more than an ordinary one`() {
        // The other half of the calibration: the gauge must still say something
        // about effort, otherwise "near empty" would have no meaning left.
        fun twelveHours(activity: Double, heartRate: Double): Double {
            val engine = BodyBatteryEngine()
            var t = t0()
            engine.add(Reading(t, heartRate = 70.0, activity = 0.2), t)
            engine.restore(100.0, t)
            repeat(12 * 60) {
                t += 60_000
                engine.add(
                    Reading(watchTimeMs = t, heartRate = heartRate, activity = activity),
                    t,
                )
            }
            return engine.state(t).level
        }

        val ordinary = twelveHours(activity = 1.0, heartRate = 80.0)
        val heavy = twelveHours(activity = 5.0, heartRate = 140.0)

        assertTrue(
            heavy < ordinary - 15.0,
            "a real effort must cost clearly more than light activity " +
                "(ordinary=$ordinary, heavy=$heavy)",
        )
        assertTrue(heavy < 40.0, "twelve hours of effort must bring the gauge down (got $heavy)")
    }

    @Test
    fun `a data gap does not empty the gauge`() {
        val engine = BodyBatteryEngine()
        simuler(engine, t0(), jours = 1.0)
        val before = engine.state().level

        // 6 hours without a single packet (watch taken off)
        val tApres = t0() + 24 * 3600_000L + 6 * 3600_000L
        engine.add(Reading(watchTimeMs = tApres, heartRate = 60.0, activity = 0.1), tApres)
        val after = engine.state().level
        assertTrue(after > before - 5.0,
            "a gap must not cost more than 5 points ($before -> $after)")
    }

    @Test
    fun `sleep is detected after a quiet period`() {
        val engine = BodyBatteryEngine()
        var t = t0()
        repeat(240) {                       // 40 minutes of strict rest
            engine.add(
                Reading(watchTimeMs = t, heartRate = 50.0, activity = 0.03), t)
            t += 10_000
        }
        assertTrue(engine.state(t).phase == Phase.ASLEEP,
            "40 min of rest with a low heart rate must be seen as sleep")
    }

    @Test
    fun `a desk day is not mistaken for sleep`() {
        val engine = BodyBatteryEngine()
        var t = t0()
        // 4 hours sitting: little movement but real, waking heart rate
        repeat(4 * 360) {
            engine.add(Reading(watchTimeMs = t, heartRate = 72.0, activity = 0.15), t)
            t += 10_000
        }
        assertTrue(engine.state(t).phase == Phase.AWAKE,
            "sitting still must not be detected as sleep")
    }

    @Test
    fun `the state reports the data age`() {
        val engine = BodyBatteryEngine()
        val t = t0()
        engine.add(Reading(watchTimeMs = t, heartRate = 70.0, activity = 1.0), t)
        assertTrue(engine.state(t + 30_000).dataReceived,
            "30 s old data must be fresh")
        assertTrue(!engine.state(t + 40 * 60_000L).dataReceived,
            "40 min without data must be flagged as stale")
    }

    @Test
    fun `walking strain is clearly higher than at rest`() {
        val repos = BodyBatteryEngine()
        var t = t0()
        repeat(60) { repos.add(Reading(t, 65.0, emptyList(), 0.1), t); t += 10_000 }
        val cRepos = repos.state().strain

        val marche = BodyBatteryEngine()
        t = t0()
        repeat(60) { marche.add(Reading(t, 100.0, emptyList(), 1.2), t); t += 10_000 }
        val cMarche = marche.state().strain

        assertTrue(cRepos < 15.0, "at rest the strain must stay low ($cRepos)")
        assertTrue(cMarche > 50.0, "while walking the strain must rise ($cMarche)")
    }
}
