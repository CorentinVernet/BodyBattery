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
 * Nothing is uploaded anywhere: the file stays on the phone until it is shared.
 */
object Journal {

    /** One event. [plain] is for the person, [raw] for whoever debugs it. */
    data class Entry(val tMs: Long, val plain: String, val raw: String)

    private const val MAX_ENTRIES = 600
    private const val MAX_FILE_BYTES = 512 * 1024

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
        val now = System.currentTimeMillis()
        val entry = Entry(now, plain, raw)
        synchronized(entries) {
            entries.addLast(entry)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
        }
        persist(entry)
        Log.i("Journal", entry.raw)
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
        synchronized(entries) { entries.clear() }
        try {
            file?.writeText("")
        } catch (_: Exception) {
        }
    }

    fun size(): Int = synchronized(entries) { entries.size }

    private fun snapshot(): List<Entry> = synchronized(entries) { entries.toList() }

    @Synchronized
    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        try {
            f.readLines().forEach { line ->
                if (line.isBlank()) return@forEach
                val o = JSONObject(line)
                synchronized(entries) {
                    entries.addLast(
                        Entry(
                            tMs = o.optLong("t", 0L),
                            plain = o.optString("p", ""),
                            raw = o.optString("r", ""),
                        ),
                    )
                }
            }
            synchronized(entries) {
                while (entries.size > MAX_ENTRIES) entries.removeFirst()
            }
        } catch (e: Exception) {
            Log.w("Journal", "could not read the journal: ${e.message}")
        }
    }

    @Synchronized
    private fun persist(entry: Entry) {
        val f = file ?: return
        try {
            if (f.exists() && f.length() > MAX_FILE_BYTES) {
                // Keep the tail rather than growing forever.
                val tail = f.readLines().takeLast(MAX_ENTRIES / 2)
                f.writeText(tail.joinToString("\n") + "\n")
            }
            val o = JSONObject()
                .put("t", entry.tMs)
                .put("p", entry.plain)
                .put("r", entry.raw)
            f.appendText(o.toString() + "\n")
        } catch (e: Exception) {
            Log.w("Journal", "could not write the journal: ${e.message}")
        }
    }
}