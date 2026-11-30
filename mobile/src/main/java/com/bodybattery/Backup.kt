package com.bodybattery

import android.content.Context
import android.content.pm.PackageManager
import com.bodybattery.core.GaugePoint
import com.bodybattery.core.GaugeHistory
import com.bodybattery.core.NightRecord
import org.json.JSONArray
import org.json.JSONObject

/**
 * The whole of the person's data in one JSON document.
 *
 * The same document is used by the manual export, by the import and by the
 * Google Drive backup: one format, one parser, one place where a field can be
 * added. Reading is deliberately lenient (missing sections, unknown fields and
 * malformed lines are ignored) so that an older or damaged file never blocks a
 * restore.
 *
 * Nothing about the person is implicit here: the document contains only what
 * the app measured and decided.
 */
object Backup {

    /** Bumped only when the shape of the document changes incompatibly. */
    const val SCHEMA = 1

    /** Name of the file written by the export and uploaded to Drive. */
    const val FILE_NAME = "body-battery-backup.json"

    data class RestoreResult(
        val ok: Boolean,
        val points: Int = 0,
        val nights: Int = 0,
        val entries: Int = 0,
        val error: String? = null,
    )

    /** Builds the document from the current state of the app. */
    fun build(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        val points = HistoryStore.points()
        val nights = HistoryStore.nights()
        val entries = Journal.entries()

        val root = JSONObject()
        root.put("schema", SCHEMA)
        root.put("app", "Body Battery")
        root.put("appVersion", versionName(context))
        root.put("exportedAt", nowMs)

        val levels = JSONArray()
        points.forEach { p ->
            levels.put(JSONObject().put("t", p.tMs).put("l", round2(p.level)))
        }
        root.put("levels", levels)

        val nightArray = JSONArray()
        nights.forEach { n ->
            nightArray.put(
                JSONObject()
                    .put("t", n.endMs)
                    .put("h", round2(n.hours))
                    .put("q", round3(n.quality)),
            )
        }
        root.put("nights", nightArray)

        val journal = JSONArray()
        entries.forEach { e ->
            journal.put(
                JSONObject()
                    .put("t", e.tMs)
                    .put("p", e.plain)
                    .put("r", e.raw),
            )
        }
        root.put("journal", journal)

        return root.toString()
    }

    /**
     * Merges a document back into the app.
     *
     * Merging is the only mode: a restore can add what is missing (a new phone,
     * a reinstall) but never deletes what is already there.
     */
    fun restore(text: String): RestoreResult {
        if (text.isBlank()) return RestoreResult(ok = false, error = "empty document")
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            return RestoreResult(ok = false, error = "not JSON: ${e.message}")
        }
        val schema = root.optInt("schema", 0)
        if (schema <= 0) return RestoreResult(ok = false, error = "unknown format (no schema)")

        val points = ArrayList<GaugePoint>()
        root.optJSONArray("levels")?.let { array ->
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val t = o.optLong("t", 0L)
                val l = o.optDouble("l", Double.NaN)
                if (t > 0L && l.isFinite()) points += GaugePoint(t, l.coerceIn(0.0, 100.0))
            }
        }

        val nights = ArrayList<NightRecord>()
        root.optJSONArray("nights")?.let { array ->
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val t = o.optLong("t", 0L)
                val h = o.optDouble("h", 0.0)
                if (t > 0L && h > 0.0) {
                    nights += NightRecord(t, h.coerceIn(0.0, 24.0), o.optDouble("q", 0.0).coerceIn(0.0, 1.0))
                }
            }
        }

        val entries = ArrayList<Journal.Entry>()
        root.optJSONArray("journal")?.let { array ->
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val t = o.optLong("t", 0L)
                if (t <= 0L) continue
                entries += Journal.Entry(t, o.optString("p", ""), o.optString("r", ""))
            }
        }

        if (points.isEmpty() && nights.isEmpty() && entries.isEmpty()) {
            return RestoreResult(ok = false, error = "nothing to restore")
        }

        val addedPoints = HistoryStore.merge(points.sortedBy { it.tMs }, nights.sortedBy { it.endMs })
        val addedEntries = Journal.merge(entries)
        return RestoreResult(
            ok = true,
            points = addedPoints,
            nights = nights.size,
            entries = addedEntries,
        )
    }

    /** Number of points the document holds, without importing it. */
    fun countPoints(text: String): Int = try {
        JSONObject(text).optJSONArray("levels")?.length() ?: 0
    } catch (_: Exception) {
        0
    }

    /** Keeps the document readable from a shell: one point per line is not needed here. */
    fun prettyPrint(text: String): String = try {
        JSONObject(text).toString(2)
    } catch (_: Exception) {
        text
    }

    private fun versionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (_: PackageManager.NameNotFoundException) {
        "?"
    }

    private fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

    private fun round3(v: Double): Double = Math.round(v * 1000.0) / 1000.0
}