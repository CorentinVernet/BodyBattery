package com.bodybattery

import android.content.Context
import com.bodybattery.core.BatteryState
import com.bodybattery.core.BodyBatteryEngine
import com.bodybattery.core.HistoryPoint
import com.bodybattery.core.NightRecord
import com.bodybattery.core.Reading
import com.bodybattery.core.Settings
import com.bodybattery.core.SleepReport
import com.bodybattery.core.SleepSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * State shared between the service (which receives readings) and the UI.
 *
 * The gauge and its history are persisted to disk: if the phone reboots or the
 * app is killed, the last known level is restored instead of dropping back to
 * 65 %.
 */
object SharedState {

    @Volatile
    var engine: BodyBatteryEngine = BodyBatteryEngine(Settings(), selfDetectSleep = false)
        private set

    /** Current preferences (profile, appearance, language), for the UI. */
    @Volatile
    var preferences: Preferences? = null
        private set

    /** Fills in the preferences from a screen, without going through the service. */
    fun setPreferences(p: Preferences) {
        preferences = p
    }

    @Volatile
    var state: BatteryState? = null
        private set

    @Volatile
    var lastReceivedAtMs: Long = 0L
        private set

    @Volatile
    var readingsReceived: Long = 0L
        private set

    /** Last service message, shown for diagnostics. */
    @Volatile
    var lastMessage: String = ""
        private set

    private val listeners = mutableListOf<(BatteryState?) -> Unit>()
    private var stateFile: File? = null

    /** Serialises the state file: one writer at a time, atomically replaced. */
    private val saveLock = Any()

    fun initialise(context: Context) {
        if (stateFile != null) return
        val prefs = Preferences(context)
        preferences = prefs
        // Settings come from the profile: with nothing configured, these are the
        // defaults (max heart rate estimated from age, resting rate learned).
        engine.updateSettings(prefs.settings())
        stateFile = File(context.filesDir, "body_battery_state.json")
        // The curve and the nights outlive the current state: they are the
        // memory the history screen, the export and the backup are built on.
        HistoryStore.initialise(context)
        load()
    }

    /**
     * Applies a profile change without losing the gauge state.
     *
     * Called by the settings screen: the current level, the history and the
     * night in progress stay intact, only the heart parameters change.
     */
    fun applyProfile() {
        preferences?.let { engine.updateSettings(it.settings()) }
    }

    /**
     * Puts the gauge back to its starting value and forgets the current night.
     *
     * Needed when a state gets stuck — for example a gauge at 0 % after a bogus
     * night that ran for days. The person can recover without reinstalling.
     */
    fun resetGauge() {
        val now = System.currentTimeMillis()
        engine.restore(Settings().initialLevel, now)
        engine.restoreSleep(SleepSnapshot())
        state = engine.state(now)
        save()
        notifyListeners()
        Journal.log(
            "Gauge reset",
            "resetGauge: level=${engine.state(now).level} at=$now",
        )
    }

    fun addListener(listener: (BatteryState?) -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
    }

    fun removeListener(listener: (BatteryState?) -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    /**
     * Applies a night the watch detected and sent once, at waking.
     *
     * The stream only drained the gauge overnight; this adds the night's
     * recharge and makes the screen show its real duration.
     */
    fun applyNight(report: SleepReport) {
        val now = System.currentTimeMillis()
        engine.applyNight(report, now)
        state = engine.state(now)
        lastReceivedAtMs = now
        HistoryStore.addNight(
            NightRecord(
                endMs = if (report.endMs > 0L) report.endMs else now,
                hours = report.durationHours.coerceIn(0.0, 24.0),
                quality = report.quality.coerceIn(0.0, 1.0),
            ),
        )
        save()
        notifyListeners()
    }

    /** Called by the service for every reading received from the watch. */
    fun onReading(reading: Reading, nowMs: Long) {
        val newState = engine.add(reading, nowMs)
        state = newState
        lastReceivedAtMs = nowMs
        readingsReceived++
        lastMessage = "reading ${readingsReceived} received (HR ${reading.heartRate.toInt()})"
        HistoryStore.addPoint(nowMs, newState.level)
        notifyListeners()
        save()
    }

    fun report(message: String) {
        lastMessage = message
        notifyListeners()
    }

    /** Refreshes the data age without a new reading (periodic call). */
    fun refresh() {
        state = engine.state()
        notifyListeners()
    }

    fun history(): List<HistoryPoint> = engine.history()

    private fun notifyListeners() {
        val snapshot = synchronized(listeners) { listeners.toList() }
        snapshot.forEach { it(state) }
    }

    private fun save() {
        val target = stateFile ?: return
        val current = state ?: return
        synchronized(saveLock) {
            try {
                val json = JSONObject()
                json.put("level", current.level)
                json.put("t", current.updatedAtMs)
                json.put("hr", current.heartRate)
                json.put("strain", current.strain)
                val sleep = engine.sleepSnapshot()
                json.put("asleep", sleep.asleep)
                json.put("sleepStart", sleep.startMs)
                json.put("sleepQuality", sleep.currentQuality)
                json.put("lastQuality", sleep.lastQuality)
                json.put("lastHours", sleep.lastHours)
                val history = JSONArray()
                engine.history().takeLast(2000).forEach {
                    history.put(JSONArray().put(it.tMs).put(it.level))
                }
                json.put("hist", history)
                writeAtomically(target, json.toString())
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Writes through a sibling temporary file, then renames it over [target].
     *
     * The rename is atomic on the app's private storage, so a process killed
     * mid-write leaves the previous state intact instead of a truncated JSON.
     */
    private fun writeAtomically(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            // Some storages refuse to rename over an existing file.
            target.writeText(content)
            tmp.delete()
        }
    }

    private fun load() {
        val queue = stateFile ?: return
        if (!queue.exists()) return
        try {
            val json = JSONObject(queue.readText())
            val level = json.optDouble("level", 65.0)
            val t = json.optLong("t", System.currentTimeMillis())
            val heartRate = json.optDouble("hr", 0.0)
            val strain = json.optDouble("strain", 0.0)
            engine.restore(level, t, heartRate, strain)
            engine.restoreSleep(
                SleepSnapshot(
                    asleep = json.optBoolean("asleep", false),
                    startMs = json.optLong("sleepStart", 0L),
                    currentQuality = json.optDouble("sleepQuality", 1.0),
                    lastQuality = json.optDouble("lastQuality", 1.0),
                    lastHours = json.optDouble("lastHours", 0.0),
                ),
            )
            state = engine.state(t)
        } catch (_: Exception) {
        }
    }
}