package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The phone applies a night the watch detected, instead of inferring it from the
 * stream. The recharge must be the same model, integrated once.
 */
class NightReportTest {

    @Test
    fun `a reported night recharges the gauge and records its duration`() {
        val engine = BodyBatteryEngine(selfDetectSleep = false)
        val start = 1_000_000_000_000L
        engine.add(Reading(start, heartRate = 70.0, activity = 0.2), start)
        engine.restore(30.0, start)

        val end = start + 8 * 3_600_000L
        engine.applyNight(
            SleepReport(start, end, durationMin = 8.0 * 60.0, quality = 1.0),
            end,
        )

        val state = engine.state(end)
        assertTrue(
            state.level > 80.0,
            "eight hours must recharge the gauge (level=${state.level})",
        )
        assertEquals(8.0, state.sleepHours, 0.01)
        assertEquals(1.0, state.sleepQuality, 0.01)
    }

    @Test
    fun `without self detection a still stream does not open a night`() {
        val engine = BodyBatteryEngine(selfDetectSleep = false)
        var t = 1_000_000_000_000L
        engine.add(Reading(t, heartRate = 60.0, activity = 0.03), t)
        repeat(180) {
            t += 60_000
            engine.add(Reading(t, heartRate = 60.0, activity = 0.03), t)
        }

        assertEquals(Phase.AWAKE, engine.state(t).phase)
        assertEquals(0.0, engine.state(t).sleepHours, 0.01)
    }
}