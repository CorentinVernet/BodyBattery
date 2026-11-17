package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The app must work **with no configuration at all**: someone who
 * installs it knows neither their resting heart rate nor their max heart rate.
 *
 * These tests lock that property in: the default settings must be
 * generic, and the engine must learn what it is missing from the readings.
 */
class AutoCalibrationTest {

    private fun t0(): Long {
        val c = java.util.Calendar.getInstance()
        c.set(2026, java.util.Calendar.JUNE, 1, 0, 0, 0)
        c.set(java.util.Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    @Test
    fun `default settings contain no personal value`() {
        val settings = Settings()
        assertTrue(settings.restingHeartRate == 0.0, "the resting heart rate must be auto by default")
        assertTrue(settings.maxHeartRate == 0.0, "the max heart rate must be auto by default")
        assertTrue(settings.age in 18..80, "the default age must be neutral (${settings.age})")
        assertTrue(!settings.restingHeartRateProvided, "no resting heart rate may be imposed")
        assertTrue(!settings.maxHeartRateProvided, "no max heart rate may be imposed")
    }

    @Test
    fun `max heart rate is estimated from age when not provided`() {
        val settings = Settings(age = 40)
        assertTrue(
            kotlin.math.abs(settings.estimatedMaxHeartRate - 180.0) < 0.01,
            "220 − 40 = 180 (got ${settings.estimatedMaxHeartRate})",
        )
        val fournie = Settings(maxHeartRate = 195.0)
        assertTrue(fournie.maxHeartRateProvided, "an explicit max heart rate must be kept")
    }

    @Test
    fun `resting heart rate is learned from the readings`() {
        val engine = BodyBatteryEngine(Settings())
        var t = t0()
        // Strict rest at 48 bpm, with a few higher readings.
        repeat(600) { i ->
            val heartRate = if (i % 50 == 0) 80.0 else 48.0
            engine.add(Reading(t, heartRate = heartRate, activity = 0.05), t)
            t += 60_000
        }
        val apprise = engine.effectiveRestingHeartRate
        assertTrue(
            apprise < 55.0,
            "after 10 h of rest at 48 bpm, the learned resting heart rate must approach it " +
                "(got $apprise)",
        )
    }

    @Test
    fun `an outlying value does not spoil the learned resting heart rate`() {
        val engine = BodyBatteryEngine(Settings())
        var t = t0()
        repeat(300) {
            engine.add(Reading(t, heartRate = 60.0, activity = 0.05), t)
            t += 60_000
        }
        val before = engine.effectiveRestingHeartRate
        // An obviously wrong reading: the sensor drops out.
        engine.add(Reading(t, heartRate = 12.0, activity = 0.05), t)
        t += 60_000
        val after = engine.effectiveRestingHeartRate
        assertTrue(
            after > 40.0,
            "a heart rate of 12 bpm must be ignored as an artifact (got $after, before $before)",
        )
    }

    @Test
    fun `strain stays usable with no calibration at all`() {
        // No provided value: we check that rest and walking remain
        // distinguishable, so the gauge is meaningful from the very first day.
        val repos = BodyBatteryEngine(Settings())
        var t = t0()
        repeat(120) {
            repos.add(Reading(t, heartRate = 58.0, activity = 0.08), t)
            t += 60_000
        }
        val cRepos = repos.state(t).strain

        val marche = BodyBatteryEngine(Settings())
        t = t0()
        repeat(120) {
            marche.add(Reading(t, heartRate = 105.0, activity = 1.3), t)
            t += 60_000
        }
        val cMarche = marche.state(t).strain

        assertTrue(cRepos < 20.0, "at rest the strain must stay low ($cRepos)")
        assertTrue(cMarche > 45.0, "while walking the strain must rise ($cMarche)")
    }

    @Test
    fun `settings update without losing the gauge state`() {
        val engine = BodyBatteryEngine(Settings(age = 30))
        var t = t0()
        repeat(120) {
            engine.add(Reading(t, heartRate = 70.0, activity = 0.3), t)
            t += 60_000
        }
        val niveauAvant = engine.state(t).level

        engine.updateSettings(Settings(age = 45, maxHeartRate = 180.0, drainPerHour = 3.0))
        val niveauApres = engine.state(t).level

        assertTrue(
            kotlin.math.abs(niveauApres - niveauAvant) < 0.001,
            "changing settings must not reset the gauge " +
                "($niveauAvant -> $niveauApres)",
        )
        assertTrue(
            kotlin.math.abs(engine.effectiveMaxHeartRate - 180.0) < 0.01,
            "the new max heart rate must be taken into account",
        )
    }
}