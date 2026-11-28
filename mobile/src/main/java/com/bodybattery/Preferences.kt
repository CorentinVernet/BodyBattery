package com.bodybattery

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.core.os.LocaleListCompat
import com.bodybattery.core.Settings

/**
 * App preferences: heart profile, appearance and language.
 *
 * The heart profile is **optional**: with nothing entered, the engine derives
 * maximum heart rate from age and learns resting heart rate from the readings.
 * The fields exist only to refine those values, or to pin down a known one.
 */
class Preferences(context: Context) {

    private val prefs = context.getSharedPreferences("body_battery", Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ heart

    /**
     * Age in years. Only used to estimate maximum heart rate (`220 − age`) as
     * long as no measured value is supplied.
     */
    var age: Int
        get() = prefs.getInt(KEY_AGE, DEFAULT_AGE)
        set(value) = prefs.edit { putInt(KEY_AGE, value.coerceIn(10, 100)) }

    /** Resting heart rate in bpm, or 0 to let the engine learn it. */
    var restingHeartRate: Int
        get() = prefs.getInt(KEY_RESTING_HR, 0)
        set(value) = prefs.edit { putInt(KEY_RESTING_HR, if (value in 35..110) value else 0) }

    /** Maximum heart rate in bpm, or 0 to estimate it from age. */
    var maxHeartRate: Int
        get() = prefs.getInt(KEY_MAX_HR, 0)
        set(value) = prefs.edit { putInt(KEY_MAX_HR, if (value > 100) value else 0) }

    /** Builds the engine settings from the current profile. */
    fun settings(): Settings = Settings(
        restingHeartRate = restingHeartRate.toDouble(),
        maxHeartRate = maxHeartRate.toDouble(),
        age = age,
    )

    // ------------------------------------------------------------- appearance

    var theme: Theme
        get() = when (prefs.getString(KEY_THEME, Theme.SYSTEM.name)) {
            Theme.DARK.name, LEGACY_THEME_DARK -> Theme.DARK
            Theme.LIGHT.name, LEGACY_THEME_LIGHT -> Theme.LIGHT
            Theme.AMOLED.name -> Theme.AMOLED
            else -> Theme.SYSTEM
        }
        set(value) = prefs.edit { putString(KEY_THEME, value.name) }

    var showTechnicalDetails: Boolean
        get() = prefs.getBoolean(KEY_DETAILS, false)
        set(value) = prefs.edit { putBoolean(KEY_DETAILS, value) }

    /**
     * True once the battery-optimisation exemption has been requested on its own.
     *
     * The system dialog is only shown once at first launch; the Settings button
     * can always ask again.
     */
    var exemptionAsked: Boolean
        get() = prefs.getBoolean(KEY_EXEMPTION_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_EXEMPTION_ASKED, value) }

    // --------------------------------------------------------------- language

    /**
     * Language of the app.
     *
     * [Language.SYSTEM] clears the override so Android picks the device
     * language; the other values force a specific locale, whatever the phone is
     * set to. French and English ship with the app, and any other system
     * language simply falls back to English.
     */
    var language: Language
        get() = when (prefs.getString(KEY_LANGUAGE, Language.SYSTEM.name)) {
            Language.FRENCH.name -> Language.FRENCH
            Language.ENGLISH.name -> Language.ENGLISH
            else -> Language.SYSTEM
        }
        set(value) = prefs.edit { putString(KEY_LANGUAGE, value.name) }

    enum class Theme { SYSTEM, DARK, LIGHT, AMOLED }

    enum class Language { SYSTEM, FRENCH, ENGLISH }

    companion object {
        /** Neutral age: neither personal nor absurd for the max heart-rate estimate. */
        const val DEFAULT_AGE = 30

        /** BCP 47 tag for a forced language, or null to follow the system. */
        fun languageTag(language: Language): String? = when (language) {
            Language.FRENCH -> "fr"
            Language.ENGLISH -> "en"
            Language.SYSTEM -> null
        }

        /**
         * Applies the language app-wide.
         *
         * `setApplicationLocales` recreates the running activities and also
         * stores the choice, so the next launch keeps it — no extra code needed
         * on Android 13+, and `AppLocalesMetadataHolderService` handles older
         * versions (see the manifest).
         */
        fun applyLanguage(language: Language) {
            val tag = languageTag(language)
            val locales = if (tag == null) LocaleListCompat.getEmptyLocaleList()
            else LocaleListCompat.forLanguageTags(tag)
            if (AppCompatDelegate.getApplicationLocales() != locales) {
                AppCompatDelegate.setApplicationLocales(locales)
            }
        }

        private const val KEY_AGE = "age"
        private const val KEY_RESTING_HR = "resting_hr"
        private const val KEY_MAX_HR = "max_hr"
        private const val KEY_THEME = "theme"
        private const val KEY_DETAILS = "details"
        private const val KEY_EXEMPTION_ASKED = "exemption_asked"
        private const val KEY_LANGUAGE = "language"

        // Theme names written by builds that used French enum constants. Kept so
        // an existing choice survives the switch to English, instead of silently
        // falling back to the system theme.
        private const val LEGACY_THEME_DARK = "SOMBRE"
        private const val LEGACY_THEME_LIGHT = "CLAIR"
    }
}