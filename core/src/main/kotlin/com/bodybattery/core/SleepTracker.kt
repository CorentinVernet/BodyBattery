package com.bodybattery.core

/**
 * A night, detected on the device that measured it.
 *
 * The watch reports this **once, at waking**, instead of streaming a sleep state
 * minute by minute; the phone applies it to the gauge.
 */
data class SleepReport(
    /** First moment of the calm that opened the night, in watch-clock ms. */
    val startMs: Long,
    /** Moment the waking was detected, in watch-clock ms. */
    val endMs: Long,
    /** Night length in minutes, clamped to a plausible range. */
    val durationMin: Double,
    /** Estimated quality, 0-1. */
    val quality: Double,
) {
    val durationHours: Double get() = durationMin / 60.0
}

/**
 * Detects a night on the device that measures it, so it can be reported once.
 *
 * The phone used to infer sleep in real time from the reading stream, and the
 * journal showed the same failure every night: the night was closed after about
 * an hour by a turn-over or a sparse sample.
 *
 * This tracker is built to survive a normal night:
 *
 *  - calm time is **accumulated** for the onset, and isolated movements neither
 *    add to it nor reset it;
 *  - a waking needs a **clear** signal: two strong movements in a row, three
 *    strong movements within a short window, a heart rate that stays elevated,
 *    a long removal from the wrist, or the sixteen-hour cap;
 *  - a brief turn-over (activity 0.2-0.9) is not a waking, which is what used to
 *    cut the night after an hour.
 *
 * The class is pure Kotlin, so a whole recorded night can be replayed in a unit
 * test, and its state can be snapshotted to survive a service restart.
 */
class SleepTracker(private val config: Config = Config()) {

    data class Config(
        /** Activity below which the body is considered at rest. */
        val stillActivity: Double = 0.10,
        /** Activity that counts as a clear movement. */
        val strongActivity: Double = 1.5,
        /**
         * Activity no sleeper can produce over a 20 s burst: brisk walking or
         * running. One such reading is a waking on its own.
         *
         * The watch dozes at night, so its readings are 10 to 30 minutes apart.
         * Requiring two of them in a row inside ten minutes (which is what this
         * tracker used to do) could be unreachable for a whole morning: a real
         * night was closed four hours after the person got up, and the gauge
         * stayed at 0 % all that time because the recharge only lands at waking.
         */
        val wakeStrongActivity: Double = 3.0,
        /** Accumulated calm needed to open a night. */
        val onsetCalmMin: Double = 30.0,
        /** How far above the learned resting rate the heart counts as awake. */
        val heartRateMargin: Double = 22.0,
        /** Absolute floor of the waking heart-rate limit. */
        val minWakeHeartRate: Double = 70.0,
        /** A heart-rate sample older than this says nothing about the present. */
        val heartRateFreshMin: Double = 15.0,
        /** Consecutive strong movements that mean "got up". */
        val wakeStrongRun: Int = 2,
        /** Gap allowed between the two strong movements of a waking. */
        val wakeStrongRunWindowMin: Double = 20.0,
        /** Strong movements within [strongWindowMin] that also mean "got up". */
        val wakeStrongSamples: Int = 3,
        val strongWindowMin: Double = 30.0,
        val strongSpanMin: Double = 5.0,
        /** A heart rate that stays above the limit this long is a waking. */
        val wakeHeartRateSustainMin: Double = 10.0,
        /** A watch removed for this long ends the night. */
        val offWristWakeMin: Double = 20.0,
        val maxNightHours: Double = 16.0,
        /** Shorter "nights" are noise, not a night. */
        val minNightMin: Double = 30.0,
    )

    data class Sample(
        val tMs: Long,
        val heartRate: Double,
        val activity: Double,
        val worn: Boolean,
    )

    private var asleep = false
    private var startMs = 0L
    private var lastTMs = 0L
    private var calmMin = 0.0
    private var lastHr = 0.0
    private var lastHrMs = 0L
    private var restingHr = Double.NaN
    private var elevatedSinceMs = 0L
    private var offWristSinceMs = 0L
    private var strongRun = 0
    private val strongTimes = ArrayDeque<Long>()
    private var stillSamples = 0
    private var totalSamples = 0

    /** True while a night is in progress. */
    @Synchronized
    fun isAsleep(): Boolean = asleep

    /**
     * Feeds one measurement.
     *
     * @return the night when this sample is the waking, null otherwise.
     */
    @Synchronized
    fun add(sample: Sample): SleepReport? {
        val t = sample.tMs
        val dtMin = if (lastTMs == 0L) {
            0.0
        } else {
            ((t - lastTMs) / 60000.0).coerceIn(0.0, config.maxNightHours * 60.0)
        }
        lastTMs = t

        if (sample.heartRate > 20.0) {
            lastHr = sample.heartRate
            lastHrMs = t
            learnRestingHeartRate(sample.heartRate)
        }

        if (!sample.worn) {
            if (offWristSinceMs == 0L) offWristSinceMs = t
        } else {
            offWristSinceMs = 0L
        }

        val still = sample.activity < config.stillActivity
        val strong = sample.activity >= config.strongActivity
        // Walking pace, sustained for a whole burst: no sleeper does that.
        val veryStrong = sample.activity >= config.wakeStrongActivity
        val heartRateFresh = lastHrMs > 0L &&
            (t - lastHrMs) / 60000.0 <= config.heartRateFreshMin
        val limit = maxOf(
            config.minWakeHeartRate,
            (if (restingHr.isFinite()) restingHr else 60.0) + config.heartRateMargin,
        )
        val elevated = heartRateFresh && lastHr >= limit
        if (elevated) {
            if (elevatedSinceMs == 0L) elevatedSinceMs = t
        } else {
            elevatedSinceMs = 0L
        }

        if (!asleep) {
            if (still && sample.worn) {
                calmMin += dtMin
            } else if (strong) {
                calmMin = 0.0
            }
            if (calmMin >= config.onsetCalmMin && heartRateFresh && !elevated) {
                asleep = true
                startMs = t - (calmMin * 60000.0).toLong()
                stillSamples = 0
                totalSamples = 0
                strongRun = 0
                strongTimes.clear()
                elevatedSinceMs = 0L
            }
            return null
        }

        totalSamples++
        if (still) stillSamples++

        if (strong) {
            strongRun = if (dtMin <= config.wakeStrongRunWindowMin) strongRun + 1 else 1
            strongTimes.addLast(t)
            pruneStrongTimes(t)
        } else {
            strongRun = 0
            pruneStrongTimes(t)
        }

        val nightMin = (t - startMs) / 60000.0
        val strongSpanMin = if (strongTimes.size >= 2) {
            (strongTimes.last() - strongTimes.first()) / 60000.0
        } else {
            0.0
        }

        // When did the waking actually start?
        //
        // Not when it was *detected*: the watch dozes, so the sample that makes
        // the rule fire can be half an hour after the movement that started it.
        // Each rule therefore reports the moment its own signal began — the
        // first of the strong movements, the start of the heart-rate rise, the
        // moment the watch left the wrist. A real night was reported as ten
        // hours for an eight-hour sleep because the end was taken at detection.
        val wakingAtMs = when {
            nightMin >= config.maxNightHours * 60.0 -> t
            // One walking burst is a waking in itself.
            veryStrong -> t
            offWristSinceMs > 0L &&
                (t - offWristSinceMs) / 60000.0 >= config.offWristWakeMin -> offWristSinceMs
            elevatedSinceMs > 0L &&
                (t - elevatedSinceMs) / 60000.0 >= config.wakeHeartRateSustainMin -> elevatedSinceMs
            strongRun >= config.wakeStrongRun -> strongTimes.firstOrNull() ?: t
            strongTimes.size >= config.wakeStrongSamples &&
                strongSpanMin >= config.strongSpanMin -> strongTimes.firstOrNull() ?: t
            else -> null
        } ?: return null

        val endMs = wakingAtMs.coerceIn(startMs, t)
        val start = startMs
        val durationMin = ((endMs - start) / 60000.0)
            .coerceIn(0.0, config.maxNightHours * 60.0)
        reset()
        if (durationMin < config.minNightMin) return null
        return SleepReport(
            startMs = start,
            endMs = endMs,
            durationMin = durationMin,
            quality = qualityFor(durationMin),
        )
    }

    /** State carried across a service restart. */
    @Synchronized
    fun snapshot(): SleepTrackerState = SleepTrackerState(
        asleep = asleep,
        startMs = startMs,
        lastTMs = lastTMs,
        calmMin = calmMin,
        lastHr = lastHr,
        lastHrMs = lastHrMs,
        restingHr = restingHr,
        elevatedSinceMs = elevatedSinceMs,
        offWristSinceMs = offWristSinceMs,
        strongRun = strongRun,
        stillSamples = stillSamples,
        totalSamples = totalSamples,
        strongTimes = strongTimes.toList(),
    )

    @Synchronized
    fun restore(state: SleepTrackerState) {
        asleep = state.asleep
        startMs = state.startMs
        lastTMs = state.lastTMs
        calmMin = state.calmMin
        lastHr = state.lastHr
        lastHrMs = state.lastHrMs
        restingHr = if (state.restingHr.isFinite()) state.restingHr else Double.NaN
        elevatedSinceMs = state.elevatedSinceMs
        offWristSinceMs = state.offWristSinceMs
        strongRun = state.strongRun
        stillSamples = state.stillSamples
        totalSamples = state.totalSamples
        strongTimes.clear()
        state.strongTimes.forEach { strongTimes.addLast(it) }
        if (asleep) {
            // A night that started more than the cap ago cannot still be running.
            if (startMs <= 0L || lastTMs - startMs > config.maxNightHours * 3_600_000L) {
                reset()
                return
            }
            pruneStrongTimes(lastTMs)
        }
    }

    private fun reset() {
        asleep = false
        startMs = 0L
        calmMin = 0.0
        elevatedSinceMs = 0L
        offWristSinceMs = 0L
        strongRun = 0
        strongTimes.clear()
        stillSamples = 0
        totalSamples = 0
    }

    private fun pruneStrongTimes(nowMs: Long) {
        val cutoff = nowMs - (config.strongWindowMin * 60000.0).toLong()
        while (strongTimes.isNotEmpty() && strongTimes.first() < cutoff) {
            strongTimes.removeFirst()
        }
    }

    /** Duration-based quality, the same shape the phone's model uses. */
    private fun qualityFor(durationMin: Double): Double {
        val hours = (durationMin / 60.0).coerceAtLeast(0.0)
        val noteDuree = 0.35 + 0.65 * (hours / 7.0).coerceIn(0.0, 1.0)
        return (0.55 * noteDuree + 0.45).coerceIn(0.30, 1.0)
    }

    private fun learnRestingHeartRate(observed: Double) {
        if (observed < 38.0 || observed > 90.0) return
        restingHr = if (!restingHr.isFinite()) {
            observed
        } else if (observed < restingHr) {
            restingHr + (observed - restingHr) * 0.02
        } else {
            restingHr + (observed - restingHr) * 0.00002
        }
        restingHr = restingHr.coerceIn(38.0, 90.0)
    }
}

/**
 * Serialisable state of a [SleepTracker].
 *
 * Kept in `core` so the watch can persist it and the tests can round-trip it
 * without Android.
 */
data class SleepTrackerState(
    val asleep: Boolean = false,
    val startMs: Long = 0L,
    val lastTMs: Long = 0L,
    val calmMin: Double = 0.0,
    val lastHr: Double = 0.0,
    val lastHrMs: Long = 0L,
    val restingHr: Double = Double.NaN,
    val elevatedSinceMs: Long = 0L,
    val offWristSinceMs: Long = 0L,
    val strongRun: Int = 0,
    val stillSamples: Int = 0,
    val totalSamples: Int = 0,
    val strongTimes: List<Long> = emptyList(),
) {
    fun toJson(): String {
        val o = org.json.JSONObject()
        o.put("asleep", asleep)
        o.put("start", startMs)
        o.put("lastT", lastTMs)
        o.put("calm", calmMin)
        o.put("lastHr", lastHr)
        o.put("lastHrMs", lastHrMs)
        if (restingHr.isFinite()) o.put("restingHr", restingHr)
        o.put("elevatedSince", elevatedSinceMs)
        o.put("offWristSince", offWristSinceMs)
        o.put("strongRun", strongRun)
        o.put("still", stillSamples)
        o.put("total", totalSamples)
        val times = org.json.JSONArray()
        strongTimes.forEach { times.put(it) }
        o.put("strongTimes", times)
        return o.toString()
    }

    companion object {
        fun fromJson(text: String): SleepTrackerState? = try {
            val o = org.json.JSONObject(text)
            val times = o.optJSONArray("strongTimes")
            val list = if (times == null) {
                emptyList()
            } else {
                (0 until times.length()).map { times.optLong(it) }
            }
            SleepTrackerState(
                asleep = o.optBoolean("asleep", false),
                startMs = o.optLong("start", 0L),
                lastTMs = o.optLong("lastT", 0L),
                calmMin = o.optDouble("calm", 0.0),
                lastHr = o.optDouble("lastHr", 0.0),
                lastHrMs = o.optLong("lastHrMs", 0L),
                restingHr = o.optDouble("restingHr", Double.NaN),
                elevatedSinceMs = o.optLong("elevatedSince", 0L),
                offWristSinceMs = o.optLong("offWristSince", 0L),
                strongRun = o.optInt("strongRun", 0),
                stillSamples = o.optInt("still", 0),
                totalSamples = o.optInt("total", 0),
                strongTimes = list,
            )
        } catch (_: Exception) {
            null
        }
    }
}