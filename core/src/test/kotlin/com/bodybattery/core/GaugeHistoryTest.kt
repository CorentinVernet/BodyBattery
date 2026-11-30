package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The long-term curve: bucketing, retention, day grouping and the backup format.
 *
 * Times are always expressed relative to the start of a local day, so the test
 * does not depend on a date, a time zone or a clock hour.
 */
class GaugeHistoryTest {

    private fun day(n: Int = 0): Long =
        GaugeHistory.dayStartOf(System.currentTimeMillis()) + n * 24L * 3600_000

    private fun hours(dayStart: Long, h: Double): Long = dayStart + (h * 3600_000).toLong()

    @Test
    fun `one point per bucket, the newest wins`() {
        val h = GaugeHistory()
        val t = day() + 10 * 3600_000
        assertTrue(h.add(t, 60.0), "first point of a bucket must be persisted")
        assertTrue(!h.add(t + 60_000, 61.0), "same bucket: nothing new to persist")
        assertTrue(!h.add(t + 4 * 60_000, 62.0), "still the same bucket")

        assertEquals(1, h.points().size)
        assertEquals(62.0, h.points().first().level, 0.001)
    }

    @Test
    fun `a new bucket is appended`() {
        val h = GaugeHistory()
        val t = day() + 10 * 3600_000
        h.add(t, 60.0)
        assertTrue(h.add(t + 5 * 60_000, 61.0))
        assertEquals(2, h.points().size)
        assertEquals(listOf(60.0, 61.0), h.points().map { it.level })
    }

    @Test
    fun `a point older than the last one is ignored`() {
        val h = GaugeHistory()
        val t = day() + 10 * 3600_000
        h.add(t, 60.0)
        assertTrue(!h.add(t - 30 * 60_000, 40.0), "a clock going backwards must not corrupt the curve")
        assertEquals(60.0, h.points().last().level, 0.001)
    }

    @Test
    fun `points out of the retention window are pruned`() {
        val h = GaugeHistory()
        val now = System.currentTimeMillis()
        h.add(now - GaugeHistory.RETENTION_MS - 24 * 3600_000, 50.0)
        h.add(now - 3600_000, 70.0)

        val removed = h.prune(now)
        assertEquals(1, removed)
        assertEquals(1, h.points().size)
        assertEquals(70.0, h.points().first().level, 0.001)
    }

    @Test
    fun `a day summarises its minimum, maximum and last value`() {
        val h = GaugeHistory()
        val d = day()
        h.add(hours(d, 7.0), 40.0)
        h.add(hours(d, 12.0), 80.0)
        h.add(hours(d, 18.0), 55.0)

        val days = h.days(nowMs = hours(d, 20.0), days = 7)
        assertEquals(1, days.size)
        val summary = days.first()
        assertEquals(40.0, summary.minLevel, 0.001)
        assertEquals(80.0, summary.maxLevel, 0.001)
        assertEquals(40.0, summary.firstLevel, 0.001)
        assertEquals(55.0, summary.lastLevel, 0.001)
        assertEquals(3, summary.samples)
        assertNull(summary.night)
    }

    @Test
    fun `two days are returned most recent first`() {
        val h = GaugeHistory()
        val yesterday = day(-1)
        val today = day()
        h.add(hours(yesterday, 20.0), 30.0)
        h.add(hours(today, 8.0), 70.0)

        val days = h.days(nowMs = hours(today, 9.0), days = 7)
        assertEquals(2, days.size)
        assertEquals(today, days[0].dayStartMs)
        assertEquals(yesterday, days[1].dayStartMs)
    }

    @Test
    fun `a night belongs to the day it ended on`() {
        val h = GaugeHistory()
        val d = day()
        h.add(hours(d, 7.0), 72.0)
        val night = NightRecord(endMs = hours(d, 6.5), hours = 7.5, quality = 0.93)

        val days = h.days(nowMs = hours(d, 9.0), days = 7, nights = listOf(night))
        assertEquals(1, days.size)
        assertEquals(7.5, days.first().night?.hours ?: -1.0, 0.001)
        assertEquals(0.93, days.first().night?.quality ?: -1.0, 0.001)
    }

    @Test
    fun `a merge does not duplicate a bucket and keeps the incoming value`() {
        val h = GaugeHistory()
        val t = day() + 8 * 3600_000
        h.add(t, 50.0)
        h.add(t + 60 * 60_000, 55.0)

        val added = h.merge(
            listOf(
                GaugePoint(t + 60_000, 51.0),      // same bucket as the first point
                GaugePoint(t + 2 * 60 * 60_000, 60.0),
            ),
        )
        assertEquals(1, added, "only the really new bucket counts")
        assertEquals(3, h.points().size)
        assertEquals(51.0, h.points().first().level, 0.001)
    }

    @Test
    fun `the json lines round trip`() {
        val h = GaugeHistory()
        val d = day()
        h.add(hours(d, 8.0), 62.5)
        h.add(hours(d, 9.0), 58.25)

        val restored = GaugeHistory.fromJsonLines(h.toJsonLines())
        assertEquals(2, restored.points().size)
        assertEquals(62.5, restored.points()[0].level, 0.001)
        assertEquals(58.25, restored.points()[1].level, 0.001)
        assertEquals(h.points()[0].tMs, restored.points()[0].tMs)
    }

    @Test
    fun `a torn or foreign line is skipped`() {
        val text = """
            {"t":${day() + 3600_000},"l":42.5}
            {"t":not a number
            garbage
            {"l":77.0}
        """.trimIndent()
        val restored = GaugeHistory.fromJsonLines(text)
        assertEquals(1, restored.points().size)
        assertEquals(42.5, restored.points().first().level, 0.001)
    }

    @Test
    fun `replacing everything drops the previous curve`() {
        val h = GaugeHistory()
        h.add(day() + 3600_000, 30.0)
        h.replaceAll(listOf(GaugePoint(day() + 7200_000, 90.0)))
        assertEquals(1, h.points().size)
        assertEquals(90.0, h.points().first().level, 0.001)
    }
}