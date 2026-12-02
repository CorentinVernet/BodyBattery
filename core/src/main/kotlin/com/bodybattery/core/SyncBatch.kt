package com.bodybattery.core

/**
 * Places a batch of readings on the phone clock.
 *
 * The watch measures continuously but only syncs every so often, so a batch can
 * carry two hours of readings that all arrive within a second. Applying them at
 * their arrival time would collapse them: the engine integrates over the time
 * between two calls, and would see a few milliseconds instead of five minutes.
 *
 * Each reading is therefore put back at its **real** instant: the newest is
 * anchored at the arrival, and the older ones are moved back by the spacing the
 * watch itself measured. Only the *durations* come from the watch; the time base
 * stays the phone's clock, as the model requires.
 *
 * Duplicates (a batch replayed after a failed acknowledgment) are dropped, the
 * order never goes backwards, and nothing is placed before [notBeforeMs], which
 * is what makes the replay idempotent across two batches.
 */
object SyncBatch {

    data class Placed(val reading: Reading, val tMs: Long)

    fun place(
        readings: List<Reading>,
        newestAtMs: Long,
        notBeforeMs: Long = 0L,
    ): List<Placed> {
        // Only a positive watch time is required. In particular the newest
        // reading must **not** be compared with [newestAtMs]: the watch and the
        // phone have different clocks, and a watch running a couple of seconds
        // ahead used to have its latest reading dropped — one reading lost out
        // of every batch, silently.
        val sorted = readings
            .filter { it.watchTimeMs > 0L }
            .sortedBy { it.watchTimeMs }
        if (sorted.isEmpty()) return emptyList()

        val newestWatch = sorted.last().watchTimeMs
        val placed = ArrayList<Placed>(sorted.size)
        var previousWatch = Long.MIN_VALUE
        var previousPhone = Long.MIN_VALUE

        for (reading in sorted) {
            // The same reading twice: the second one is a replay, not a measure.
            if (reading.watchTimeMs == previousWatch) continue

            var t = newestAtMs - (newestWatch - reading.watchTimeMs)
            if (notBeforeMs > 0L && t < notBeforeMs) t = notBeforeMs
            // Never in the past relative to the previous one, and never twice at
            // the same instant: the engine must see a positive dt to integrate.
            if (previousPhone != Long.MIN_VALUE && t <= previousPhone) t = previousPhone + 1_000L
            if (t > newestAtMs) t = newestAtMs

            placed += Placed(reading, t)
            previousWatch = reading.watchTimeMs
            previousPhone = t
        }
        return placed
    }
}