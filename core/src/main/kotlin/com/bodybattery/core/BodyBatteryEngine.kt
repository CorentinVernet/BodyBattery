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
class BodyBatteryEngine(
    settings: Settings = Settings(),
    /**
     * When false, the phone does not infer sleep from the stream: the watch
     * detects the night and sends it once, at waking, through [applyNight].
     */
    private val selfDetectSleep: Boolean = true,
) {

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

    /**
     * Minutes of genuinely calm time accumulated since the last clear waking.
     *
     * Accumulating instead of requiring an uninterrupted block is what lets a
     * normal night open: the journal shows the watch moving every twenty to
     * thirty minutes (turning over), which reset a strict "no movement" timer
     * for ever.
     */
    private var calmMinutes = 0.0

    /** Consecutive moving readings, broken by a still one or by a long gap. */
    private var movementStreak = 0

    /** Last moment a real heart-rate sample was received. */
    private var lastHeartRateSeenMs = 0L

    /** First moment of the current run of elevated heart-rate samples. */
    private var elevatedHeartRateSinceMs = 0L

    /** Consecutive readings reporting that the watch is not on the wrist. */
    private var consecutiveOffWrist = 0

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
    @Synchronized
    fun updateSettings(nouveaux: Settings) {
        settings = nouveaux
    }

    /**
     * Integrates a reading. `tMaintenantMs` is the phone clock: it is used as
     * the time base so that the watch clock drift does not skew the
     * integration.
     */
    @Synchronized
    fun add(reading: Reading, tMaintenantMs: Long): BatteryState {
        val t = if (tMaintenantMs > 0) tMaintenantMs else System.currentTimeMillis()

        // First packet: we set the time base without integrating.
        if (updatedAtMs == 0L) {
            updatedAtMs = t
            measuredAtMs = reading.watchTimeMs
            accountingDay = dayIndex(t)
            applyReading(reading)
            if (reading.heartRate > 20.0) lastHeartRateSeenMs = t
            tracker.add(t, level)
            return state(t)
        }

        var dtMin = (t - updatedAtMs) / 60000.0
        // A gap (watch removed, app killed) must not empty the gauge. The cap has
        // to stay above the watch's real cadence though: it dozes at night and
        // its readings can be half an hour apart, and a two-minute cap simply
        // threw those minutes away — the night then recharged almost nothing.
        if (dtMin < 0) dtMin = 0.0
        if (dtMin > settings.maxIntegrationGapMin) dtMin = settings.maxIntegrationGapMin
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
        updatePhase(t, reading, dtMin)
        evaluateSleepQuality(t)
        computeFlows(t)
        integrate(t, dtMin)

        if (dtMin > 0.0) tracker.add(t, level)
        return state(t)
    }

    /**
     * Applies a night detected on the watch, received once at waking.
     *
     * The watch is the authority on sleep because it measures it; the phone only
     * applies the result. The recharge rate is the same sleep model as before,
     * but integrated over the whole night at once:
     *
     *  - the rate uses the mean of the early-night curve over the night;
     *  - the reachable level is capped by the night quality;
     *  - the night is recorded so the screen shows its real duration.
     *
     * The stream kept draining the gauge overnight (the phone treated it as
     * awake), so adding the recharge here is the net of the night.
     */
    @Synchronized
    fun applyNight(report: SleepReport, nowMs: Long = System.currentTimeMillis()) {
        val hours = (report.durationMin / 60.0).coerceIn(0.0, MAX_NIGHT_HOURS)
        if (hours <= 0.0) return
        val quality = report.quality.coerceIn(settings.minSleepQuality, 1.0)
        val recharge = settings.sleepCharge * averageEarlyNightFactor(hours) *
            nightHrvFactor() * quality * hours * 60.0
        val ceiling = (quality * settings.maxLevel)
            .coerceIn(settings.minNightCeiling, settings.maxLevel)
        level = (level + recharge)
            .coerceAtMost(ceiling)
            .coerceIn(settings.minLevel, settings.maxLevel)
        pointsGained += recharge
        lastNightHours = hours
        lastSleepQuality = quality
        currentQuality = quality
        sleepQuality = quality
        sleepStartMs = 0L
        asleep = false
        phase = Phase.AWAKE
        tracker.add(nowMs, level)
    }

    /** Mean of the early-night recovery curve over a night of [hours]. */
    private fun averageEarlyNightFactor(hours: Double): Double {
        if (hours <= 0.0) return 1.0
        val tau = 2.5
        return 1.0 + settings.earlyNightBonus * (tau / hours) *
            (1.0 - Math.exp(-hours / tau))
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

    /**
     * Sleep = accumulated calm plus a heart rate that is **not elevated**.
     *
     * Two things had to change after reading the journal:
     *
     *  - the heart-rate criterion is relative to the learned resting rate, not
     *    an absolute value. A sleeping adult's heart rate is routinely 55-70
     *    bpm, so an absolute threshold around 62 counted a normal night as
     *    "activity": the night never opened, or one sample at 03:54 woke it;
     *  - calm time is **accumulated**. A real sleeper turns over every twenty
     *    minutes, and the old rule reset a thirty-minute timer on every bump,
     *    so the night was reported as barely an hour.
     *
     * A waking is a clear signal only: a strong movement, three moving readings
     * in a row, or a heart rate that stays elevated. One optical sample or one
     * turn-over is noise, not a waking.
     */
    private fun updatePhase(t: Long, m: Reading, dtMin: Double) {
        if (!selfDetectSleep) {
            // The night is detected on the watch and applied once at waking.
            // The stream only drains the gauge; there is no double counting.
            asleep = false
            sleepStartMs = 0L
            phase = Phase.AWAKE
            return
        }

        // Off the wrist, stillness and a missing heart rate are indistinguishable
        // from sleep — and that is exactly how a "night" ran for more than 90
        // hours while the watch sat on its charger. Without skin contact there is
        // no sleep to record, so the night ends there.
        //
        // But not on the first reading: the availability flag flaps (it reports
        // OFF_BODY for a moment while the PPG acquires a signal). The journal
        // shows a whole night cut short by one such reading at 03:54.
        consecutiveOffWrist = if (m.watchWorn) 0 else consecutiveOffWrist + 1
        if (consecutiveOffWrist >= settings.offWristGraceReadings) {
            if (asleep) {
                asleep = false
                recordNightEnd(t)
            }
            calmMinutes = 0.0
            movementStreak = 0
            phase = Phase.AWAKE
            return
        }

        val still = m.activity < settings.stillActivityThreshold
        val strongMovement = m.activity >= settings.wakeActivityThreshold

        // Stillness is accumulated: a turn-over adds nothing but does not erase
        // the calm already earned. A strong movement or a long silence does.
        if (still && m.watchWorn) {
            calmMinutes = (calmMinutes + dtMin).coerceAtMost(MAX_NIGHT_HOURS * 60.0)
        } else if (strongMovement) {
            calmMinutes = 0.0
        }

        movementStreak = when {
            still -> 0
            dtMin <= settings.movementStreakWindowMin -> movementStreak + 1
            else -> 1
        }

        // A remembered heart rate only says something about the present while it
        // is recent, and only while a value is actually held: the stale guard
        // above zeroes it after half an hour of silence.
        val heartRateFresh = heartRate > 0.0 && lastHeartRateSeenMs > 0L &&
            (t - lastHeartRateSeenMs) <= HEART_RATE_MEMORY_MS
        val coeurActif = heartRateFresh && heartRate >= sleepHeartRateLimit()
        if (coeurActif) {
            if (elevatedHeartRateSinceMs == 0L) elevatedHeartRateSinceMs = t
        } else {
            elevatedHeartRateSinceMs = 0L
        }

        if (!asleep) {
            // A night needs a living heart behind it. A watch lying on a table is
            // still with no heart rate at all, and declaring sleep there is how a
            // bogus half-hour night showed up in the journal while nobody was
            // wearing it. At least one real sample must be recent.
            if (calmMinutes >= settings.minSleepDurationMin &&
                heartRateFresh && !coeurActif
            ) {
                asleep = true
                // The night starts when the calm did, not when it was noticed.
                sleepStartMs = t - (calmMinutes * 60000.0).toLong()
            }
        } else {
            // A night longer than the cap is not a night: the watch was left on a
            // table, or wake detection failed. Close it and start clean.
            val nightMinutes = (t - sleepStartMs) / 60000.0
            if (nightMinutes > MAX_NIGHT_MIN) {
                asleep = false
                recordNightEnd(t)
                calmMinutes = 0.0
                movementStreak = 0
                phase = Phase.AWAKE
                return
            }
            val hrEleveDepuisMin = if (elevatedHeartRateSinceMs > 0L) {
                (t - elevatedHeartRateSinceMs) / 60000.0
            } else {
                0.0
            }
            val reveil = strongMovement ||
                movementStreak >= settings.wakeMovementReadings ||
                hrEleveDepuisMin >= settings.wakeHeartRateSustainMin
            if (reveil) {
                asleep = false
                recordNightEnd(t)
                // A waking interrupts the calm: falling back asleep must be
                // earned by another full calm period, not granted instantly.
                calmMinutes = 0.0
                movementStreak = 0
            }
        }
        phase = if (asleep) Phase.ASLEEP else Phase.AWAKE
    }

    /**
     * Heart rate above which the body counts as awake.
     *
     * Resting rate is learned as the physiological minimum, so this sits above a
     * normal sleeping heart rate and below a real waking.
     */
    private fun sleepHeartRateLimit(): Double =
        (effectiveRestingHeartRate + settings.sleepHeartRateMargin)
            .coerceAtLeast(MIN_SLEEP_HEART_RATE_LIMIT)

    /** Records the night that just ended, clamped to a plausible length. */
    private fun recordNightEnd(t: Long) {
        // Idempotent: `evaluateSleepQuality` calls this on every waking reading,
        // and a second call must not overwrite the night with a zero length.
        if (sleepStartMs > 0L) {
            lastSleepQuality = currentQuality
            lastNightHours = ((t - sleepStartMs) / 3_600_000.0)
                .coerceIn(0.0, MAX_NIGHT_HOURS)
            sleepStartMs = 0L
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
    @Synchronized
    fun sleepSummary(): SleepSummary = SleepSummary(
        asleep = asleep,
        startMs = sleepStartMs,
        durationHours = if (asleep && sleepStartMs > 0L) {
            (updatedAtMs - sleepStartMs) / 3_600_000.0
        } else 0.0,
        qualite = if (asleep) sleepQuality else lastSleepQuality,
    )

    /** Frozen state, with no new reading: the age of the data is computed. */
    @Synchronized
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

    @Synchronized
    fun history(): List<HistoryPoint> = tracker.items()

    /**
     * Sleep tracking state, so it can be persisted.
     *
     * Without this, a restart in the middle of the night reset the night: the
     * screen then reported a duration counted from the restart, which is how a
     * full night ended up displayed as two hours.
     */
    @Synchronized
    fun sleepSnapshot(): SleepSnapshot = SleepSnapshot(
        asleep = asleep,
        startMs = sleepStartMs,
        currentQuality = currentQuality,
        lastQuality = lastSleepQuality,
        lastHours = lastNightHours,
    )

    /** Restores the sleep tracking state saved by [sleepSnapshot]. */
    @Synchronized
    fun restoreSleep(snapshot: SleepSnapshot) {
        asleep = snapshot.asleep
        sleepStartMs = snapshot.startMs
        currentQuality = snapshot.currentQuality
        lastSleepQuality = snapshot.lastQuality
        lastNightHours = snapshot.lastHours
        // The calm accumulated before the restart is unknown; requiring a fresh
        // period is safer than trusting a stale counter.
        calmMinutes = 0.0
        movementStreak = 0
        if (asleep) {
            sleepQuality = snapshot.currentQuality
            phase = Phase.ASLEEP
        }
    }

    /** Restarts from a known state (restore after the phone reboots). */
    @Synchronized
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

        /**
         * Floor of the waking heart-rate limit.
         *
         * With a very low learned resting rate the margin alone would sit below a
         * normal sleeping heart rate; this keeps the limit plausible.
         */
        const val MIN_SLEEP_HEART_RATE_LIMIT = 70.0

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
         * After this long without a sample, the last heart rate stops counting.
         *
         * The strain must not be driven by a heart that is no longer being
         * measured: the journal showed a watch taken off feeding its last value
         * for hours, draining the gauge at 3.6 points an hour.
         */
        const val HEART_RATE_STALE_MS = 30 * 60_000L

        /**
         * How long a heart-rate sample stays meaningful for sleep detection.
         *
         * The watch samples the optical sensor during its bursts, so several
         * minutes can separate two values even when it is worn.
         */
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
