package com.bodybattery.core

/**
 * Model parameters.
 *
 * Every tunable constant lives here. The defaults are **generic**: the app works
 * with no configuration at all, and then refines itself with the data of the
 * person wearing the watch.
 *
 * Guiding principle: an ordinary day consumes roughly what an ordinary night
 * restores, so the gauge neither drifts up nor down.
 */
data class Settings(
    /**
     * Resting heart rate, in bpm.
     *
     * `0.0` = **auto-calibrated**: the engine learns the lowest value observed
     * at rest. Only set it if you know your value and want to pin it.
     */
    val restingHeartRate: Double = 0.0,

    /**
     * Maximum heart rate, in bpm.
     *
     * `0.0` = **auto**: estimated with `220 − age`. Set it if you know it
     * (exercise test, watch that measured it).
     */
    val maxHeartRate: Double = 0.0,

    /** Age in years, used to estimate max heart rate when it is not supplied. */
    val age: Int = 30,

    /** Reference strain: the value of an “ordinary day”. */
    val referenceStrain: Double = 20.0,

    /**
     * Drain in points per hour when strain equals the reference.
     *
     * Calibrated on the owner's real days, not on a guess: the watch measures a
     * waking day at an acceleration standard deviation around 1 m/s2 (light
     * activity, with walks), which this model puts at a strain near 65. At the
     * previous value of 2.4 the gauge fell by **eight points an hour** and went
     * from 72 % in the early morning to 0 % in the early afternoon, while a
     * 7.6 h night only restores about 72 points over 9.5/h: the day cost twice
     * what the night gave back.
     *
     * A day has to cost about what a night restores, so the drain is halved:
     * 1.2 gives roughly four points an hour on such a day, 68 points over
     * seventeen waking hours. A near-empty gauge then means a heavy day, not an
     * ordinary one — and a real effort still empties it (a sustained strain of
     * 100 costs 6 points an hour).
     */
    val drainPerHour: Double = 1.2,

    /**
     * Standard deviation of acceleration (m/s²) corresponding to sustained
     * normal activity — walking. This is an **absolute reference**, not a
     * learned percentile: a learned reference collapses onto the data itself (if
     * the person moves little, everything becomes “intense”).
     *
     * Typical wrist acceleration standard deviations: still 0.02-0.1 · desk
     * 0.1-0.4 · walking 1-2 · brisk walking 2-4 · running 4-10.
     */
    val referenceActivity: Double = 1.5,
    val activityExponent: Double = 1.0,

    /**
     * Recharge during sleep, in points per minute.
     *
     * Wear OS does not expose sleep stages (manufacturers keep them in their own
     * sandbox), so deep / light / REM cannot be told apart. A single rate is
     * used instead, modulated by sleep quality and by a circadian curve that
     * reproduces the extra recovery of the early night.
     *
     * The rate has to clear a whole day **with a margin**: a 7.6 h night now
     * gives about 80 points against the ~68 an ordinary waking day costs. Below
     * that, a gauge that had emptied stayed empty for days — the point of a
     * night is to give the day back, not to barely cover it. The reachable
     * level is still capped by the night quality (`quality × 100`), which is
     * what keeps telling a good night from a short one.
     */
    val sleepCharge: Double = 0.165,

    /** Night awakenings: recharging continues, very slowly. */
    val nightWakeCharge: Double = 0.02,

    /** Extra recovery early in the night (the deep-sleep effect). */
    val earlyNightBonus: Double = 0.35,

    /** Passive recharge late in the evening, awake and at rest. */
    val maxAwakeRestCharge: Double = 0.010,

    /** HRV modulation: low HRV means increased strain. */
    val lowHrvPenalty: Double = 0.45,
    val highHrvBonus: Double = 0.20,

    /** Extra recharge when night HRV is high. */
    val nightHrvBonus: Double = 0.35,

    /**
     * Sleep detection.
     *
     * [stillActivityThreshold] separates a body at rest from one that moves. It
     * must stay **below** the movement of an awake seated person (~0.1-0.4
     * m/s²), otherwise a desk day would be taken for sleep — the mistake not to
     * repeat.
     *
     * Stillness is **accumulated** rather than required without interruption: a
     * real sleeper turns over every twenty minutes, and a strict "no movement"
     * rule is exactly why a whole night never opened in the journal.
     */
    val stillActivityThreshold: Double = 0.10,
    val minSleepDurationMin: Double = 30.0,

    /**
     * Activity that unambiguously means awake (walking, standing up), in m/s².
     * Well above a turn-over (0.2-0.9), well below a walk (1.5-4).
     */
    val wakeActivityThreshold: Double = 1.5,

    /**
     * Consecutive moving readings that mean a real waking.
     *
     * Isolated movements are turn-overs; three readings in a row are someone
     * who got up. The streak is broken by a still reading or by a gap longer
     * than [movementStreakWindowMin], so two movements twenty minutes apart are
     * not mistaken for sustained activity.
     */
    val wakeMovementReadings: Int = 3,
    val movementStreakWindowMin: Double = 10.0,

    /**
     * How far **above the learned resting heart rate** the heart must be for the
     * body to count as awake, in bpm.
     *
     * This is deliberately a margin, not an absolute value. A sleeping adult's
     * heart rate is routinely 55-70 bpm: an absolute threshold around 62 treated
     * a normal night as "activity", so the night never opened (or was woken by a
     * single sample) and the gauge never recharged. Resting rate is learned as
     * the physiological minimum, so resting + margin sits above sleep and below
     * a real waking.
     */
    val sleepHeartRateMargin: Double = 22.0,

    /** How long the heart must stay above the limit to count as a waking. */
    val wakeHeartRateSustainMin: Double = 3.0,

    /**
     * Consecutive readings without skin contact before a night is closed.
     *
     * The watch's availability flag flaps: it briefly reports OFF_BODY while the
     * optical sensor acquires a signal. Closing the night on the first such
     * reading is how a whole night was cut short at 03:54.
     */
    val offWristGraceReadings: Int = 3,

    /**
     * Longest gap between two readings that is still integrated as lived time.
     *
     * The watch dozes: at night its readings can be half an hour apart. Capping
     * the gap at two minutes — as the engine used to — threw away most of the
     * night and left the gauge unable to recharge even when sleep was detected.
     * The cap stays bounded so that a phone killed for hours cannot empty it:
     * at the highest drain that is about six points, not a collapse.
     */
    val maxIntegrationGapMin: Double = 30.0,

    /**
     * With no data for this long (minutes), the state is reported as stale.
     *
     * It has to stay above the watch's real cadence. The watch dozes at night:
     * Doze stretches its timer, so readings measured every 7 minutes reach the
     * phone 10 to 30 minutes apart. A shorter threshold marked a perfectly
     * healthy night as "stale data" between two readings.
     */
    val staleDataMinutes: Double = 30.0,

    /**
     * Sleep-quality bounds.
     *
     * `minSleepQuality` keeps a very bad night from destroying everything;
     * `minNightCeiling` sets the floor reachable on waking, so the gauge stays
     * usable even after a 3-hour night.
     */
    val minSleepQuality: Double = 0.30,
    val minNightCeiling: Double = 35.0,

    /** Gauge bounds. */
    val initialLevel: Double = 65.0,
    val minLevel: Double = 0.0,
    val maxLevel: Double = 100.0,
) {
    /** True when resting heart rate is supplied by the person (not learned). */
    val restingHeartRateProvided: Boolean get() = restingHeartRate in 35.0..110.0

    /** True when maximum heart rate is supplied by the person. */
    val maxHeartRateProvided: Boolean get() = maxHeartRate > 100.0

    /** Estimated maximum heart rate, when no value is supplied. */
    val estimatedMaxHeartRate: Double get() = (220.0 - age.coerceIn(10, 100)).toDouble()
}