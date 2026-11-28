package com.bodybattery.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reproduces what the phone's own journal showed over five nights.
 *
 * The journal is the ground truth here: it recorded a sleeping heart rate of
 * 57-70 bpm, a single off-wrist reading in the middle of the night, nights
 * detected for only an hour, and — worst of all — readings nine minutes apart
 * while the watch dozed. Every one of those properties is encoded below, so the
 * gauge can no longer silently stop recharging.
 */
class DetectionSommeilTest {

    /**
     * Arbitrary synthetic clock. Only the deltas between readings matter, so
     * this test never carries a real date or a clock hour.
     */
    private fun t0(): Long = SYNTHETIC_BASE_MS

    /**
     * A realistic night.
     *
     * @param pasMin minutes between two readings.
     * @param hUneOffWrist reading index reported as off the wrist, -1 for none.
     */
    private fun nuit(
        heures: Double = 8.0,
        niveauDepart: Double = 20.0,
        pasMin: Double = 1.0,
        hUneOffWrist: Int = -1,
    ): Pair<BodyBatteryEngine, Long> {
        val engine = BodyBatteryEngine()
        var t = t0()

        // Awake reading before the night: moving.
        engine.add(Reading(t, heartRate = 72.0, activity = 0.3), t)
        engine.restore(niveauDepart, t)
        t += (pasMin * 60_000).toLong()

        val total = ((heures * 60) / pasMin).toInt()
        for (i in 0 until total) {
            // Real sleeping heart rate from the journal: 58-67, never "below 62".
            engine.add(
                Reading(
                    watchTimeMs = t,
                    heartRate = 58.0 + (i % 10),
                    activity = if (i % 7 == 0) 0.05 else 0.03,
                    watchWorn = i != hUneOffWrist,
                    durationS = pasMin * 60.0,
                ),
                t,
            )
            t += (pasMin * 60_000).toLong()
        }
        return engine to t
    }

    @Test
    fun `a sleeping heart rate of sixty to seventy still opens the night`() {
        // The absolute 62 bpm threshold used to count this as activity: the night
        // never opened and the gauge drained for days without ever recharging.
        val (engine, t) = nuit()
        val state = engine.state(t)
        assertEquals(Phase.ASLEEP, state.phase, "a night at 58-67 bpm must be sleep")
        assertTrue(
            state.sleepHours > 7.0,
            "the whole night must be counted (got ${state.sleepHours} h)",
        )
        assertTrue(
            state.level > 70.0,
            "eight hours of sleep must recharge the gauge (level=${state.level})",
        )
    }

    @Test
    fun `one off-wrist reading does not cut the night short`() {
        // The journal shows « Réveil après 1,0 h » because a single reading
        // reported OFF_BODY while the heart rate was 62 bpm — a worn watch, in
        // other words.
        val (engine, t) = nuit(hUneOffWrist = 180)
        val state = engine.state(t)
        assertEquals(Phase.ASLEEP, state.phase, "one off-wrist reading is not a waking")
        assertTrue(
            state.sleepHours > 7.0,
            "the night must keep its duration (got ${state.sleepHours} h)",
        )
    }

    @Test
    fun `sparse readings five minutes apart still recharge the night`() {
        // The watch dozes at night: the journal shows readings nine minutes
        // apart. The engine used to integrate at most two minutes per reading,
        // so a whole night recharged for barely two hours.
        val (engine, t) = nuit(pasMin = 9.0)
        val state = engine.state(t)
        assertEquals(Phase.ASLEEP, state.phase, "sparse readings are still sleep")
        assertTrue(
            state.level > 65.0,
            "the night must recharge despite the gaps (level=${state.level})",
        )
    }

    @Test
    fun `a single high heart-rate sample does not wake the night`() {
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 72.0, activity = 0.3), t)
        t += 60_000
        repeat(120) {
            engine.add(Reading(t, heartRate = 60.0, activity = 0.03), t)
            t += 60_000
        }
        assertEquals(Phase.ASLEEP, engine.state(t).phase, "the night should be open")

        // One noisy optical sample, then back to sleep: not a waking.
        engine.add(Reading(t, heartRate = 90.0, activity = 0.03), t)
        t += 60_000
        engine.add(Reading(t, heartRate = 60.0, activity = 0.03), t)
        t += 60_000
        assertEquals(
            Phase.ASLEEP,
            engine.state(t).phase,
            "one noisy optical sample must not be treated as a waking",
        )
    }

    @Test
    fun `a high heart rate that lasts wakes the night`() {
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 72.0, activity = 0.3), t)
        t += 60_000
        repeat(120) {
            engine.add(Reading(t, heartRate = 60.0, activity = 0.03), t)
            t += 60_000
        }
        assertEquals(Phase.ASLEEP, engine.state(t).phase, "the night should be open")

        // Heart rate climbs and stays up for ten minutes: a real waking.
        repeat(10) {
            engine.add(Reading(t, heartRate = 90.0, activity = 0.03), t)
            t += 60_000
        }
        assertEquals(
            Phase.AWAKE,
            engine.state(t).phase,
            "a heart rate that stays high is a real waking",
        )
    }

    @Test
    fun `three off-wrist readings in a row close the night`() {
        val engine = BodyBatteryEngine()
        var t = t0()
        engine.add(Reading(t, heartRate = 70.0, activity = 0.3), t)
        t += 60_000
        // Two hours of sleep.
        repeat(120) {
            engine.add(Reading(t, heartRate = 60.0, activity = 0.03), t)
            t += 60_000
        }
        assertEquals(Phase.ASLEEP, engine.state(t).phase, "the night should be open")

        // The watch comes off: the night must close, but not on the first sample.
        repeat(3) {
            engine.add(Reading(t, heartRate = 0.0, activity = 0.0, watchWorn = false), t)
            t += 60_000
        }
        val state = engine.state(t)
        assertEquals(Phase.AWAKE, state.phase, "the night must close off the wrist")
        assertTrue(
            state.sleepHours > 1.0,
            "the night that just ended must stay displayable (got ${state.sleepHours} h)",
        )
    }

    /**
     * A **real** night as the phone's journal recorded it, expressed only as
     * offsets: `minutesSinceFirstReading;heartRate;activity;worn`.
     *
     * This is the sequence that the app got wrong: a sleeping heart rate of
     * 58-72 bpm, a turn-over every twenty to thirty minutes, one off-wrist
     * reading in the middle of the night, and the night reported as barely an
     * hour. No date and no clock hour is involved: only relative durations.
     */
    @Test
    fun `the real journal night opens and lasts`() {
        val engine = BodyBatteryEngine()
        val start = t0()
        var levelSet = false
        var lastQuiet: BatteryState? = null
        var afterMovement: BatteryState? = null

        for (token in RECORDED_NIGHT.trim().split(Regex("\\s+"))) {
            val (off, hr, act, worn) = token.split(";")
            val offsetMin = off.toDouble()
            val ms = start + (offsetMin * 60_000).toLong()
            engine.add(
                Reading(
                    watchTimeMs = ms,
                    heartRate = hr.toDouble(),
                    activity = act.toDouble(),
                    watchWorn = worn == "1",
                ),
                ms,
            )
            if (!levelSet) {
                engine.restore(40.0, ms)
                levelSet = true
            }
            // The last quiet reading, just before the strong movement at the end.
            if (abs(offsetMin - LAST_QUIET_MIN) < EPSILON_MIN) lastQuiet = engine.state(ms)
            if (abs(offsetMin - LAST_READING_MIN) < EPSILON_MIN) afterMovement = engine.state(ms)
        }

        val night = requireNotNull(lastQuiet)
        assertEquals(
            Phase.ASLEEP,
            night.phase,
            "the last quiet reading of the recording must be sleep",
        )
        assertTrue(
            night.sleepHours in 6.0..8.0,
            "the recorded night must last between six and eight hours " +
                "(got ${night.sleepHours} h)",
        )
        assertTrue(
            night.level > 55.0,
            "the night must have recharged the gauge (level=${night.level})",
        )
        val waking = requireNotNull(afterMovement)
        assertEquals(
            Phase.AWAKE,
            waking.phase,
            "the strong movement ${"%.1f".format(LAST_READING_MIN - LAST_QUIET_MIN)} " +
                "minutes after the last quiet reading must be a waking",
        )
    }

    private companion object {
        /** Any positive instant works: only the deltas are asserted on. */
        const val SYNTHETIC_BASE_MS = 1_000_000_000_000L

        /** Offsets, in minutes from the first reading of the recording. */
        const val LAST_QUIET_MIN = 449.5
        const val LAST_READING_MIN = 459.9
        const val EPSILON_MIN = 1e-6

        val RECORDED_NIGHT = """
            0.0;83.9;0.610;1 11.2;88.0;0.610;1 11.3;88.0;0.050;1 31.1;88.0;0.050;1
            31.1;75.3;0.877;1 54.9;73.5;0.039;1 77.8;74.0;0.548;1 100.1;69.6;0.432;1
            130.5;71.8;0.037;1 159.7;70.3;0.581;1 161.7;72.0;0.576;1 176.7;63.8;0.052;1
            197.4;63.9;0.200;1 197.6;58.0;0.200;1 226.2;67.2;0.312;1 262.2;61.5;0.033;1
            293.4;62.1;0.039;0 293.5;0.0;0.039;0 313.1;66.1;0.335;1 349.8;62.1;0.245;1
            362.2;57.0;0.118;1 363.8;57.0;0.281;1 380.3;57.0;0.192;1 406.5;64.9;0.067;1
            420.6;66.8;0.064;1 420.8;60.0;0.064;1 421.3;60.0;0.064;1 421.8;60.0;0.064;1
            422.3;60.0;0.064;1 422.8;60.0;0.060;1 423.3;60.0;0.060;1 424.1;60.0;0.064;1
            424.2;60.0;0.038;1 424.7;60.0;0.038;1 449.5;61.9;0.045;1 449.6;66.0;0.045;1
            450.3;66.0;0.045;1 451.5;66.0;0.060;1 452.2;66.0;0.060;1 454.7;66.0;0.045;1
            454.8;109.3;1.456;1 455.4;98.0;1.456;1 459.2;98.0;1.456;1 459.9;98.0;1.701;1
        """.trimIndent()
    }
}