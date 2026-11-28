package com.bodybattery.wear

import android.content.Context

/**
 * Binds this watch to one phone, generically.
 *
 * The address lives in the watch's private preferences only: it is never written
 * to a log or to the repository. Until the first valid state reply, any paired
 * phone may answer; afterwards only that phone is contacted, with no fallback.
 * The watch screen can clear it.
 */
class WatchPairing(context: Context) {

    private val prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    /** Phone this watch is bound to, or null before the first valid reply. */
    var phoneAddress: String?
        get() = prefs.getString(KEY_PHONE, null)
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_PHONE) else putString(KEY_PHONE, value)
            }.apply()
        }

    fun forgetPhone() {
        phoneAddress = null
    }

    private companion object {
        const val KEY_PHONE = "phone_address"
    }
}