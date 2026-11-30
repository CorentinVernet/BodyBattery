package com.bodybattery

import android.content.Context
import com.bodybattery.core.GaugeHistory
import com.bodybattery.core.NightRecord
import org.json.JSONObject
import java.io.File

/**
 * Long-term history on disk: the curve and the nights.
 *
 * Two append-only line files. A point is appended as it is produced, so a crash
 * cannot lose more than the last one and the file is never rewritten while the
 * service is busy. Reading compacts the file when old points have been pruned.
 *
 * Nothing here is specific to the watch: it is the phone's own memory of the
 * gauge, and the source of the history screen, the export and the backup.
 */
object HistoryStore {

    /** Resolution of the curve: the engine samples every five minutes anyway. */
    const val BUCKET_MS = GaugeHistory.BUCKET_MS

    private var curveFile: File? = null
    private var nightsFile: File? = null
    private val lock = Any()

    @Volatile
    private var curve: GaugeHistory = GaugeHistory()

    @Volatile
    private var nightList: List<NightRecord> = emptyList()

    fun initialise(context: Context) {
        if (curveFile != null) return
        curveFile = File(context.filesDir, "history.jsonl")
        nightsFile = File(context.filesDir, "nights.jsonl")
        load()
        compactIfNeeded()
    }

    fun isReady(): Boolean = curveFile != null

    /** The curve, oldest first. */
    fun points(): List<com.bodybattery.core.GaugePoint> = curve.points()

    fun since(sinceMs: Long): List<com.bodybattery.core.GaugePoint> = curve.since(sinceMs)

    fun days(nowMs: Long, days: Int): List<com.bodybattery.core.DaySummary> =
        curve.days(nowMs, days, nightList)

    fun nights(): List<NightRecord> = nightList

    /**
     * Records the gauge level.
     *
     * The history keeps one point per five-minute bucket: an unchanged bucket is
     * not written again, which keeps the file small and the writes rare.
     */
    fun addPoint(tMs: Long, level: Double) {
        if (!curve.add(tMs, level)) return
        val file = curveFile ?: return
        val line = "{\"t\":$tMs,\"l\":${round2(level)}}\n"
        synchronized(lock) {
            try {
                file.appendText(line)
            } catch (_: Exception) {
            }
        }
    }

    /** Records a night that just ended (the watch reported it at waking). */
    fun addNight(record: NightRecord) {
        synchronized(lock) {
            if (nightList.any { it.endMs == record.endMs }) return
            nightList = (nightList + record).sortedBy { it.endMs }
            val file = nightsFile ?: return
            try {
                file.appendText(
                    "{\"t\":${record.endMs},\"h\":${round3(record.hours)}," +
                        "\"q\":${round3(record.quality)}}\n",
                )
            } catch (_: Exception) {
            }
        }
    }

    /** Merges a backup or an import; returns how many points were really new. */
    fun merge(incoming: List<com.bodybattery.core.GaugePoint>, nights: List<NightRecord>): Int {
        val added = synchronized(lock) {
            val n = curve.merge(incoming)
            nights.forEach { night ->
                if (nightList.none { it.endMs == night.endMs }) {
                    nightList = (nightList + night).sortedBy { it.endMs }
                }
            }
            n
        }
        rewrite()
        return added
    }

    /** Replaces everything (restore of a backup over a fresh install). */
    fun replace(incoming: List<com.bodybattery.core.GaugePoint>, nights: List<NightRecord>) {
        synchronized(lock) {
            curve.replaceAll(incoming)
            nightList = nights.sortedBy { it.endMs }
        }
        rewrite()
    }

    /** Drops the whole history (used by the gauge reset). */
    fun clear() {
        synchronized(lock) {
            curve = GaugeHistory()
            nightList = emptyList()
        }
        rewrite()
    }

    // --------------------------------------------------------------- storage

    private fun load() {
        val curve = curveFile
        val nights = nightsFile
        try {
            if (curve != null && curve.exists()) {
                this.curve = GaugeHistory.fromJsonLines(curve.readText())
            }
        } catch (_: Exception) {
        }
        try {
            if (nights != null && nights.exists()) {
                nightList = nights.readLines().mapNotNull { parseNight(it) }.sortedBy { it.endMs }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Rewrites the files when they hold pruned or duplicated lines.
     *
     * The curve is also capped: a device left for months must not grow a file
     * nobody can parse.
     */
    private fun compactIfNeeded() {
        val removed = curve.prune(System.currentTimeMillis())
        val tooBig = curve.points().size > MAX_POINTS
        if (removed > 0 || tooBig) rewrite()
    }

    /** Rewrites both files atomically from the in-memory state. */
    fun rewrite() {
        val curveTarget = curveFile ?: return
        val nightsTarget = nightsFile
        val curveText: String
        val nightsText: String
        synchronized(lock) {
            curve.prune(System.currentTimeMillis())
            curveText = curve.toJsonLines()
            nightsText = nightList.joinToString("") {
                "{\"t\":${it.endMs},\"h\":${round3(it.hours)},\"q\":${round3(it.quality)}}\n"
            }
        }
        try {
            writeAtomically(curveTarget, curveText)
            if (nightsTarget != null) writeAtomically(nightsTarget, nightsText)
        } catch (_: Exception) {
        }
    }

    private fun writeAtomically(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            tmp.delete()
        }
    }

    private fun parseNight(line: String): NightRecord? = try {
        val o = JSONObject(line)
        val t = o.optLong("t", 0L)
        val h = o.optDouble("h", 0.0)
        val q = o.optDouble("q", 0.0)
        if (t <= 0L || h <= 0.0) null else NightRecord(t, h, q.coerceIn(0.0, 1.0))
    } catch (_: Exception) {
        null
    }

    private fun round2(v: Double): String = (Math.round(v * 100.0) / 100.0).toString()

    private fun round3(v: Double): String = (Math.round(v * 1000.0) / 1000.0).toString()

    /** Beyond this, the file is compacted on the next start. */
    private const val MAX_POINTS = 25_000
}