package com.bodybattery.core

/**
 * Body Battery engine: continuous integration of the
 * payload − drain balance, fed by the watch's readings.
 *
 * This is the real-time port of the Python model validated over 486 days
 * (see `bb/model.py` and `analyse/rapport.md`). The differences are deliberate:
 *
 *  - Wear OS exposes neither sleep stages nor skin temperature (that data is
 *    not available), so sleep is inferred from a "low movement + low heart
 *    rate" combination held over time;
 *  - the personal references (sustained activity, resting HRV) are learned
 *    online instead of being read from 16 months of history.
 *
 * The engine is deliberately free of Android dependencies: it is testable alone.
 */
class BodyBatteryEngine(settings: Settings = Settings()) {

    /** Current settings. Can be changed at runtime via [updateSettings]. */
    private var settings: Settings = settings

    // ---- internal state ---------------------------------------------------
    private var level = settings.initialLevel
    private var strain = 0.0
    private var chargePerMin = 0.0
    private var drainPerMin = 0.0
    private var phase = Phase.AWAKE

    private var heartRate = 0.0
    private var rmssd = 0.0
    private var activity = 0.0
    private var measuredAtMs = 0L
    private var updatedAtMs = 0L

    private var pointsGained = 0.0
    private var pointsSpent = 0.0
    private var accountingDay = -1

    private var asleep = false
    private var sleepStartMs = 0L
    private var lastMovementMs = 0L

    /** Last moment a real heart-rate sample was received. */
    private var lastHeartRateSeenMs = 0L

    /** Quality of the current night (0-1): drives both the rate AND the ceiling. */
    private var sleepQuality = 1.0
    private var currentQuality = 1.0
    private var lastSleepQuality = 1.0

    /** False when the watch is not on the wrist (last reading received). */
    private var watchWorn = true

    /** Duration of the last completed night, in hours. */
    private var lastNightHours = 0.0

    /** Skin temperature observed tonight and its usual reference. */
    private var nightTemperature = Double.NaN
    private var nightTemperatureRef = Double.NaN

    /** Resting HRV: slow moving average, for the cardiac modulation. */
    private val hrvReference = MovingAverage(0.002, 45.0)

    /**
     * **Learned** resting heart rate, used when no value is supplied.
     *
     * We fall quickly towards the low values observed and rise very slowly:
     * resting heart rate is a physiological minimum, not a mean. This lets the
     * app work with no configuration, without anyone having to know their own
     * number.
     */
    private var learnedRestingHeartRate = Double.NaN

    /** Max heart rate actually used: value supplied, otherwise estimated from age. */
    val effectiveMaxHeartRate: Double
        get() = if (settings.maxHeartRateProvided) settings.maxHeartRate else settings.estimatedMaxHeartRate

    /** Resting heart rate actually used: value supplied, otherwise learned value. */
    val effectiveRestingHeartRate: Double
        get() = if (settings.restingHeartRateProvided) settings.restingHeartRate
        else if (learnedRestingHeartRate.isFinite()) learnedRestingHeartRate
        else FC_REPOS_DEPART

    /** Heart rate reserve, the basis of the strain computation. */
    private val reserve: Double
        get() = (effectiveMaxHeartRate - effectiveRestingHeartRate).coerceAtLeast(40.0)

    private val tracker = History(24 * 60 * 60 * 1000L)

    /** Applies new settings without losing the gauge state. */
    fun updateSettings(nouveaux: Settings) {
        settings = nouveaux
    }

    /**
     * Integrates a reading. `tMaintenantMs` is the phone clock: it is used as
     * the time base so that the watch clock drift does not skew the
     * integration.
     */
    fun add(reading: Reading, tMaintenantMs: Long): BatteryState {
        val t = if (tMaintenantMs > 0) tMaintenantMs else System.currentTimeMillis()

        // First packet: we set the time base without integrating.
        if (updatedAtMs == 0L) {
            updatedAtMs = t
            measuredAtMs = reading.watchTimeMs
            lastMovementMs = t
            accountingDay = dayIndex(t)
            applyReading(reading)
            if (reading.heartRate > 20.0) lastHeartRateSeenMs = t
            tracker.add(t, level)
            return state(t)
        }

        var dtMin = (t - updatedAtMs) / 60000.0
        // A gap (watch removed, app killed) must not empty the gauge: only the
        // first two minutes are counted as actually lived.
        if (dtMin < 0) dtMin = 0.0
        if (dtMin > 2.0) dtMin = 2.0
        updatedAtMs = t
        measuredAtMs = reading.watchTimeMs

        applyReading(reading)
        if (reading.heartRate > 20.0) {
            lastHeartRateSeenMs = t
        } else if (t - lastHeartRateSeenMs > HEART_RATE_STALE_MS) {
            // Worn but silent for this long: the last value is no longer a
            // description of the present, so it must stop driving the strain.
            heartRate = 0.0
        }
        updatePhase(t, reading)
        evaluateSleepQuality(t)
        computeFlows(t)
        integrate(t, dtMin)

        if (dtMin > 0.0) tracker.add(t, level)
        return state(t)
    }

    private fun applyReading(m: Reading) {
        watchWorn = m.watchWorn
        if (m.heartRate > 20.0) {
            heartRate = m.heartRate
            learnRestingHeartRate(m.heartRate)
        } else if (!m.watchWorn) {
            // No heart rate because the watch is not on the wrist. Keeping the
            // last value was feeding a permanent cardiac strain: the journal
            // showed "hr=0.0 worn=false strain=30.4" for hours, draining the
            // gauge at 3.6 points an hour instead of about 0.2.
            heartRate = 0.0
        }
        activity = m.activity
        if (m.rmssd > 0.0) {
            rmssd = m.rmssd
            hrvReference.add(m.rmssd)
        }
        if (m.skinTemperature.isFinite() && m.skinTemperature > 20.0) {
            nightTemperature = m.skinTemperature
            // Reference: slow moving average of the previous nights.
            if (nightTemperatureRef.isFinite()) {
                nightTemperatureRef = 0.9 * nightTemperatureRef + 0.1 * m.skinTemperature
            } else {
                nightTemperatureRef = m.skinTemperature
            }
        }
    }

    /**
     * Learns the resting heart rate, with no configuration from the user.
     *
     * Resting heart rate is a physiological **minimum**: we therefore fall fast
     * towards the low values observed, and rise only very slowly (a real drift
     * is measured in weeks). Outliers are discarded and the result is bounded
     * to a plausible range.
     */
    private fun learnRestingHeartRate(observee: Double) {
        if (observee < FC_REPOS_MIN_PLAUSIBLE || observee > FC_REPOS_MAX_PLAUSIBLE) return

        if (!learnedRestingHeartRate.isFinite()) {
            learnedRestingHeartRate = observee
            return
        }
        learnedRestingHeartRate = if (observee < learnedRestingHeartRate) {
            // Descent: a few dozen readings are enough to find the floor.
            learnedRestingHeartRate + (observee - learnedRestingHeartRate) * 0.02
        } else {
            // Rise: almost inert, to ignore a day of fatigue or fever.
            learnedRestingHeartRate + (observee - learnedRestingHeartRate) * 0.00002
        }
        learnedRestingHeartRate = learnedRestingHeartRate.coerceIn(FC_REPOS_MIN_PLAUSIBLE, FC_REPOS_MAX_PLAUSIBLE)
    }

    /** Sleep = near-zero movement plus low heart rate, for `minSleepDurationMin`. */
    private fun updatePhase(t: Long, m: Reading) {
        // Off the wrist, stillness and a missing heart rate are indistinguishable
        // from sleep — and that is exactly how a "night" ran for more than 90
        // hours while the watch sat on its charger. Without skin contact there is
        // no sleep to record, so the night ends there.
        if (!m.watchWorn) {
            if (asleep) {
                asleep = false
                recordNightEnd(t)
            }
            phase = Phase.AWAKE
            return
        }

        val mouvement = m.activity >= settings.sleepActivityThreshold
        val coeurActif = heartRate > 0.0 && heartRate >= settings.sleepHeartRateThreshold
        if (mouvement || coeurActif) lastMovementMs = t

        if (!asleep) {
            val calmeDepuisMin = (t - lastMovementMs) / 60000.0
            // A night needs a living heart behind it. A watch lying on a table is
            // still with no heart rate at all, and declaring sleep there is how a
            // bogus half-hour night showed up in the journal while nobody was
            // wearing it. At least one real sample must be recent.
            val heartRateRecent = lastHeartRateSeenMs > 0L &&
                (t - lastHeartRateSeenMs) <= HEART_RATE_MEMORY_MS
            if (calmeDepuisMin >= settings.minSleepDurationMin && heartRateRecent) {
                asleep = true
                sleepStartMs = t - (settings.minSleepDurationMin * 60000.0).toLong()
            }
        } else {
            // A night longer than the cap is not a night: the watch was left on a
            // table, or wake detection failed. Close it and start clean.
            val nightMinutes = (t - sleepStartMs) / 60000.0
            if (nightMinutes > MAX_NIGHT_MIN) {
                asleep = false
                recordNightEnd(t)
                phase = Phase.AWAKE
                return
            }
            val immobileDepuisMin = (t - lastMovementMs) / 60000.0
            // clear waking: distinct movement, or heart rate rising durably
            if (immobileDepuisMin < 3.0 && mouvement) asleep = false
            if (immobileDepuisMin < 1.0 && coeurActif) asleep = false
        }
        phase = if (asleep) Phase.ASLEEP else Phase.AWAKE
    }

    /** Records the night that just ended, clamped to a plausible length. */
    private fun recordNightEnd(t: Long) {
        if (currentQuality != 1.0 || sleepStartMs > 0L) {
            lastSleepQuality = currentQuality
            if (sleepStartMs > 0L) {
                lastNightHours = ((t - sleepStartMs) / 3_600_000.0)
                    .coerceIn(0.0, MAX_NIGHT_HOURS)
            }
        }
        sleepQuality = 1.0
    }

    /**
     * Instantaneous flows. Strain is computed first, because the passive
     * recharge while awake depends on it.
     *
     * For sleep, two distinct effects apply:
     *  - the recharge **rate** (`chargeNuit`), which depends on HRV;
     *  - the reachable **ceiling** (`nightCeiling`), which depends on the night
     *    quality. That ceiling is what keeps a bad night from reaching 100 %:
     *    without it, a long enough night always ended up saturated.
     */
    private fun computeFlows(t: Long) {
        strain = instantStrain()
        val ratio = (strain / settings.referenceStrain).coerceAtLeast(0.02)
        drainPerMin = (settings.drainPerHour / 60.0) * ratio

        chargePerMin = if (phase == Phase.ASLEEP) {
            settings.sleepCharge * earlyNightFactor(t) * nightHrvFactor() * sleepQuality
        } else {
            settings.maxAwakeRestCharge * restFactor(t)
        }
    }

    /** Reachable level ceiling during this night (0-100). */
    private fun nightCeiling(): Double = (sleepQuality * settings.maxLevel)
        .coerceIn(settings.minNightCeiling, settings.maxLevel)

    /**
     * Recovery is not uniform across the night: the early night carries most
     * of the deep sleep. With no stages available, a decreasing curve is
     * applied from falling asleep.
     */
    private fun earlyNightFactor(t: Long): Double {
        if (sleepStartMs <= 0L) return 1.0
        val heuresDepuisEndormissement = (t - sleepStartMs) / 3_600_000.0
        val bonus = settings.earlyNightBonus * Math.exp(-heuresDepuisEndormissement / 2.5)
        return 1.0 + bonus
    }

    /**
     * Quality of the current night (0-1), learned as readings come in.
     *
     * Three components, each bounded so that none can on its own ruin or
     * rescue the night:
     *  - **duration**: a short night recovers less (floor at 35 %);
     *  - **HRV**: a low night HRV points to poor recovery;
     *  - **temperature**: skin warmer than usual (fever, alcohol) lowers the
     *    quality.
     *
     * The default value (1.0) is used as long as there is not enough history
     * to judge.
     */
    private fun evaluateSleepQuality(t: Long) {
        if (!asleep) {
            // Waking: we remember the quality **and the duration** of the night
            // that just ended. Without it, the screen would show "0 h 00 of
            // sleep" as soon as we wake, which makes no sense.
            recordNightEnd(t)
            return
        }
        if (sleepStartMs <= 0L) return

        val heures = ((t - sleepStartMs) / 3_600_000.0).coerceAtLeast(0.0)
        // Duration: full quality from 7 h, degraded below.
        val partDuree = (heures / 7.0).coerceIn(0.0, 1.0)
        val noteDuree = 0.35 + 0.65 * partDuree

        // Night HRV compared with the personal reference.
        var noteVfc = 1.0
        if (rmssd > 0.0) {
            val ref = hrvReference.value()
            if (ref > 0.0) {
                noteVfc = (0.55 + 0.45 * (rmssd / ref)).coerceIn(0.55, 1.0)
            }
        }

        // Temperature: beyond +0.4 °C above the usual, penalty.
        var noteTemp = 1.0
        if (nightTemperature.isFinite() && nightTemperatureRef.isFinite()) {
            val ecart = nightTemperature - nightTemperatureRef
            noteTemp = (1.0 - 0.35 * ((ecart - 0.4) / 1.5).coerceIn(0.0, 1.0))
                .coerceIn(0.65, 1.0)
        }

        currentQuality = (noteDuree * 0.55 + noteVfc * 0.30 + noteTemp * 0.15)
            .coerceIn(settings.minSleepQuality, 1.0)
        sleepQuality = currentQuality
    }

    /**
     * Strain 0-100: the maximum between movement (measured continuously)
     * and heart (measured occasionally, but which catches intense efforts).
     * The movement reference is absolute, so strain keeps the same meaning
     * from one day to the next and from one person to the next.
     */
    private fun instantStrain(): Double {
        val ref = settings.referenceActivity.coerceAtLeast(0.3)
        val parMouvement = 100.0 * Math.pow(
            (activity / ref).coerceIn(0.0, 1.6), settings.activityExponent
        )

        var parCoeur = 0.0
        if (heartRate > 20.0) {
            val r = ((heartRate - effectiveRestingHeartRate) / reserve).coerceIn(0.0, 1.2)
            parCoeur = 100.0 * r / 0.55
        }

        var c = maxOf(parMouvement, parCoeur)
        // floor: the body burns even at rest (basal metabolism)
        c = maxOf(c, PLANCHER_CONTRAINTE)
        return (c.coerceIn(0.0, 100.0) * daytimeHrvFactor()).coerceIn(0.0, 100.0)
    }

    private fun daytimeHrvFactor(): Double {
        if (rmssd <= 0.0) return 1.0
        val ref = hrvReference.value()
        if (ref <= 0.0) return 1.0
        val ratio = rmssd / ref
        // low HRV => increased strain; high HRV => reduced strain
        return (1.0 + settings.lowHrvPenalty * (1.0 - ratio.coerceIn(0.0, 2.0)))
            .coerceIn(1.0 - settings.highHrvBonus, 1.0 + settings.lowHrvPenalty)
    }

    private fun nightHrvFactor(): Double {
        if (rmssd <= 0.0) return 1.0
        val ref = hrvReference.value()
        if (ref <= 0.0) return 1.0
        val ratio = (rmssd / ref).coerceIn(0.0, 1.5)
        return 0.75 + settings.nightHrvBonus * ratio
    }

    /** Passive recharge: zero in full activity, maximal late in the evening. */
    private fun restFactor(t: Long): Double {
        val h = localHour(t)
        val phaseSoir = ((h - 19.0) / 4.0).coerceIn(0.0, 1.0)
        val calme = (1.0 - strain / 35.0).coerceIn(0.0, 1.0)
        return phaseSoir * calme
    }

    private fun integrate(t: Long, dtMin: Double) {
        val jourCourant = dayIndex(t)
        if (jourCourant != accountingDay) {
            accountingDay = jourCourant
            pointsGained = 0.0
            pointsSpent = 0.0
        }
        val dCharge = chargePerMin * dtMin
        val dDecharge = drainPerMin * dtMin
        pointsGained += dCharge
        pointsSpent += dDecharge

        var nouveau = level + dCharge - dDecharge
        // During sleep, the night quality caps recharge: that is what tells a
        // good night (we graze 100 %) from a bad one.
        if (phase == Phase.ASLEEP) {
            nouveau = nouveau.coerceAtMost(nightCeiling())
        }
        level = nouveau.coerceIn(settings.minLevel, settings.maxLevel)
        tracker.add(t, level)
    }

    /** Sleep snapshot, exposed for the UI and the tests. */
    fun sleepSummary(): SleepSummary = SleepSummary(
        asleep = asleep,
        startMs = sleepStartMs,
        durationHours = if (asleep && sleepStartMs > 0L) {
            (updatedAtMs - sleepStartMs) / 3_600_000.0
        } else 0.0,
        qualite = if (asleep) sleepQuality else lastSleepQuality,
    )

    /** Frozen state, with no new reading: the age of the data is computed. */
    fun state(tMaintenantMs: Long = System.currentTimeMillis()): BatteryState {
        // -1 = no data received since start-up. Above all we do not use a very
        // large value: converted to Int for display, it overflows and produces
        // an absurd number of hours.
        val ageS = if (updatedAtMs == 0L) -1.0 else (tMaintenantMs - updatedAtMs) / 1000.0
        return BatteryState(
            level = level,
            strain = strain,
            chargePerMin = chargePerMin,
            drainPerMin = drainPerMin,
            phase = phase,
            heartRate = heartRate,
            rmssd = rmssd,
            activity = activity,
            measuredAtMs = measuredAtMs,
            updatedAtMs = updatedAtMs,
            dataAgeS = ageS,
            dataReceived = updatedAtMs > 0L && ageS in 0.0..(settings.staleDataMinutes * 60.0),
            pointsGainedToday = pointsGained,
            pointsSpentToday = pointsSpent,
            sleepQuality = if (asleep) sleepQuality else lastSleepQuality,
            sleepHours = if (asleep && sleepStartMs > 0L) {
                ((tMaintenantMs - sleepStartMs) / 3_600_000.0)
                    .coerceIn(0.0, MAX_NIGHT_HOURS)
            } else lastNightHours.coerceIn(0.0, MAX_NIGHT_HOURS),
            watchWorn = watchWorn,
        )
    }

    fun history(): List<HistoryPoint> = tracker.items()

    /**
     * Sleep tracking state, so it can be persisted.
     *
     * Without this, a restart in the middle of the night reset the night: the
     * screen then reported a duration counted from the restart, which is how a
     * full night ended up displayed as two hours.
     */
    fun sleepSnapshot(): SleepSnapshot = SleepSnapshot(
        asleep = asleep,
        startMs = sleepStartMs,
        currentQuality = currentQuality,
        lastQuality = lastSleepQuality,
        lastHours = lastNightHours,
    )

    /** Restores the sleep tracking state saved by [sleepSnapshot]. */
    fun restoreSleep(snapshot: SleepSnapshot) {
        asleep = snapshot.asleep
        sleepStartMs = snapshot.startMs
        currentQuality = snapshot.currentQuality
        lastSleepQuality = snapshot.lastQuality
        lastNightHours = snapshot.lastHours
        if (asleep) {
            sleepQuality = snapshot.currentQuality
            phase = Phase.ASLEEP
        }
    }

    /** Restarts from a known state (restore after the phone reboots). */
    fun restore(
        restoredLevel: Double,
        tMs: Long,
        restoredHeartRate: Double = 0.0,
        restoredStrain: Double = 0.0,
    ) {
        level = restoredLevel.coerceIn(settings.minLevel, settings.maxLevel)
        updatedAtMs = tMs
        accountingDay = dayIndex(tMs)
        // The last known vitals are restored too, so a freshly started app shows
        // the real heart rate and strain instead of dashes for the ~30 s before
        // the next reading arrives.
        if (restoredHeartRate > 0.0) heartRate = restoredHeartRate
        if (restoredStrain > 0.0) strain = restoredStrain
    }

    // ---- utilities --------------------------------------------------------
    private fun dayIndex(t: Long): Int {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = t
        return c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR)
    }

    private fun localHour(t: Long): Double {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = t
        return c.get(java.util.Calendar.HOUR_OF_DAY) +
            c.get(java.util.Calendar.MINUTE) / 60.0
    }

    companion object {
        /**
         * Strain floor: at strict rest the gauge drains slowly, as in the
         * validated model (~9 points per day).
         */
        const val PLANCHER_CONTRAINTE = 2.0

        /** Resting heart rate used until a reading has allowed learning it. */
        const val FC_REPOS_DEPART = 60.0

        /** Plausibility bounds of the learned resting heart rate. */
        const val FC_REPOS_MIN_PLAUSIBLE = 38.0
        const val FC_REPOS_MAX_PLAUSIBLE = 90.0

        /**
         * Longest night that can still be believed.
         *
         * Beyond sixteen hours the watch was left on a table (or wake detection
         * failed), not slept on. An unbounded night is how the screen once
         * reported 51 hours of sleep on a gauge stuck at 0 %.
         */
        /**
         * How long a heart-rate sample stays meaningful for sleep detection.
         *
         * The watch samples the optical sensor during its bursts, so several
         * minutes can separate two values even when it is worn.
         */
        /** After this long without a sample, the last heart rate stops counting. */
        const val HEART_RATE_STALE_MS = 30 * 60_000L

        const val HEART_RATE_MEMORY_MS = 15 * 60_000L

        const val MAX_NIGHT_MIN = 16 * 60.0
        const val MAX_NIGHT_HOURS = 16.0
    }
}

/** Rolling percentile over a bounded window, with a starting value. */
internal class RollingReference(
    private val quantile: Double,
    private val capacity: Int,
    private val initial: Double,
) {
    private val values = DoubleArray(capacity)
    private var n = 0
    private var i = 0

    fun add(v: Double) {
        if (v.isNaN() || v < 0.0) return
        values[i] = v
        i = (i + 1) % capacity
        if (n < capacity) n++
    }

    fun value(): Double {
        if (n < 30) return initial
        val copie = values.copyOf(n)
        copie.sort()
        val idx = ((n - 1) * quantile).toInt().coerceIn(0, n - 1)
        return copie[idx].coerceAtLeast(0.5)
    }
}

/** Exponential mean, for a reference that drifts slowly. */
internal class MovingAverage(private val alpha: Double, private val initial: Double) {
    private var v = Double.NaN

    fun add(x: Double) {
        if (x.isNaN() || x <= 0.0) return
        v = if (v.isNaN()) x else (1 - alpha) * v + alpha * x
    }

    fun value(): Double = if (v.isNaN()) initial else v
}

/**
 * Sliding history sampled in 5-minute buckets.
 *
 * The bucket is determined by integer division of time: two readings in the
 * same bucket overwrite the same point, and a reading that changes bucket
 * creates a point. Comparing against the **last point** would be a bug: since
 * that point is rewritten every time, the gap would never grow and the history
 * would stay stuck on a single value.
 */
internal class History(private val dureeMs: Long) {
    private val points = ArrayList<HistoryPoint>()
    private var lastBucket = Long.MIN_VALUE

    fun add(tMs: Long, level: Double) {
        val tranche = Math.floorDiv(tMs, TRANCHE_MS)
        when {
            tranche == lastBucket -> {
                // same bucket: we update the current point
                if (points.isNotEmpty()) {
                    points[points.size - 1] = HistoryPoint(tMs, level)
                } else {
                    points.add(HistoryPoint(tMs, level))
                }
            }
            tranche > lastBucket -> {
                points.add(HistoryPoint(tMs, level))
                lastBucket = tranche
            }
            else -> return                     // clock going backwards: ignored
        }

        // pruning: we keep only the requested window
        var retires = 0
        while (retires < points.size - 1 && tMs - points[retires].tMs > dureeMs) {
            retires++
        }
        if (retires > 0) points.subList(0, retires).clear()
    }

    fun items(): List<HistoryPoint> = points.toList()

    companion object {
        const val TRANCHE_MS = 5 * 60 * 1000L
    }
}
