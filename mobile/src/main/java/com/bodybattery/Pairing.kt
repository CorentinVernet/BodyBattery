package com.bodybattery

import android.content.Context

/**
 * Binds this phone to one watch, generically.
 *
 * The address lives in the app's private preferences only: it is never written
 * to the journal, to a log or to the repository. Until the first valid reading,
 * any bonded watch is accepted; afterwards another bonded device is refused, so
 * a paired accessory cannot inject readings. Settings can clear it.
 */
class Pairing(context: Context) {

    private val prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    /** Watch this phone is bound to, or null before the first valid reading. */
    var watchAddress: String?
        get() = prefs.getString(KEY_WATCH, null)
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_WATCH) else putString(KEY_WATCH, value)
            }.apply()
        }

    fun forgetWatch() {
        watchAddress = null
    }

    private companion object {
        const val KEY_WATCH = "watch_address"
    }
}