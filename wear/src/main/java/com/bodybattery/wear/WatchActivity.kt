package com.bodybattery.wear

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Watch screen: starts or stops collection and displays the gauge sent back by
 * the phone (round trip through the Data Layer).
 */
class WatchActivity : AppCompatActivity() {

    private lateinit var battery: WearBatteryView
    private lateinit var tvStatut: TextView
    private lateinit var tvDetail: TextView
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
        tvDetail = findViewById(R.id.w_detail)
        button = findViewById(R.id.w_bouton)

        button.setOnClickListener { if (running) stop() else start() }
        findViewById<Button>(R.id.w_oubli).setOnClickListener {
            WatchPairing(this).forgetPhone()
            WatchState.lastMessage = getString(R.string.phone_forgotten)
            afficherEtat()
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
            Manifest.permission.ACTIVITY_RECOGNITION,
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
        ContextCompat.startForegroundService(this, Intent(this, CollectionService::class.java))
        running = true
        afficherEtat()
    }

    private fun stop() {
        stopService(Intent(this, CollectionService::class.java))
        running = false
        afficherEtat()
    }

    /** Displays the gauge sent back by the phone, or the collection state. */
    private fun afficherEtat() {
        button.text = if (running) getString(R.string.stop) else getString(R.string.start)
        val e = WatchState.dernierEtat

        if (e != null && e.tMs > 0) {
            val sommeil = e.phase == com.bodybattery.core.Phase.ASLEEP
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

        val sent = WatchState.nbPaquetsEnvoyes
        val received = WatchState.accusesRecus
        val diagnostic = WatchState.lastMessage

        // A cumulative, readable total is preferred, and the raw message from
        // the service is only shown when it carries useful information.
        val lines = mutableListOf<String>()
        if (running) {
            lines += getString(R.string.sent_and_received, sent, received)
            if (WatchState.montreNonPortee) {
                lines += getString(R.string.watch_not_worn)
            } else if (diagnostic.isNotBlank()) {
                lines += diagnostic
            }
        }
        tvDetail.text = if (lines.isEmpty()) getString(R.string.hint_watch)
        else lines.joinToString("\n")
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
            tvDetail.text = getString(R.string.permissions_denied, refus.joinToString(", "))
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
            Manifest.permission.ACTIVITY_RECOGNITION,
        )
    }
}
