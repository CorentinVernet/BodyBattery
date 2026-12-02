package com.bodybattery.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A batch arrives all at once but was measured over hours: every reading keeps
 * its real instant, and the whole replay is idempotent.
 */
class SyncBatchTest {

    private val now = 1_700_000_000_000L

    private fun reading(watchTimeMs: Long, activity: Double = 0.2) = Reading(
        watchTimeMs = watchTimeMs,
        heartRate = 60.0,
        activity = activity,
    )

    @Test
    fun `a batch keeps the spacing the watch measured`() {
        val start = now - 10 * 60_000L
        val batch = listOf(
            reading(start),
            reading(start + 5 * 60_000L),
            reading(start + 10 * 60_000L),
        )

        val placed = SyncBatch.place(batch, newestAtMs = now)

        assertEquals(3, placed.size)
        assertEquals(start, placed[0].tMs)
        assertEquals(start + 5 * 60_000L, placed[1].tMs)
        assertEquals(now, placed[2].tMs, "the newest reading is anchored at the arrival")
    }

    @Test
    fun `the gap seen by the engine is the real one`() {
        val batch = listOf(
            reading(now - 4 * 60_000L),
            reading(now - 2 * 60_000L),
            reading(now),
        )
        val placed = SyncBatch.place(batch, newestAtMs = now)

        val gaps = placed.zipWithNext { a, b -> (b.tMs - a.tMs) / 60_000.0 }
        assertTrue(gaps.all { it in 1.9..2.1 }, "each step must be about two minutes (got $gaps)")
    }

    @Test
    fun `the order of arrival does not matter`() {
        val batch = listOf(
            reading(now),
            reading(now - 3 * 60_000L),
            reading(now - 6 * 60_000L),
        )
        val placed = SyncBatch.place(batch, newestAtMs = now)
        assertEquals(listOf(now - 6 * 60_000L, now - 3 * 60_000L, now), placed.map { it.tMs })
    }

    @Test
    fun `a replayed reading is not counted twice`() {
        val batch = listOf(
            reading(now - 5 * 60_000L),
            reading(now - 5 * 60_000L),
            reading(now),
        )
        val placed = SyncBatch.place(batch, newestAtMs = now)
        assertEquals(2, placed.size, "the same watch timestamp must appear once")
    }

    @Test
    fun `nothing is placed before the given instant`() {
        val lastApplied = now - 60_000L
        val batch = listOf(
            reading(now - 20 * 60_000L),
            reading(now - 10 * 60_000L),
            reading(now),
        )
        val placed = SyncBatch.place(batch, newestAtMs = now, notBeforeMs = lastApplied)

        assertTrue(
            placed.all { it.tMs >= lastApplied },
            "a replay must not go back in time (got ${placed.map { it.tMs }})",
        )
        assertTrue(placed[0].tMs < placed[1].tMs, "the order must stay strict")
    }

    @Test
    fun `a single reading is applied at the arrival`() {
        val placed = SyncBatch.place(listOf(reading(now - 1_000L)), newestAtMs = now)
        assertEquals(1, placed.size)
        assertEquals(now, placed.first().tMs)
    }

    @Test
    fun `a watch clock running ahead does not lose the newest reading`() {
        // The two clocks are not the same clock: the watch can be a few seconds
        // ahead. The newest reading must still be kept — it used to be dropped,
        // which lost one reading out of every batch without any trace.
        val batch = listOf(
            reading(now - 60_000L),
            reading(now + 2_000L),
        )
        val placed = SyncBatch.place(batch, newestAtMs = now)
        assertEquals(2, placed.size, "a slightly ahead watch clock must not drop a reading")
        assertEquals(now - 62_000L, placed[0].tMs)
        assertEquals(now, placed[1].tMs)
    }

    @Test
    fun `an empty batch places nothing`() {
        assertTrue(SyncBatch.place(emptyList(), newestAtMs = now).isEmpty())
    }
}