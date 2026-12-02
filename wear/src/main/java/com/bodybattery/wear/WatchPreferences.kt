package com.bodybattery.wear

import android.content.Context

/**
 * Options that only concern the watch.
 *
 * They are kept apart from the phone's preferences on purpose: the watch is a
 * measuring device, so the only settings it needs are the ones that change how
 * it samples. Nothing here is sent to the phone, and nothing here changes the
 * exchange format.
 */
class WatchPreferences(context: Context) {

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /**
     * Fewer samples, longer battery life.
     *
     * The watch samples in short bursts; spacing them out divides the cost of
     * the sensors and of the radio almost proportionally. The price is a slower
     * reaction to a short movement: the gauge then averages over a longer
     * window. Off by default, because the default cadence is already the
     * compromise measured on the device.
     */
    var batterySaver: Boolean
        get() = prefs.getBoolean(KEY_BATTERY_SAVER, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BATTERY_SAVER, value).apply()
        }

    /**
     * True when the measurement was stopped on purpose.
     *
     * The screen starts collection by itself so that nobody has to remember to
     * do it after installing the app. That automatic start must not undo an
     * explicit "stop": the flag is persisted, and only the start button clears
     * it.
     */
    var stoppedByUser: Boolean
        get() = prefs.getBoolean(KEY_STOPPED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_STOPPED, value).apply()
        }

    /**
     * Minutes between two automatic syncs.
     *
     * The radio is what costs the most once the sensors are in bursts: sending
     * every reading kept Bluetooth busy all day. The default is two hours, and
     * a manual sync (phone or watch screen) always overrides it.
     */
    var syncIntervalMin: Long
        get() = prefs.getLong(KEY_SYNC_INTERVAL, DEFAULT_SYNC_INTERVAL_MIN)
        set(value) {
            prefs.edit()
                .putLong(KEY_SYNC_INTERVAL, value.coerceIn(MIN_SYNC_INTERVAL_MIN, MAX_SYNC_INTERVAL_MIN))
                .apply()
        }

    /** Durations offered by the settings screen, in minutes. */
    val syncIntervalChoices: List<Long> get() = SYNC_INTERVAL_CHOICES

    companion object {
        /** Two hours: the interval the app ships with. */
        const val DEFAULT_SYNC_INTERVAL_MIN = 120L
        const val MIN_SYNC_INTERVAL_MIN = 15L
        const val MAX_SYNC_INTERVAL_MIN = 12L * 60L

        /** What the settings screen offers. */
        val SYNC_INTERVAL_CHOICES = listOf(30L, 60L, 120L, 180L, 360L)

        private const val KEY_BATTERY_SAVER = "battery_saver"
        private const val KEY_STOPPED = "stopped_by_user"
        private const val KEY_SYNC_INTERVAL = "sync_interval_min"
    }
}