package com.bodybattery.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import com.bodybattery.Preferences
import com.bodybattery.R
import com.bodybattery.drive.DriveBackup
import com.bodybattery.drive.GoogleAuth
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Optional backup to the person's own Google Drive.
 *
 * Nothing happens without an explicit gesture: the account is connected here,
 * the copy is uploaded here, and the connection can be forgotten here. The
 * explanation on screen says exactly what is stored where, so the choice is
 * informed.
 */
class DriveSettingsActivity : AppCompatActivity() {

    private lateinit var auth: GoogleAuth
    private lateinit var tvStatus: TextView
    private lateinit var tvAccount: TextView
    private lateinit var tvLast: TextView
    private lateinit var tvNotConfigured: TextView
    private lateinit var boutonConnect: MaterialButton
    private lateinit var boutonBackup: MaterialButton
    private lateinit var boutonRestore: MaterialButton
    private lateinit var boutonDisconnect: MaterialButton

    private val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val prefs = Preferences(this)
        Preferences.applyLanguage(prefs.language)
        ThemeSupport.applyStyle(this, prefs.theme)
        ThemeSupport.applyNightMode(prefs.theme)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_drive)

        auth = GoogleAuth(this)

        findViewById<Toolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        tvStatus = findViewById(R.id.tv_drive_status)
        tvAccount = findViewById(R.id.tv_drive_account)
        tvLast = findViewById(R.id.tv_drive_last)
        tvNotConfigured = findViewById(R.id.tv_drive_not_configured)
        boutonConnect = findViewById(R.id.bouton_connect)
        boutonBackup = findViewById(R.id.bouton_backup)
        boutonRestore = findViewById(R.id.bouton_restore)
        boutonDisconnect = findViewById(R.id.bouton_disconnect)

        boutonConnect.setOnClickListener { connect() }
        boutonBackup.setOnClickListener { backup() }
        boutonRestore.setOnClickListener { confirmRestore() }
        boutonDisconnect.setOnClickListener { confirmDisconnect() }

        render()
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the browser must leave the screen usable, whether the
        // sign-in finished, failed or was abandoned.
        busy = false
        render()
    }

    // ------------------------------------------------------------------ render

    private fun render() {
        tvNotConfigured.visibility = if (auth.isConfigured) View.GONE else View.VISIBLE

        val connected = auth.isConnected
        tvStatus.setText(
            when {
                !auth.isConfigured -> R.string.drive_status_unavailable
                connected -> R.string.drive_status_connected
                else -> R.string.drive_status_disconnected
            },
        )

        val account = auth.account
        if (connected && !account.isNullOrBlank()) {
            tvAccount.text = getString(R.string.drive_account, account)
            tvAccount.visibility = View.VISIBLE
        } else {
            tvAccount.visibility = View.GONE
        }

        val last = auth.lastBackupAt()
        tvLast.text = if (last > 0L) {
            getString(R.string.drive_last_backup, dateFormat.format(Date(last)))
        } else {
            getString(R.string.drive_never)
        }

        boutonConnect.visibility = if (!connected && auth.isConfigured) View.VISIBLE else View.GONE
        boutonBackup.visibility = if (connected) View.VISIBLE else View.GONE
        boutonRestore.visibility = if (connected) View.VISIBLE else View.GONE
        boutonDisconnect.visibility = if (connected) View.VISIBLE else View.GONE

        setEnabled(!busy)
    }

    private fun setEnabled(enabled: Boolean) {
        listOf(boutonConnect, boutonBackup, boutonRestore, boutonDisconnect).forEach {
            it.isEnabled = enabled
        }
    }

    // ----------------------------------------------------------------- actions

    /**
     * Opens the system browser on Google's consent page.
     *
     * The app is listening on a loopback address: Google brings the code back
     * there, and the callback below runs on a worker thread.
     */
    private fun connect() {
        val url = auth.authorize { error ->
            runOnUiThread { onAuthorized(error) }
        }
        if (url == null) {
            Toast.makeText(this, R.string.drive_not_configured_short, Toast.LENGTH_LONG).show()
            return
        }
        busy = true
        setEnabled(false)
        tvStatus.setText(R.string.drive_waiting_browser)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            busy = false
            Toast.makeText(this, R.string.drive_no_browser, Toast.LENGTH_LONG).show()
            render()
        }
    }

    private fun onAuthorized(error: String?) {
        busy = false
        // An abandoned browser is not a failure: the screen simply comes back.
        if (error != GoogleAuth.TIMEOUT_RESULT) {
            Toast.makeText(
                this,
                if (error == null) {
                    getString(R.string.drive_connected)
                } else {
                    getString(R.string.drive_failed, error)
                },
                Toast.LENGTH_LONG,
            ).show()
        }
        render()
    }

    /**
     * Backup runs on a worker thread: it is a network call, and the screen must
     * stay responsive while the person waits for it.
     */
    private fun backup() {
        if (busy) return
        busy = true
        setEnabled(false)
        tvStatus.setText(R.string.drive_working)
        Thread {
            val outcome = DriveBackup.backup(this, auth)
            runOnUiThread {
                busy = false
                Toast.makeText(
                    this,
                    if (outcome.ok) {
                        getString(R.string.drive_backup_done, outcome.detail)
                    } else {
                        getString(R.string.drive_backup_failed, outcome.detail)
                    },
                    Toast.LENGTH_LONG,
                ).show()
                render()
            }
        }.start()
    }

    private fun confirmRestore() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.drive_restore_confirm_title)
            .setMessage(R.string.drive_restore_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.drive_restore) { _, _ -> restore() }
            .show()
    }

    private fun restore() {
        if (busy) return
        busy = true
        setEnabled(false)
        tvStatus.setText(R.string.drive_working)
        Thread {
            val outcome = DriveBackup.restore(this, auth)
            runOnUiThread {
                busy = false
                Toast.makeText(
                    this,
                    if (outcome.ok) {
                        getString(R.string.drive_restore_done, outcome.detail)
                    } else {
                        getString(R.string.drive_restore_failed, outcome.detail)
                    },
                    Toast.LENGTH_LONG,
                ).show()
                render()
            }
        }.start()
    }

    private fun confirmDisconnect() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.drive_disconnect_confirm_title)
            .setMessage(R.string.drive_disconnect_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.drive_disconnect) { _, _ ->
                auth.disconnect()
                Toast.makeText(this, R.string.drive_disconnect_done, Toast.LENGTH_SHORT).show()
                render()
            }
            .show()
    }
}