package com.bodybattery.ui

import android.app.Activity
import androidx.appcompat.app.AppCompatDelegate
import com.bodybattery.Preferences
import com.bodybattery.R

/**
 * Applies the chosen palette to an activity.
 *
 * Material's night mode only has two states, so the AMOLED theme — every surface
 * pure black, so an OLED panel switches those pixels off — is a **separate
 * style**. It has to be set before `super.onCreate`, otherwise the activity
 * inflates its content view with the wrong palette and flashes grey.
 *
 * Both entry points are small on purpose: a new screen only has to call
 * [applyStyle] and [applyNightMode] at the top of `onCreate`.
 */
object ThemeSupport {

    /**
     * Selects the style for [theme].
     *
     * Must be called **before** `super.onCreate` in every activity of the app.
     */
    fun applyStyle(activity: Activity, theme: Preferences.Theme) {
        activity.setTheme(
            if (theme == Preferences.Theme.AMOLED) {
                R.style.Theme_BodyBattery_Amoled
            } else {
                R.style.Theme_BodyBattery
            },
        )
    }

    /**
     * Applies the day/night mode app-wide.
     *
     * Dark and AMOLED share the night mode, so switching between those two does
     * not recreate the activities by itself: the caller must call `recreate()`
     * when this returns `false`, otherwise the change is only visible on the
     * next cold start.
     *
     * @return true when the night mode changed (AppCompat recreates the
     *         activities), false when the caller has to recreate itself.
     */
    fun applyNightMode(theme: Preferences.Theme): Boolean {
        val mode = when (theme) {
            Preferences.Theme.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            Preferences.Theme.DARK, Preferences.Theme.AMOLED -> AppCompatDelegate.MODE_NIGHT_YES
            Preferences.Theme.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        }
        if (AppCompatDelegate.getDefaultNightMode() == mode) return false
        AppCompatDelegate.setDefaultNightMode(mode)
        return true
    }
}