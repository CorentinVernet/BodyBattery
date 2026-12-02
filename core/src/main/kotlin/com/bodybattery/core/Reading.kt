package com.bodybattery.core

/**
 * An aggregated reading sent by the watch.
 *
 * @param watchTimeMs watch timestamp (ms epoch).
 * @param heartRate mean heart rate over the window (bpm), 0 if unknown.
 * @param rr RR intervals in ms, if the watch was able to measure them.
 * @param activity standard deviation of the acceleration norm (m/s2): that is
 *        the movement measurement. **Never the mean** — the mean for a still
 *        watch is ~9.8 (gravity) and would saturate strain.
 * @param steps steps accumulated since the last send.
 * @param durationS seconds covered by this reading.
 * @param skinTemperature skin temperature (°C) if available, NaN otherwise.
 * @param watchWorn false when the sensor reports that the watch is not on the
 *        wrist: heart rate is then absent, which is not a failure and deserves
 *        to be explained on screen.
 * @param watchBattery charge of the **watch's own** battery in percent, -1 when
 *        unknown. It is the thing the app drains, so it is worth carrying.
 * @param syncIntervalMin interval the watch uses between two automatic syncs, in
 *        minutes, 0 when unknown. The phone needs it to know how long a silence
 *        is still normal.
 */
data class Reading(
    val watchTimeMs: Long,
    val heartRate: Double,
    val rr: List<Double> = emptyList(),
    val activity: Double,
    val steps: Int = 0,
    val durationS: Double = 10.0,
    val skinTemperature: Double = Double.NaN,
    val watchWorn: Boolean = true,
    val watchBattery: Int = -1,
    val syncIntervalMin: Long = 0L,
) {
    /** rmssd computed over the available RR intervals, 0 if too few. */
    val rmssd: Double
        get() {
            if (rr.size < 3) return 0.0
            var somme = 0.0
            var n = 0
            for (i in 1 until rr.size) {
                val d = rr[i] - rr[i - 1]
                somme += d * d
                n++
            }
            return if (n == 0) 0.0 else Math.sqrt(somme / n)
        }
}

/** Readable state of the gauge, exposed to the UI. */
data class BatteryState(
    val level: Double,
    val strain: Double,
    val chargePerMin: Double,
    val drainPerMin: Double,
    val phase: Phase,
    val heartRate: Double,
    val rmssd: Double,
    val activity: Double,
    val measuredAtMs: Long,
    val updatedAtMs: Long,
    val dataAgeS: Double,
    val dataReceived: Boolean,
    val pointsGainedToday: Double,
    val pointsSpentToday: Double,
    /** Quality of the current night, or of the last night when awake. */
    val sleepQuality: Double = 1.0,
    /** Duration of the current sleep (hours), 0 if awake. */
    val sleepHours: Double = 0.0,
    /** False when the watch is not worn: heart rate is then absent. */
    val watchWorn: Boolean = true,
) {
    val netToday: Double get() = pointsGainedToday - pointsSpentToday
    val trendPerMin: Double get() = chargePerMin - drainPerMin
    val percentage: Int get() = Math.round(level).toInt().coerceIn(0, 100)
}

enum class Phase { AWAKE, ASLEEP }

/** A history point, to plot the curve of the last 24 h. */
data class HistoryPoint(val tMs: Long, val level: Double)

/** Sleep summary, useful for display and tests. */
data class SleepSummary(
    val asleep: Boolean,
    val startMs: Long,
    val durationHours: Double,
    val qualite: Double,
)

/**
 * Persistable sleep-tracking state.
 *
 * The engine keeps this in memory while it runs; carrying it across a restart is
 * what stops a full night from being reported as a couple of hours.
 */
data class SleepSnapshot(
    val asleep: Boolean = false,
    val startMs: Long = 0L,
    val currentQuality: Double = 1.0,
    val lastQuality: Double = 1.0,
    val lastHours: Double = 0.0,
)
