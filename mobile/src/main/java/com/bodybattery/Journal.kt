package com.bodybattery

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app journal: what the app did, in two readable forms.
 *
 * It exists because "the battery is stuck at 64 %" cannot be answered from the
 * screen alone. The journal keeps the last few hundred events in memory and on
 * disk, and offers them two ways:
 *
 *  - a **plain** view, one short line per event, for the person using the app;
 *  - a **raw** view, with the technical detail (channel, values, decisions),
 *    meant to be copied out and shared when something goes wrong.
 *
 * The file is rewritten atomically (temporary file, then rename) from the
 * in-memory ring on every change: a crash can then never leave a torn JSON line,
 * and the file always matches what the screen shows. The ring is bounded, so the
 * rewrite stays small.
 *
 * Nothing is uploaded anywhere: the file stays on the phone until it is shared.
 */
object Journal {

    /** One event. [plain] is for the person, [raw] for whoever debugs it. */
    data class Entry(val tMs: Long, val plain: String, val raw: String)

    private const val MAX_ENTRIES = 600

    /** Guards the ring and the file, so a reader never sees a half-written set. */
    private val lock = Any()

    private val entries = ArrayDeque<Entry>()
    private var file: File? = null

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.FRANCE)
    private val dateFormat = SimpleDateFormat("dd/MM HH:mm:ss", Locale.FRANCE)

    /** Prepares the journal. Safe to call repeatedly. */
    @Synchronized
    fun initialise(context: Context) {
        if (file != null) return
        file = File(context.filesDir, "journal.jsonl")
        load()
    }

    /**
     * Records an event.
     *
     * @param plain short sentence for the plain view.
     * @param raw technical detail, ignored by the plain view.
     */
    fun log(plain: String, raw: String = "") {
        append(plain, if (raw.isBlank()) plain else raw)
    }

    /**
     * Records a technical event for the raw view only.
     *
     * Readings arrive every 30 s: putting each one in the plain view would bury
     * the few lines that matter to the person using the app.
     */
    fun logRaw(raw: String) {
        append("", raw)
    }

    private fun append(plain: String, raw: String) {
        val entry = Entry(System.currentTimeMillis(), plain, raw)
        synchronized(lock) {
            entries.addLast(entry)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
            persistLocked()
        }
        // The raw line carries heart rate and activity: debug builds only.
        if (BuildConfig.DEBUG) Log.i("Journal", entry.raw)
    }

    /** Events, oldest first, formatted for the plain view. */
    fun plainLines(): List<String> = snapshot()
        .filter { it.plain.isNotBlank() }
        .map { "${timeFormat.format(Date(it.tMs))}  ${it.plain}" }

    /** Events, oldest first, formatted for the raw view. */
    fun rawLines(): List<String> = snapshot().map {
        "${dateFormat.format(Date(it.tMs))}  ${it.raw}"
    }

    /** Whole journal as text, for sharing. */
    fun exportText(raw: Boolean): String {
        val header = "Body Battery — journal (${if (raw) "raw" else "plain"})\n" +
            "exported ${dateFormat.format(Date(System.currentTimeMillis()))}\n\n"
        return header + (if (raw) rawLines() else plainLines()).joinToString("\n")
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            persistLocked()
        }
    }

    /** Every entry, oldest first: used by the export and the cloud backup. */
    fun entries(): List<Entry> = snapshot()

    /**
     * Merges entries coming from a backup.
     *
     * Nothing is overwritten: an event already present (same second, same text)
     * is skipped, the rest is inserted in time order. Returns how many were new.
     */
    fun merge(incoming: List<Entry>): Int {
        if (incoming.isEmpty()) return 0
        var added = 0
        synchronized(lock) {
            val known = entries.map { it.tMs / 1000 to it.raw }.toHashSet()
            val merged = (entries.toList() + incoming)
                .filter { entry ->
                    val key = entry.tMs / 1000 to entry.raw
                    if (known.contains(key)) {
                        false
                    } else {
                        known.add(key)
                        true
                    }
                }
                .sortedBy { it.tMs }
            added = merged.size - entries.size
            entries.clear()
            entries.addAll(merged)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
            persistLocked()
        }
        return added.coerceAtLeast(0)
    }

    fun size(): Int = synchronized(lock) { entries.size }

    private fun snapshot(): List<Entry> = synchronized(lock) { entries.toList() }

    /** Must be called with [lock] held. */
    private fun persistLocked() {
        val target = file ?: return
        try {
            val content = buildString {
                for (entry in entries) {
                    append(
                        JSONObject()
                            .put("t", entry.tMs)
                            .put("p", entry.plain)
                            .put("r", entry.raw)
                            .toString(),
                    )
                    append('\n')
                }
            }
            writeAtomically(target, content)
        } catch (e: Exception) {
            Log.w("Journal", "could not write the journal: ${e.message}")
        }
    }

    /** Writes through a sibling temporary file, then renames it over [target]. */
    private fun writeAtomically(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            // Some storages refuse to rename over an existing file.
            target.writeText(content)
            tmp.delete()
        }
    }

    @Synchronized
    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        try {
            f.readLines().forEach { line ->
                if (line.isBlank()) return@forEach
                // A torn line written by an older version must not drop the rest.
                val o = try {
                    JSONObject(line)
                } catch (_: Exception) {
                    return@forEach
                }
                synchronized(lock) {
                    entries.addLast(
                        Entry(
                            tMs = o.optLong("t", 0L),
                            plain = o.optString("p", ""),
                            raw = o.optString("r", ""),
                        ),
                    )
                }
            }
            synchronized(lock) {
                while (entries.size > MAX_ENTRIES) entries.removeFirst()
            }
        } catch (e: Exception) {
            Log.w("Journal", "could not read the journal: ${e.message}")
        }
    }
}