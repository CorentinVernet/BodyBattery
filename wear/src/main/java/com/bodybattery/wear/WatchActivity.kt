package com.bodybattery.wear

import android.Manifest
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.bodybattery.core.Phase

/**
 * Watch screen: the gauge sent back by the phone, the state of the collection
 * and the two actions that matter (start / stop, settings).
 *
 * The screen is deliberately quiet: it refreshes every 30 s, because the gauge
 * moves by a few points an hour and waking the display for nothing is the
 * simplest way to empty a watch.
 */
class WatchActivity : AppCompatActivity() {

    private lateinit var battery: WearBatteryView
    private lateinit var tvStatut: TextView
    private lateinit var tvSousStatut: TextView
    private lateinit var tvBatterieMontre: TextView
    private lateinit var button: Button

    private var running = false
    private val handler = Handler(Looper.getMainLooper())

    // The screen does not need to be refreshed often: the gauge moves by a few
    // points per hour. A refresh every 30 s is enough and avoids waking the
    // screen for nothing.
    private val maj = object : Runnable {
        override fun run() {
            afficherEtat()
            handler.postDelayed(this, 30_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_watch)

        battery = findViewById(R.id.w_batterie)
        tvStatut = findViewById(R.id.w_statut)
        tvSousStatut = findViewById(R.id.w_sous_statut)
        tvBatterieMontre = findViewById(R.id.w_batterie_montre)
        button = findViewById(R.id.w_bouton)

        button.setOnClickListener { if (running) confirmerArret() else start() }
        findViewById<ImageButton>(R.id.w_parametres).setOnClickListener {
            startActivity(Intent(this, WearSettingsActivity::class.java))
        }

        demanderPermissions()
        afficherEtat()
    }

    /**
     * Starts collection with no intervention if it is not already running.
     *
     * A body battery only makes sense if it measures continuously: you cannot
     * ask someone to remember to press a button every time. The button is there
     * to stop or restart it.
     *
     * We wait for permissions to be granted: starting before that would be
     * pointless, the heart rate would be refused.
     */
    private fun demarrerSiNecessaire() {
        if (WatchState.collecteEnCours) return
        // An explicit stop must stick: the automatic start exists so that nobody
        // has to remember to start the app after installing it, not to undo a
        // choice made on this screen.
        if (WatchPreferences(this).stoppedByUser) return
        if (!permissionsAccordees()) return
        ContextCompat.startForegroundService(this, Intent(this, CollectionService::class.java))
        running = true
        afficherEtat()
    }

    private fun permissionsAccordees(): Boolean = PERMISSIONS_ESSENTIELLES.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onResume() {
        super.onResume()
        // The state is derived from the actual service: the in-memory flag would
        // be lost if the activity is recreated, and the button would show
        // "Start" while collection is already running.
        running = serviceEnCours()
        demarrerSiNecessaire()
        // Opening the screen asks for the newest data: with the automatic sync
        // every two hours, what is displayed may be from this morning.
        if (running) CollectionService.requestSyncNow(this, "watch screen")
        handler.removeCallbacks(maj)
        handler.post(maj)
    }

    /** True if our collection service is running. */
    private fun serviceEnCours(): Boolean = WatchState.collecteEnCours

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(maj)
    }

    private fun demanderPermissions() {
        val voulues = mutableListOf(
            Manifest.permission.BODY_SENSORS,
            // Wear OS 5 requires these dedicated Health Services permissions:
            // without them the heart rate is refused, even with BODY_SENSORS.
            "android.permission.health.READ_HEART_RATE",
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            voulues += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            voulues += Manifest.permission.BLUETOOTH_CONNECT
            // Needed to cancel an ongoing discovery before opening the socket.
            voulues += Manifest.permission.BLUETOOTH_SCAN
        }
        val aDemander = voulues.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (aDemander.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, aDemander.toTypedArray(), 1)
        }
    }

    private fun start() {
        WatchPreferences(this).stoppedByUser = false
        ContextCompat.startForegroundService(this, Intent(this, CollectionService::class.java))
        running = true
        afficherEtat()
    }

    /**
     * Stopping is a sensitive action: it interrupts the tracking until someone
     * starts it again, which is exactly the kind of manipulation a stray tap on
     * a small screen produces. It is therefore confirmed first.
     */
    private fun confirmerArret() {
        confirmOnWatch(
            context = this,
            title = R.string.stop_confirm_title,
            message = R.string.stop_confirm_message,
            action = R.string.stop_confirm_action,
        ) { stop() }
    }

    private fun stop() {
        WatchPreferences(this).stoppedByUser = true
        stopService(Intent(this, CollectionService::class.java))
        running = false
        afficherEtat()
    }

    /** Displays the gauge sent back by the phone, or the collection state. */
    private fun afficherEtat() {
        button.text = if (running) getString(R.string.stop) else getString(R.string.start)
        appliquerStyleBouton()

        val e = WatchState.dernierEtat
        if (e != null && e.tMs > 0) {
            val sommeil = e.phase == Phase.ASLEEP
            battery.maj(e.level, sommeil)
            tvStatut.text = when {
                sommeil -> getString(R.string.phase_sleeping)
                e.trendPerMin >= 0.0 -> getString(R.string.charging)
                else -> getString(R.string.draining)
            }
        } else {
            battery.maj(0.0, false)
            tvStatut.text = if (running) getString(R.string.waiting_for_phone)
            else getString(R.string.collection_stopped)
        }

        // One line under the gauge, and only when it says something useful:
        // a permanent diagnostic makes the screen unreadable on a watch.
        val linkSilent = running && WatchState.tDernierEnvoiMs > 0L &&
            System.currentTimeMillis() - WatchState.tDernierEnvoiMs > LINK_SILENT_MS
        val sousStatut = when {
            !running -> getString(R.string.hint_watch)
            WatchState.montreNonPortee -> getString(R.string.watch_not_worn)
            linkSilent -> WatchState.lastMessage.ifBlank { getString(R.string.waiting_for_phone) }
            else -> ""
        }
        tvSousStatut.text = sousStatut
        tvSousStatut.visibility = if (sousStatut.isBlank()) View.GONE else View.VISIBLE

        // The watch's own battery: the app drains it, so it has to be visible.
        val pct = watchBatteryPercent()
        if (pct >= 0) {
            tvBatterieMontre.text = getString(R.string.watch_battery, pct)
            tvBatterieMontre.visibility = View.VISIBLE
        } else {
            tvBatterieMontre.visibility = View.GONE
        }
    }

    /** Filled while stopped, outlined while measuring. */
    private fun appliquerStyleBouton() {
        if (running) {
            button.setBackgroundResource(R.drawable.bg_button_outline)
            button.setTextColor(ContextCompat.getColor(this, R.color.accent_watch))
        } else {
            button.setBackgroundResource(R.drawable.bg_button_primary)
            button.setTextColor(ContextCompat.getColor(this, R.color.on_accent_watch))
        }
    }

    /**
     * Charge of the watch's own battery, in percent.
     *
     * Read from the sticky battery broadcast: no receiver is registered, so this
     * costs nothing between refreshes. Returns -1 when the value is unavailable.
     */
    private fun watchBatteryPercent(): Int = try {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) level * 100 / scale else -1
    } catch (e: Exception) {
        -1
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val refus = permissions.filterIndexed { i, _ ->
            grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED
        }
        if (refus.isNotEmpty()) {
            tvSousStatut.text = getString(R.string.permissions_denied, refus.joinToString(", "))
            tvSousStatut.visibility = View.VISIBLE
        } else {
            // Permissions granted: we can start without waiting for a tap.
            demarrerSiNecessaire()
        }
    }

    private companion object {
        /**
         * Permissions without which collection is meaningless.
         *
         * Notifications are deliberately excluded: refusing them degrades the
         * experience but does not prevent measuring.
         */
        val PERMISSIONS_ESSENTIELLES = listOf(
            Manifest.permission.BODY_SENSORS,
            "android.permission.health.READ_HEART_RATE",
        )

        /**
         * How long the absence of a send is worth explaining on screen.
         *
         * Longer than the slowest cadence (one send per seven minutes at night),
         * so a normal night never displays a warning.
         */
        const val LINK_SILENT_MS = 15 * 60_000L
    }
}