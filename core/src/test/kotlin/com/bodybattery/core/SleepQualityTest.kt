package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The level on waking must reflect the quality of the night.
 *
 * This is the model's functional requirement: a good night must let you
 * start near 100 %, a bad night clearly below. Without the
 * ceiling tied to quality, a night long enough always ended up
 * saturating at 100 — the gauge could then no longer tell anything apart.
 */
class QualiteSommeilTest {

    private fun t0(): Long {
        val c = java.util.Calendar.getInstance()
        c.set(2026, java.util.Calendar.MARCH, 1, 0, 0, 0)
        c.set(java.util.Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    /**
     * Plays one full night, then returns the level on waking.
     *
     * @param heuresSommeil duration of the night.
     * @param rmssd night HRV value: high = good recovery.
     * @param niveauCoucher level at bedtime.
     */
    private fun simulerNuit(
        heuresSommeil: Double,
        rmssd: Double,
        niveauCoucher: Double,
        temperature: Double = Double.NaN,
    ): Double {
        val engine = BodyBatteryEngine()
        var t = t0()

        // We force the starting level so that every case starts from the same
        // point, otherwise we are not comparing like with like.
        engine.add(Reading(t, heartRate = 70.0, activity = 0.2), t)
        engine.restore(niveauCoucher, t)
        t += 10_000

        // Night: still, low heart rate, controlled HRV.
        val fin = t + (heuresSommeil * 3600_000).toLong()
        while (t < fin) {
            val rr = List(12) { 60000.0 / 52.0 }
            engine.add(
                Reading(
                    watchTimeMs = t,
                    heartRate = 52.0,
                    rr = rr,
                    activity = 0.03,
                    skinTemperature = temperature,
                ),
                t,
            )
            t += 60_000
        }
        return engine.state(t).level
    }

    @Test
    fun `a full restful night approaches 100 percent`() {
        // From 30 % at bedtime: 9 h of good sleep must bring the
        // gauge back up very high, without necessarily saturating it (a real waking is rarely at 100).
        val huit = simulerNuit(heuresSommeil = 8.0, rmssd = 70.0, niveauCoucher = 30.0)
        val neuf = simulerNuit(heuresSommeil = 9.0, rmssd = 70.0, niveauCoucher = 30.0)
        assertTrue(
            neuf >= 95.0,
            "after 9 h of sleep, the gauge should come close to 100 (got $neuf)",
        )
        assertTrue(
            huit in 85.0..100.0,
            "after 8 h, the gauge should be high (got $huit)",
        )
    }

    @Test
    fun `a short night leaves the gauge clearly lower`() {
        val bonne = simulerNuit(heuresSommeil = 8.0, rmssd = 70.0, niveauCoucher = 35.0)
        val courte = simulerNuit(heuresSommeil = 4.0, rmssd = 70.0, niveauCoucher = 35.0)
        assertTrue(
            courte < bonne - 15.0,
            "4 h of sleep must leave at least 15 points less " +
                "than 8 h (4 h=$courte, 8 h=$bonne)",
        )
    }

    @Test
    fun `a very short night does not fall below the floor`() {
        val level = simulerNuit(heuresSommeil = 3.0, rmssd = 70.0, niveauCoucher = 35.0)
        val settings = Settings()
        assertTrue(
            level >= settings.minNightCeiling - 1.0,
            "even after 3 h, the gauge must stay above the floor " +
                "($level vs ${settings.minNightCeiling})",
        )
    }

    @Test
    fun `a bad night then a good night raise the gauge`() {
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 70.0, activity = 0.2), t)
        engine.restore(30.0, t)

        // 3 h night.
        repeat(180) {
            t += 60_000
            engine.add(Reading(t, heartRate = 52.0, rr = List(12) { 1150.0 }, activity = 0.03), t)
        }
        val apresMauvaise = engine.state(t).level

        // Brief day, then a 9 h night.
        repeat(120) {
            t += 60_000
            engine.add(Reading(t, heartRate = 70.0, activity = 0.2), t)
        }
        repeat(540) {
            t += 60_000
            engine.add(Reading(t, heartRate = 52.0, rr = List(12) { 1150.0 }, activity = 0.03), t)
        }
        val apresBonne = engine.state(t).level

        assertTrue(
            apresBonne > apresMauvaise,
            "a 9 h night must raise the gauge compared with a 3 h night " +
                "($apresBonne vs $apresMauvaise)",
        )
    }

    @Test
    fun `sleep quality is exposed in the state`() {
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 70.0, activity = 0.2), t)
        repeat(60) {
            t += 60_000
            engine.add(Reading(t, heartRate = 52.0, activity = 0.03), t)
        }
        val e = engine.state(t)
        assertTrue(e.phase == Phase.ASLEEP, "sleep should be detected")
        assertTrue(
            e.sleepQuality in 0.0..1.0,
            "sleep quality must be normalized (got ${e.sleepQuality})",
        )
        assertTrue(
            e.sleepHours > 0.0,
            "the duration of the night must be reported (got ${e.sleepHours})",
        )
    }

    @Test
    fun `night duration stays displayable after waking`() {
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 70.0, activity = 0.2), t)
        t += 60_000

        // 7 h night.
        repeat(420) {
            engine.add(Reading(t, heartRate = 52.0, rr = List(12) { 1150.0 }, activity = 0.03), t)
            t += 60_000
        }
        val during = engine.state(t).sleepHours

        // Waking up: clear movement and heart rate rising again.
        repeat(20) {
            engine.add(Reading(t, heartRate = 85.0, activity = 1.5), t)
            t += 60_000
        }
        val after = engine.state(t)

        assertTrue(after.phase == Phase.AWAKE, "waking should be detected")
        assertTrue(
            during > 6.0,
            "during the night, the duration must be ~7 h (got $during)",
        )
        assertTrue(
            after.sleepHours > 6.0,
            "after waking, the duration of the last night must stay displayable " +
                "(got ${after.sleepHours}) — otherwise the screen reports « 0 h 00 »",
        )
    }

    @Test
    fun `a silent watch does not keep a stale heart rate driving the strain`() {
        // The journal showed "hr=0.0 worn=false strain=30.4" for hours: the last
        // heart rate kept feeding the strain, draining 3.6 points an hour while
        // nobody was even wearing the watch.
        val engine = BodyBatteryEngine()
        var t = t0()
        // A real sample first, so there is something stale to hold on to.
        engine.add(Reading(t, heartRate = 95.0, activity = 1.2), t)
        t += 60_000

        repeat(180) {
            engine.add(
                Reading(t, heartRate = 0.0, activity = 0.03, watchWorn = false),
                t,
            )
            t += 60_000
        }
        val state = engine.state(t)
        assertTrue(
            state.strain < 12.0,
            "with no heart rate and no movement the strain must fall back to the " +
                "movement floor (got ${state.strain})",
        )
        assertTrue(
            state.heartRate == 0.0,
            "the stale heart rate must be dropped (got ${state.heartRate})",
        )
    }

    @Test
    fun `a still watch reporting no heart rate does not start a night`() {
        // The journal showed a bogus "woke up after 0.5 h" while the watch was on
        // a table: it reported itself as worn, but with no heart rate at all.
        // Stillness alone is not sleep.
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 70.0, activity = 0.2, watchWorn = true), t)
        t += 60_000

        repeat(120) {
            engine.add(
                Reading(t, heartRate = 0.0, activity = 0.0, watchWorn = true),
                t,
            )
            t += 60_000
        }
        val state = engine.state(t)
        assertTrue(
            state.phase == Phase.AWAKE,
            "with no heart-rate sample at all, a still watch must not be asleep",
        )
        assertTrue(
            state.sleepHours < 0.5,
            "no night should be recorded (got ${state.sleepHours} h)",
        )
    }

    @Test
    fun `a watch left off the wrist does not count as a night`() {
        // Reproduces the real failure: the watch sat on its charger for days, was
        // taken for sleeping the whole time, and the screen ended up reporting
        // 51 hours of sleep on a gauge stuck at 0 %.
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 70.0, activity = 0.2, watchWorn = true), t)
        t += 60_000

        // Three days "off the wrist": no movement, no heart rate.
        repeat(3 * 24 * 60) {
            engine.add(
                Reading(t, heartRate = 0.0, activity = 0.0, watchWorn = false),
                t,
            )
            t += 60_000
        }
        val state = engine.state(t)
        assertTrue(
            state.phase == Phase.AWAKE,
            "a watch that is not worn must never count as sleeping",
        )
        assertTrue(
            state.sleepHours < 1.0,
            "no night should be recorded while off the wrist (got ${state.sleepHours} h)",
        )
    }

    @Test
    fun `a night never exceeds sixteen hours`() {
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 70.0, activity = 0.2), t)
        t += 60_000

        // Fifty hours of plausible sleep: still, low heart rate, watch worn.
        repeat(50 * 60) {
            engine.add(Reading(t, heartRate = 52.0, activity = 0.02), t)
            t += 60_000
        }
        val state = engine.state(t)
        assertTrue(
            state.sleepHours <= BodyBatteryEngine.MAX_NIGHT_HOURS + 0.1,
            "the night must be capped at ${BodyBatteryEngine.MAX_NIGHT_HOURS} h " +
                "(got ${state.sleepHours})",
        )
    }

    @Test
    fun `a restart in the middle of the night keeps the night counting`() {
        // Reproduces what happened for real: the phone service was killed during
        // the night, and the next morning the screen announced two hours of sleep
        // instead of the whole night.
        val first = BodyBatteryEngine()
        var t = t0()
        first.add(Reading(t, heartRate = 70.0, activity = 0.2), t)
        t += 60_000

        // Four hours of sleep, then the process dies.
        repeat(240) {
            first.add(Reading(t, heartRate = 52.0, rr = List(12) { 1150.0 }, activity = 0.03), t)
            t += 60_000
        }
        val snapshot = first.sleepSnapshot()
        assertTrue(snapshot.asleep, "the engine should be asleep before the restart")
        assertTrue(
            snapshot.startMs > 0L,
            "the moment sleep started must be part of the snapshot",
        )

        // New process: same clock, restored sleep state.
        val second = BodyBatteryEngine()
        second.restore(first.state(t).level, t)
        second.restoreSleep(snapshot)

        val restored = second.state(t)
        assertTrue(
            restored.phase == Phase.ASLEEP,
            "the restored engine must still consider itself asleep",
        )
        assertTrue(
            restored.sleepHours > 3.5,
            "the night must keep its four hours after the restart " +
                "(got ${restored.sleepHours}) — otherwise the morning reports a fraction",
        )

        // Two more hours finish the night.
        repeat(120) {
            second.add(Reading(t, heartRate = 52.0, rr = List(12) { 1150.0 }, activity = 0.03), t)
            t += 60_000
        }
        assertTrue(
            second.state(t).sleepHours > 5.5,
            "the night should reach about six hours in total",
        )
    }
}
