package com.bodybattery.ui

import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.widget.doAfterTextChanged
import com.bodybattery.KeepAliveReceiver
import com.bodybattery.Pairing
import com.bodybattery.Preferences
import com.bodybattery.R
import com.bodybattery.SharedState
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.widget.Toast
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText

/**
 * Settings screen: heart profile, appearance and language.
 *
 * Everything is optional. With nothing entered, maximum heart rate is estimated
 * from age and resting heart rate is learned from the readings — that is the
 * normal path for someone installing the app without knowing their numbers.
 *
 * Changes apply immediately; there is no “Save” button.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: Preferences

    override fun onCreate(savedInstanceState: Bundle?) {
        // The palette must be applied before `super.onCreate` to avoid a flash
        // of the wrong one during startup.
        prefs = Preferences(this)
        ThemeSupport.applyStyle(this, prefs.theme)
        ThemeSupport.applyNightMode(prefs.theme)

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_parametres)

        SharedState.setPreferences(prefs)

        findViewById<Toolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        configureProfile()
        configureAppearance()
        configureLanguage()
        configureReset()
        configureJournal()
        configureReliability()
    }

    // ----------------------------------------------------------------- profile

    private fun configureProfile() {
        val ageField = findViewById<TextInputEditText>(R.id.age_field)
        bindAgeField(ageField, prefs.age)

        val maxHrSlider = findViewById<Slider>(R.id.max_hr_slider)
        val maxHrValue = findViewById<TextView>(R.id.max_hr_value)
        val maxHrAuto = findViewById<MaterialSwitch>(R.id.max_hr_auto_switch)

        val restingHrSlider = findViewById<Slider>(R.id.resting_hr_slider)
        val restingHrValue = findViewById<TextView>(R.id.resting_hr_value)
        val restingHrAuto = findViewById<MaterialSwitch>(R.id.resting_hr_auto_switch)

        // --- maximum heart rate ---
        maxHrAuto.isChecked = !prefs.settings().maxHeartRateProvided
        maxHrSlider.isEnabled = !maxHrAuto.isChecked
        if (prefs.maxHeartRate > 0) maxHrSlider.value = prefs.maxHeartRate.toFloat()
        maxHrValue.text = maxHeartRateLabel(maxHrAuto.isChecked)

        maxHrAuto.setOnCheckedChangeListener { _, auto ->
            maxHrSlider.isEnabled = !auto
            if (auto) {
                prefs.maxHeartRate = 0
                maxHrValue.text = maxHeartRateLabel(true)
            } else {
                prefs.maxHeartRate = maxHrSlider.value.toInt()
                maxHrValue.text = "${prefs.maxHeartRate} bpm"
            }
            SharedState.applyProfile()
        }
        maxHrSlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            prefs.maxHeartRate = value.toInt()
            maxHrValue.text = "${prefs.maxHeartRate} bpm"
            maxHrAuto.isChecked = false
            SharedState.applyProfile()
        }

        // --- resting heart rate ---
        restingHrAuto.isChecked = !prefs.settings().restingHeartRateProvided
        restingHrSlider.isEnabled = !restingHrAuto.isChecked
        if (prefs.restingHeartRate > 0) restingHrSlider.value = prefs.restingHeartRate.toFloat()
        restingHrValue.text = restingHeartRateLabel(restingHrAuto.isChecked)

        restingHrAuto.setOnCheckedChangeListener { _, auto ->
            restingHrSlider.isEnabled = !auto
            if (auto) {
                prefs.restingHeartRate = 0
                restingHrValue.text = restingHeartRateLabel(true)
            } else {
                prefs.restingHeartRate = restingHrSlider.value.toInt()
                restingHrValue.text = "${prefs.restingHeartRate} bpm"
            }
            SharedState.applyProfile()
        }
        restingHrSlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            prefs.restingHeartRate = value.toInt()
            restingHrValue.text = "${prefs.restingHeartRate} bpm"
            restingHrAuto.isChecked = false
            SharedState.applyProfile()
        }
    }

    /**
     * The age field saves on every valid edit.
     *
     * Saving only on focus loss does not work: dismissing the keyboard usually
     * leaves focus inside the field, so `onFocusChange(false)` never fires and
     * the value was silently discarded. A text watcher stores each valid age as
     * it is typed; the focus listener is kept only to restore the last good
     * value when the field is left empty or out of range.
     */
    private fun bindAgeField(field: TextInputEditText, value: Int) {
        field.setText(value.toString())

        field.doAfterTextChanged { text ->
            val entered = text?.toString()?.trim()?.toIntOrNull()
            if (entered != null && entered in MIN_AGE..MAX_AGE) {
                prefs.age = entered
                SharedState.applyProfile()
            }
        }

        field.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) return@setOnFocusChangeListener
            val entered = field.text?.toString()?.trim()?.toIntOrNull()
            if (entered == null || entered !in MIN_AGE..MAX_AGE) {
                field.setText(prefs.age.toString())
            }
        }
    }

    private fun maxHeartRateLabel(auto: Boolean): String = if (auto) {
        getString(R.string.max_hr_auto_value, prefs.settings().estimatedMaxHeartRate.toInt())
    } else {
        "${prefs.maxHeartRate} bpm"
    }

    private fun restingHeartRateLabel(auto: Boolean): String =
        if (auto) getString(R.string.resting_hr_auto_value) else "${prefs.restingHeartRate} bpm"

    // ------------------------------------------------------------- appearance

    private fun configureAppearance() {
        val group = findViewById<RadioGroup>(R.id.theme_group)
        when (prefs.theme) {
            Preferences.Theme.SYSTEM -> group.check(R.id.theme_system)
            Preferences.Theme.DARK -> group.check(R.id.theme_dark)
            Preferences.Theme.LIGHT -> group.check(R.id.theme_light)
            Preferences.Theme.AMOLED -> group.check(R.id.theme_amoled)
        }
        group.setOnCheckedChangeListener { _, id ->
            val choice = when (id) {
                R.id.theme_dark -> Preferences.Theme.DARK
                R.id.theme_light -> Preferences.Theme.LIGHT
                R.id.theme_amoled -> Preferences.Theme.AMOLED
                else -> Preferences.Theme.SYSTEM
            }
            if (choice != prefs.theme) {
                prefs.theme = choice
                // Dark and AMOLED share the night mode, so AppCompat does not
                // rebuild the screen by itself in that case.
                if (!ThemeSupport.applyNightMode(choice)) recreate()
            }
        }

        val details = findViewById<MaterialSwitch>(R.id.technical_details_switch)
        details.isChecked = prefs.showTechnicalDetails
        details.setOnCheckedChangeListener { _, active -> prefs.showTechnicalDetails = active }

        findViewById<TextView>(R.id.tv_version).text =
            getString(R.string.version, installedVersion())
    }

    // --------------------------------------------------------------- language

    private fun configureLanguage() {
        val group = findViewById<RadioGroup>(R.id.language_group)
        when (prefs.language) {
            Preferences.Language.SYSTEM -> group.check(R.id.language_system)
            Preferences.Language.FRENCH -> group.check(R.id.language_french)
            Preferences.Language.ENGLISH -> group.check(R.id.language_english)
        }
        group.setOnCheckedChangeListener { _, id ->
            val choice = when (id) {
                R.id.language_french -> Preferences.Language.FRENCH
                R.id.language_english -> Preferences.Language.ENGLISH
                else -> Preferences.Language.SYSTEM
            }
            if (choice != prefs.language) {
                prefs.language = choice
                // Recreates the activities with the new locale.
                Preferences.applyLanguage(choice)
            }
        }
    }

    /**
     * Puts the gauge back to its starting value.
     *
     * A stuck state (a gauge at 0 % after a bogus night) must be recoverable
     * without reinstalling the app.
     */
    private fun configureReset() {
        findViewById<MaterialButton>(R.id.bouton_reinitialiser).setOnClickListener {
            SharedState.resetGauge()
            Toast.makeText(this, R.string.reset_gauge_done, Toast.LENGTH_SHORT).show()
        }
    }

    /** Lets the person ask again for the battery-optimisation exemption. */
    private fun configureReliability() {
        findViewById<MaterialButton>(R.id.bouton_exemption).setOnClickListener {
            KeepAliveReceiver.requestExemption(this)
        }
        findViewById<MaterialButton>(R.id.bouton_oubli_montre).setOnClickListener {
            confirmForgetWatch()
        }
    }

    /**
     * Forgetting the watch changes which device is accepted: the next one that
     * sends a reading is remembered instead. Easy to trigger by accident, so it
     * is confirmed.
     */
    private fun confirmForgetWatch() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.forget_watch_confirm_title)
            .setMessage(R.string.forget_watch_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.forget_watch_confirm_action) { _, _ ->
                Pairing(this).forgetWatch()
                Toast.makeText(this, R.string.forget_watch_done, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    /** Opens the journal, where the app explains what it has been doing. */
    private fun configureJournal() {
        findViewById<android.view.View>(R.id.carte_journal).setOnClickListener {
            startActivity(android.content.Intent(this, JournalActivity::class.java))
        }
        // The Drive backup is optional: this is only the way in.
        findViewById<android.view.View>(R.id.carte_drive).setOnClickListener {
            startActivity(android.content.Intent(this, DriveSettingsActivity::class.java))
        }
    }

    /** App version, read from the package (no BuildConfig needed). */
    private fun installedVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: PackageManager.NameNotFoundException) {
        "?"
    }

    private companion object {
        /** Plausible range for the age used to estimate maximum heart rate. */
        const val MIN_AGE = 10
        const val MAX_AGE = 100
    }
}