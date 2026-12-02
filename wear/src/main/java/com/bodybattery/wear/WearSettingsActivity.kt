package com.bodybattery.wear

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat

/**
 * Watch settings: the few options that belong to the measuring side.
 *
 * Kept short on purpose — one group for the measurement, one for the phone, one
 * line about the app. Everything applies immediately: there is no "save".
 */
class WearSettingsActivity : AppCompatActivity() {

    private lateinit var prefs: WatchPreferences
    private lateinit var pairing: WatchPairing

    private lateinit var tvEtat: TextView
    private lateinit var tvTelephone: TextView
    private lateinit var switchEconomie: SwitchCompat
    private lateinit var boutonOubli: Button
    private lateinit var tvSyncValue: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_watch_settings)

        prefs = WatchPreferences(this)
        pairing = WatchPairing(this)

        tvEtat = findViewById(R.id.ws_etat)
        tvTelephone = findViewById(R.id.ws_telephone)
        switchEconomie = findViewById(R.id.ws_economie)
        boutonOubli = findViewById(R.id.ws_oubli)
        tvSyncValue = findViewById(R.id.ws_sync_value)

        findViewById<ImageButton>(R.id.ws_retour).setOnClickListener { finish() }

        switchEconomie.isChecked = prefs.batterySaver
        switchEconomie.setOnCheckedChangeListener { _, checked -> prefs.batterySaver = checked }

        findViewById<View>(R.id.ws_ligne_sync).setOnClickListener { choisirIntervalle() }

        boutonOubli.setOnClickListener { confirmerOubli() }

        findViewById<TextView>(R.id.ws_apropos).text =
            getString(R.string.about_line, installedVersion(), getString(R.string.about_text))

        afficherEtat()
    }

    override fun onResume() {
        super.onResume()
        afficherEtat()
    }

    private fun afficherEtat() {
        val sent = WatchState.nbPaquetsEnvoyes
        tvEtat.text = when {
            !WatchState.collecteEnCours -> getString(R.string.collection_stopped)
            sent > 0L -> getString(R.string.state_running_count, sent)
            else -> getString(R.string.collection_running)
        }

        val lie = pairing.phoneAddress != null
        tvTelephone.text = if (lie) getString(R.string.phone_linked) else getString(R.string.phone_not_linked)
        // Forgetting is only meaningful when a phone is remembered.
        boutonOubli.isEnabled = lie
        boutonOubli.alpha = if (lie) 1f else 0.4f

        switchEconomie.isChecked = prefs.batterySaver

        tvSyncValue.text = intervalLabel(prefs.syncIntervalMin)
    }

    /** "30 min", "2 h": what the row shows. */
    private fun intervalLabel(minutes: Long): String = if (minutes < 60L) {
        getString(R.string.interval_minutes, minutes.toInt())
    } else {
        getString(R.string.interval_hours, (minutes / 60L).toInt())
    }

    /**
     * Picks how often the watch syncs on its own.
     *
     * A manual sync is never blocked by this: it is the automatic cycle that the
     * setting spaces out.
     */
    private fun choisirIntervalle() {
        val choices = prefs.syncIntervalChoices
        val labels = choices.map { intervalLabel(it) }.toTypedArray()
        val current = choices.indexOfFirst { it == prefs.syncIntervalMin }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.sync_interval)
            .setSingleChoiceItems(labels, current) { dialog, which ->
                prefs.syncIntervalMin = choices[which]
                tvSyncValue.text = intervalLabel(prefs.syncIntervalMin)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Forgetting the phone is irreversible from here: the next phone that
     * answers becomes the one used. It is confirmed, like stopping the
     * measurement.
     */
    private fun confirmerOubli() {
        confirmOnWatch(
            context = this,
            title = R.string.forget_phone_confirm_title,
            message = R.string.forget_phone_confirm_message,
            action = R.string.forget_phone_confirm_action,
        ) {
            pairing.forgetPhone()
            Toast.makeText(this, R.string.phone_forgotten, Toast.LENGTH_SHORT).show()
            afficherEtat()
        }
    }

    /** App version, read from the package (no BuildConfig needed). */
    private fun installedVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: PackageManager.NameNotFoundException) {
        "?"
    }
}