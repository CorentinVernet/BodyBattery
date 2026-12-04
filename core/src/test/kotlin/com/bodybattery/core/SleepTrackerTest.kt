package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The night is detected on the watch, so it can be reported once at waking.
 * These tests replay a real recorded night and cover the failures that used to
 * close it after an hour.
 */
class SleepTrackerTest {

    private val base = 1_000_000_000_000L

    private fun sample(
        offsetMin: Double,
        heartRate: Double,
        activity: Double,
        worn: Boolean = true,
    ) = SleepTracker.Sample(
        tMs = base + (offsetMin * 60_000).toLong(),
        heartRate = heartRate,
        activity = activity,
        worn = worn,
    )

    /** Feeds calm minutes until a night opens, and returns the next offset. */
    private fun openNight(tracker: SleepTracker, startMin: Double = 0.0): Double {
        var minute = startMin
        repeat(70) {
            tracker.add(sample(minute, 60.0, 0.03))
            minute += 1.0
        }
        assertTrue(tracker.isAsleep(), "the night should be open after 70 calm minutes")
        return minute
    }

    @Test
    fun `the recorded night is detected as about seven hours`() {
        val tracker = SleepTracker()
        var report: SleepReport? = null
        for (token in RecordedNight.DATA.split(Regex("\\s+"))) {
            val (off, hr, act, worn) = token.split(";")
            report = tracker.add(
                sample(off.toDouble(), hr.toDouble(), act.toDouble(), worn == "1"),
            ) ?: report
        }

        val night = assertNotNull(report, "the recorded night must be reported")
        assertTrue(
            night.durationHours in 6.0..8.5,
            "the night must last about seven hours (got ${night.durationHours} h)",
        )
        assertTrue(night.quality >= 0.9, "a seven-hour night is a good night")
        assertFalse(tracker.isAsleep(), "the tracker must be awake after the report")
    }

    @Test
    fun `a brief turn-over does not end the night`() {
        val tracker = SleepTracker()
        val minute = openNight(tracker)

        tracker.add(sample(minute, 62.0, 0.5))
        repeat(20) { index -> tracker.add(sample(minute + 2 + index, 61.0, 0.03)) }

        assertTrue(tracker.isAsleep(), "a turn-over is not a waking")
    }

    @Test
    fun `two strong movements end the night`() {
        val tracker = SleepTracker()
        val minute = openNight(tracker)

        assertNull(tracker.add(sample(minute, 70.0, 1.8)), "one strong movement is not enough")
        val report = tracker.add(sample(minute + 5, 90.0, 1.9))

        assertNotNull(report, "two strong movements in a row must wake the night")
        assertTrue(report.durationMin >= 60.0, "the night must keep its duration")
    }

    @Test
    fun `a long removal from the wrist ends the night`() {
        val tracker = SleepTracker()
        val minute = openNight(tracker)

        var report: SleepReport? = null
        for (offset in 0..25) {
            report = tracker.add(sample(minute + offset, 0.0, 0.0, worn = false)) ?: report
        }

        assertNotNull(report, "the night must close after twenty minutes off the wrist")
    }

    @Test
    fun `no heart rate means no night`() {
        val tracker = SleepTracker()
        repeat(120) { index -> tracker.add(sample(index.toDouble(), 0.0, 0.0)) }
        assertFalse(tracker.isAsleep(), "stillness without a heart rate is not sleep")
    }

    @Test
    fun `a night never exceeds sixteen hours`() {
        val tracker = SleepTracker()
        var report: SleepReport? = null
        for (minute in 0..(17 * 60)) {
            report = tracker.add(sample(minute.toDouble(), 60.0, 0.03)) ?: report
            if (report != null) break
        }

        val night = assertNotNull(report, "the cap must produce a report")
        assertTrue(
            night.durationMin <= 16.0 * 60.0 + 1.0,
            "the night must be capped (got ${night.durationMin} min)",
        )
    }

    @Test
    fun `the tracker state survives a snapshot and restore`() {
        val tracker = SleepTracker()
        val minute = openNight(tracker)

        val restoredState = assertNotNull(
            SleepTrackerState.fromJson(tracker.snapshot().toJson()),
        )
        val restored = SleepTracker()
        restored.restore(restoredState)
        assertTrue(restored.isAsleep(), "the night must survive the restart")

        assertNull(restored.add(sample(minute + 1, 62.0, 0.03)))
        assertNull(restored.add(sample(minute + 2, 90.0, 1.9)))
        val report = restored.add(sample(minute + 7, 92.0, 1.9))
        assertNotNull(report, "the night must still end after the restore")
        assertTrue(report.durationMin >= 60.0, "the restored night must keep its duration")
        assertTrue(report.quality in 0.30..1.0, "the quality must stay normalised")
    }

    /**
     * A single walking burst ends the night on its own.
     *
     * The watch dozes: at night its readings are 10 to 30 minutes apart, so the
     * pair of strong movements this tracker used to require may never happen.
     * A real morning had walking bursts at 06:37, 07:05 and 07:59, and the night
     * was only closed at 10:26 — four hours of gauge at 0 %.
     */
    @Test
    fun `the waking is dated at the first of the two strong movements`() {
        // The watch dozes: the sample that makes the rule fire can be half an
        // hour after the movement that started the waking. A real night was
        // reported as ten hours for an eight-hour sleep for exactly this reason.
        val tracker = SleepTracker()
        val minute = openNight(tracker)

        assertNull(tracker.add(sample(minute + 30, 80.0, 1.8)))
        val report = tracker.add(sample(minute + 50, 85.0, 1.9))

        val night = assertNotNull(report, "two strong movements must wake the night")
        val firstMovement = base + (minute + 30).toLong() * 60_000L
        assertEquals(
            firstMovement,
            night.endMs,
            "the night must end at the first movement, not at the detection",
        )
        assertTrue(
            night.durationMin in 95.0..105.0,
            "the duration must follow the corrected end (got ${night.durationMin} min)",
        )
        assertEquals(
            night.startMs + (night.durationMin * 60_000L).toLong(),
            night.endMs,
            "start, end and duration must agree",
        )
    }

    @Test
    fun `a removal from the wrist dates the waking when it was removed`() {
        val tracker = SleepTracker()
        val minute = openNight(tracker)

        var report: SleepReport? = null
        for (offset in 0..25) {
            report = tracker.add(sample(minute + offset, 0.0, 0.0, worn = false)) ?: report
        }

        val night = assertNotNull(report, "a long removal must end the night")
        assertEquals(
            base + minute.toLong() * 60_000L,
            night.endMs,
            "the night must end when the watch left the wrist",
        )
    }

    @Test
    fun `one walking burst ends the night at once`() {
        val tracker = SleepTracker()
        val minute = openNight(tracker)

        val report = tracker.add(sample(minute, 70.0, 4.2))

        val night = assertNotNull(report, "walking pace for a whole burst is a waking")
        assertTrue(night.durationMin >= 60.0, "the night must keep its duration")
        assertFalse(tracker.isAsleep(), "the tracker must be awake after the report")
    }

    @Test
    fun `a waking is found even when the watch only reports every 25 minutes`() {
        val tracker = SleepTracker()
        var minute = 0.0
        // Onset: calm, every minute, until the night opens.
        while (!tracker.isAsleep() && minute < 200.0) {
            tracker.add(sample(minute, 60.0, 0.03))
            minute += 1.0
        }
        assertTrue(tracker.isAsleep(), "the night must open first")

        // The night, as the watch really reports it: one sample every 25 min.
        var report: SleepReport? = null
        repeat(12) {
            report = tracker.add(sample(minute, 58.0, 0.03))
            minute += 25.0
        }
        assertNull(report, "a still night must not end on its own")

        // Getting up: a walking burst, 25 minutes after the previous reading.
        report = tracker.add(sample(minute, 82.0, 4.6))
        val night = assertNotNull(
            report,
            "the waking must be detected at the first walking burst, not hours later",
        )
        assertTrue(
            night.durationMin in 200.0..400.0,
            "the night must keep its real length (got ${night.durationMin} min)",
        )
    }
}