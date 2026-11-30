package com.bodybattery.core

/**
 * One point of the gauge over time.
 *
 * The history is the long-term memory of the app: the engine only keeps a day
 * in memory, and the journal is a log, not a time series.
 */
data class GaugePoint(val tMs: Long, val level: Double)

/** A night that ended, as detected on the watch and applied by the phone. */
data class NightRecord(val endMs: Long, val hours: Double, val quality: Double)

/** Everything a day holds, for the history screen. */
data class DaySummary(
    /** Local midnight that starts the day. */
    val dayStartMs: Long,
    val minLevel: Double,
    val maxLevel: Double,
    val firstLevel: Double,
    val lastLevel: Double,
    val samples: Int,
    /** Night that ended on this day (the one the person woke from). */
    val night: NightRecord?,
)

/**
 * Long-term gauge history: one point per five-minute bucket, pruned after
 * [retentionMs].
 *
 * Pure Kotlin on purpose: the whole curve, the day grouping and the retention
 * are unit-tested without a device.
 *
 * Two points in the same bucket overwrite each other: the value kept is the last
 * one seen in that bucket, which is what the chart should show.
 */
class GaugeHistory(
    private val bucketMs: Long = BUCKET_MS,
    private val retentionMs: Long = RETENTION_MS,
) {

    private val points = ArrayList<GaugePoint>()
    private var lastBucket = Long.MIN_VALUE

    /** Points, oldest first. */
    fun points(): List<GaugePoint> = points.toList()

    /** Points at or after [sinceMs], oldest first. */
    fun since(sinceMs: Long): List<GaugePoint> =
        points.filter { it.tMs >= sinceMs }

    fun isEmpty(): Boolean = points.isEmpty()

    /**
     * Records a value.
     *
     * @return true when a **new** bucket was created, i.e. when the caller has
     *         something to persist on disk.
     */
    fun add(tMs: Long, level: Double): Boolean {
        if (tMs <= 0L || level.isNaN()) return false
        val value = level.coerceIn(0.0, 100.0)
        val bucket = Math.floorDiv(tMs, bucketMs)
        if (bucket == lastBucket && points.isNotEmpty()) {
            // Same bucket: the newest value wins, and nothing new to persist.
            points[points.size - 1] = GaugePoint(tMs, value)
            return false
        }
        if (bucket < lastBucket) return false          // clock going backwards
        points.add(GaugePoint(tMs, value))
        lastBucket = bucket
        return true
    }

    /** Drops everything older than the retention window; returns how many went. */
    fun prune(nowMs: Long): Int {
        val cutoff = nowMs - retentionMs
        var removed = 0
        while (removed < points.size && points[removed].tMs < cutoff) {
            removed++
        }
        if (removed > 0) {
            points.subList(0, removed).clear()
            lastBucket = points.lastOrNull()?.let { Math.floorDiv(it.tMs, bucketMs) } ?: Long.MIN_VALUE
        }
        return removed
    }

    /**
     * Merges points coming from a backup, without duplicating a bucket.
     *
     * @return how many points were actually added.
     */
    fun merge(incoming: List<GaugePoint>): Int {
        if (incoming.isEmpty()) return 0
        val byBucket = LinkedHashMap<Long, GaugePoint>()
        points.forEach { byBucket[Math.floorDiv(it.tMs, bucketMs)] = it }
        var added = 0
        incoming.forEach { p ->
            if (p.tMs > 0L && !p.level.isNaN()) {
                val bucket = Math.floorDiv(p.tMs, bucketMs)
                if (!byBucket.containsKey(bucket)) added++
                byBucket[bucket] = GaugePoint(p.tMs, p.level.coerceIn(0.0, 100.0))
            }
        }
        points.clear()
        points.addAll(byBucket.values.sortedBy { it.tMs })
        lastBucket = points.lastOrNull()?.let { Math.floorDiv(it.tMs, bucketMs) } ?: Long.MIN_VALUE
        return added
    }

    /** Replaces everything (restore of a backup, gauge reset). */
    fun replaceAll(incoming: List<GaugePoint>) {
        points.clear()
        lastBucket = Long.MIN_VALUE
        merge(incoming)
    }

    /**
     * One entry per local day that holds at least one point, most recent first.
     *
     * @param days at most how many days to return.
     * @param nights nights already recorded, matched on the day they **ended**
     *        (the morning the person woke up), which is how people read a night.
     */
    fun days(nowMs: Long, days: Int = 31, nights: List<NightRecord> = emptyList()): List<DaySummary> {
        if (points.isEmpty() || days <= 0) return emptyList()
        val byDay = LinkedHashMap<Long, MutableList<GaugePoint>>()
        points.forEach { p ->
            byDay.getOrPut(dayStartOf(p.tMs)) { ArrayList() }.add(p)
        }
        val nightByDay = HashMap<Long, NightRecord>()
        nights.forEach { n ->
            // A night belongs to the day of its waking; a more recent record wins.
            val day = dayStartOf(n.endMs)
            val existing = nightByDay[day]
            if (existing == null || n.endMs > existing.endMs) nightByDay[day] = n
        }
        return byDay.entries
            .sortedByDescending { it.key }
            .take(days)
            .map { (day, list) ->
                DaySummary(
                    dayStartMs = day,
                    minLevel = list.minOf { it.level },
                    maxLevel = list.maxOf { it.level },
                    firstLevel = list.first().level,
                    lastLevel = list.last().level,
                    samples = list.size,
                    night = nightByDay[day],
                )
            }
    }

    // --------------------------------------------------------------- storage

    /** One JSON object per line: the file stays appendable and torn lines are skippable. */
    fun toJsonLines(): String = buildString {
        points.forEach { p ->
            append("{\"t\":").append(p.tMs)
                .append(",\"l\":").append(round2(p.level))
                .append("}\n")
        }
    }

    companion object {
        /** Resolution of the curve: five minutes is what the engine samples anyway. */
        const val BUCKET_MS = 5 * 60_000L

        /** How long the curve is kept. */
        const val RETENTION_MS = 60L * 24 * 60 * 60 * 1000

        /** Reads the format written by [toJsonLines]; unknown lines are skipped. */
        fun fromJsonLines(text: String): GaugeHistory {
            val history = GaugeHistory()
            history.merge(parsePoints(text))
            return history
        }

        /** Parses the same lines, for a backup or an import. */
        fun parsePoints(text: String): List<GaugePoint> {
            val out = ArrayList<GaugePoint>()
            text.lineSequence().forEach { line ->
                if (line.isBlank()) return@forEach
                val t = optLong(line, "\"t\":")
                val l = optDouble(line, "\"l\":")
                if (t > 0L && l != null) out.add(GaugePoint(t, l))
            }
            return out.sortedBy { it.tMs }
        }

        /** Start of the local day that contains [tMs]. */
        fun dayStartOf(tMs: Long): Long {
            val c = java.util.Calendar.getInstance()
            c.timeInMillis = tMs
            c.set(java.util.Calendar.HOUR_OF_DAY, 0)
            c.set(java.util.Calendar.MINUTE, 0)
            c.set(java.util.Calendar.SECOND, 0)
            c.set(java.util.Calendar.MILLISECOND, 0)
            return c.timeInMillis
        }

        private fun round2(v: Double): String =
            (Math.round(v * 100.0) / 100.0).toString()

        private fun optLong(line: String, key: String): Long {
            val i = line.indexOf(key)
            if (i < 0) return 0L
            val start = i + key.length
            var end = start
            while (end < line.length && (line[end].isDigit() || line[end] == '-')) end++
            return line.substring(start, end).toLongOrNull() ?: 0L
        }

        private fun optDouble(line: String, key: String): Double? {
            val i = line.indexOf(key)
            if (i < 0) return null
            val start = i + key.length
            var end = start
            while (end < line.length &&
                (line[end].isDigit() || line[end] == '.' || line[end] == '-' || line[end] == 'E' || line[end] == '+')
            ) {
                end++
            }
            return line.substring(start, end).toDoubleOrNull()
        }
    }
}