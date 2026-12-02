package com.bodybattery

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.bodybattery.core.BatteryState
import com.bodybattery.core.Phase
import com.bodybattery.ui.BatteryView
import com.bodybattery.ui.HistoryActivity
import com.bodybattery.ui.SettingsActivity
import com.bodybattery.ui.ThemeSupport
import com.bodybattery.ui.TrendChartView
import com.bodybattery.Preferences
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Main screen: the battery, its state, the night that just ended and the day's
 * summary.
 *
 * The screen refreshes on every reading received and, in addition, every 10 s
 * so the data age stays accurate even if the watch has gone quiet.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var battery: BatteryView
    private lateinit var tvEtat: TextView
    private lateinit var tvSousEtat: TextView
    private lateinit var tvNuit: TextView
    private lateinit var jaugeNuit: LinearProgressIndicator
    private lateinit var tvBilan: TextView
    private lateinit var tvDetail: TextView
    private lateinit var tvDiag: TextView
    private lateinit var tvLiaison: TextView
    private lateinit var statusDot: View

    private lateinit var tvHeartRate: TextView
    private lateinit var tvStrain: TextView
    private lateinit var tvTrend: TextView
    private lateinit var chartToday: TrendChartView
    private lateinit var tvChartEmpty: TextView
    private lateinit var syncProgress: LinearProgressIndicator

    /** Last time the small curve was rebuilt: it only moves every five minutes. */
    private var lastChartRenderMs = 0L

    private lateinit var prefs: Preferences

    /** Theme the current view was built with, to rebuild it when it changes. */
    private var themeAtCreate: Preferences.Theme? = null
    private val formatHeure = SimpleDateFormat("HH:mm", Locale.FRANCE)
    private val handler = Handler(Looper.getMainLooper())

    private val auditeur: (BatteryState?) -> Unit = { state -> runOnUiThread { afficher(state) } }

    /** Told when a sync ends, to confirm it on screen. */
    private val auditeurSync: (SyncSummary) -> Unit = { summary ->
        runOnUiThread { afficherFinSync(summary) }
    }

    private val rafraichisseur = object : Runnable {
        override fun run() {
            SharedState.refresh()
            afficher(SharedState.state)
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Preferences(this)
        themeAtCreate = prefs.theme
        ThemeSupport.applyStyle(this, prefs.theme)
        ThemeSupport.applyNightMode(prefs.theme)

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        battery = findViewById(R.id.battery)
        tvEtat = findViewById(R.id.tv_state)
        tvSousEtat = findViewById(R.id.tv_sub_state)
        tvNuit = findViewById(R.id.tv_night)
        jaugeNuit = findViewById(R.id.night_progress)
        tvBilan = findViewById(R.id.tv_balance)
        tvDetail = findViewById(R.id.tv_detail)
        tvDiag = findViewById(R.id.tv_diagnostic)
        tvLiaison = findViewById(R.id.tv_connection)
        statusDot = findViewById(R.id.status_dot)
        tvHeartRate = findViewById(R.id.tv_hr_value)
        tvStrain = findViewById(R.id.tv_strain_value)
        tvTrend = findViewById(R.id.tv_trend_value)
        chartToday = findViewById(R.id.chart_today)
        tvChartEmpty = findViewById(R.id.tv_chart_empty)
        syncProgress = findViewById(R.id.sync_progress)
        // The small card has no room for scales: the curve alone is readable.
        chartToday.showAxis = false
        findViewById<View>(R.id.chart_card).setOnClickListener { openHistory() }

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        toolbar.inflateMenu(R.menu.menu_principal)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_sync -> {
                    demanderSync("phone screen")
                    true
                }
                R.id.action_parametres -> {
                    startActivity(Intent(this, SettingsActivity::class.java))
                    true
                }
                R.id.action_historique -> {
                    openHistory()
                    true
                }
                else -> false
            }
        }

        SharedState.initialise(this)
        demanderPermissions()
        startService()
        afficher(SharedState.state)
    }

    override fun onResume() {
        super.onResume()
        // The palette is chosen when the view is created. Dark and AMOLED share
        // the same night mode, so a change made in Settings does not recreate
        // this screen by itself: do it here, or the old surfaces stay visible.
        if (prefs.theme != themeAtCreate) {
            recreate()
            return
        }
        // The battery colours are read at draw time.
        if (::battery.isInitialized) battery.invalidate()
        // Returning from the history may have changed the data: redraw it.
        lastChartRenderMs = 0L
        SharedState.addListener(auditeur)
        SharedState.addSyncListener(auditeurSync)
        // Opening the screen asks for fresh data when what is displayed is old:
        // the watch syncs every two hours on its own.
        demanderSyncSiBesoin()
        SharedState.refresh()
        afficher(SharedState.state)
        handler.removeCallbacks(rafraichisseur)
        handler.postDelayed(rafraichisseur, 10_000)
    }

    override fun onPause() {
        super.onPause()
        SharedState.removeListener(auditeur)
        SharedState.removeSyncListener(auditeurSync)
        handler.removeCallbacks(rafraichisseur)
    }

    /**
     * Asks for a sync when the displayed data is older than two minutes.
     *
     * Opening the app is a request for current data: waiting for the next
     * two-hourly cycle would show a level from the morning all day.
     */
    private fun demanderSyncSiBesoin() {
        val last = SharedState.lastReceivedAtMs
        val ageMs = System.currentTimeMillis() - last
        if (last == 0L || ageMs > OPEN_SYNC_INTERVAL_MS) {
            demanderSync("open")
        }
    }

    private fun demanderSync(trigger: String) {
        BatteryService.requestSyncNow(this, trigger)
        syncProgress.visibility = View.VISIBLE
    }

    /** Confirmation of the end of a sync, on screen and in words. */
    private fun afficherFinSync(summary: SyncSummary) {
        syncProgress.visibility = View.GONE
        val text = when {
            !summary.ok -> getString(R.string.sync_failed, summary.detail)
            summary.readings > 0 -> getString(R.string.sync_done, summary.readings)
            else -> getString(R.string.sync_done_empty)
        }
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        afficher(SharedState.state)
    }

    private fun startService() {
        val i = Intent(this, BatteryService::class.java)
        ContextCompat.startForegroundService(this, i)
    }

    private fun demanderPermissions() {
        val voulues = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            voulues += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            voulues += Manifest.permission.BLUETOOTH_CONNECT
        }
        val aDemander = voulues.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (aDemander.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, aDemander.toTypedArray(), 1)
        } else {
            demanderExemption()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // The exemption is asked only after the Bluetooth and notification
        // permissions have been answered, as the system prefers.
        if (grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        ) {
            demanderExemption()
        }
    }

    /**
     * Asks once for the battery-optimisation exemption, without blocking the UI.
     *
     * The dialog is posted on the decor view so the first frame and the
     * permission result are not delayed by it. Settings can always ask again.
     */
    private fun demanderExemption() {
        if (prefs.exemptionAsked) return
        prefs.exemptionAsked = true
        window.decorView.post { KeepAliveReceiver.requestExemption(this) }
    }

    private fun afficher(state: BatteryState?) {
        tvDetail.visibility = if (prefs.showTechnicalDetails) View.VISIBLE else View.GONE
        tvDiag.visibility = if (prefs.showTechnicalDetails) View.VISIBLE else View.GONE
        syncProgress.visibility = if (SharedState.syncInProgress) View.VISIBLE else View.GONE
        afficherCourbe()

        if (state == null || state.updatedAtMs == 0L) {
            battery.maj(0.0, false)
            tvEtat.text = getString(R.string.waiting_for_watch)
            tvSousEtat.text = getString(R.string.hint_phone)
            tvNuit.text = getString(R.string.night_unknown)
            jaugeNuit.visibility = View.GONE
            tvBilan.text = getString(R.string.balance_empty)
            tvDetail.text = ""
            tvDiag.text = ""
            tvHeartRate.text = "--"
            tvStrain.text = "--"
            tvTrend.text = "--"
            tvLiaison.text = getString(R.string.connection_unknown)
            statusDot.backgroundTintList = ContextCompat.getColorStateList(
                this, R.color.text_secondary_light,
            )
            return
        }

        val sommeil = state.phase == Phase.ASLEEP
        battery.maj(state.level, sommeil)

        // --- main state ---
        tvEtat.text = when {
            !state.dataReceived -> getString(R.string.mode_stale)
            sommeil -> getString(R.string.mode_sleeping)
            state.trendPerMin >= 0.001 -> getString(R.string.mode_charging)
            else -> getString(R.string.mode_draining)
        }
        tvSousEtat.text = if (!state.watchWorn) {
            // Without skin contact there is no heart rate: saying so avoids
            // making it look like a failure.
            getString(R.string.watch_not_worn)
        } else {
            getString(R.string.last_reading, formatHeure.format(Date(state.updatedAtMs)))
        }

        // --- night ---
        // A recorded night is shown whatever its quality is: a perfect night
        // (quality 1.0) used to fall through to "no night recorded", which is
        // exactly what happened after a good night.
        val dureeH = state.sleepHours
        val qualitePct = (state.sleepQuality * 100).toInt()
        if (sommeil && dureeH > 0.0) {
            tvNuit.text = getString(R.string.night_summary_current, formaterDuree(dureeH), qualitePct)
            jaugeNuit.visibility = View.VISIBLE
            jaugeNuit.progress = qualitePct
        } else if (dureeH > 0.0) {
            tvNuit.text = getString(R.string.night_summary, formaterDuree(dureeH), qualitePct)
            jaugeNuit.visibility = View.VISIBLE
            jaugeNuit.progress = qualitePct
        } else {
            tvNuit.text = getString(R.string.night_unknown)
            jaugeNuit.visibility = View.GONE
        }

        // --- day summary ---
        tvBilan.text = if (state.pointsGainedToday > 0.5 || state.pointsSpentToday > 0.5) {
            getString(
                R.string.balance_today,
                state.pointsGainedToday,
                state.pointsSpentToday,
                state.netToday,
            )
        } else {
            getString(R.string.balance_empty)
        }

        // --- vitals ---
        tvHeartRate.text = state.heartRate
            .takeIf { it > 0.0 }
            ?.let { "%.0f".format(it) }
            ?: "--"
        tvStrain.text = "%.0f".format(state.strain)
        tvTrend.text = "%+.2f".format(state.trendPerMin)

        // --- details ---
        val signe = if (state.trendPerMin >= 0) "+" else ""
        if (prefs.showTechnicalDetails) {
            tvDetail.text = getString(
                R.string.detail,
                state.heartRate.takeIf { it > 0 }?.let { "%.0f".format(it) } ?: "--",
                state.rmssd.takeIf { it > 0 }?.let { "%.0f".format(it) } ?: "--",
                "%.0f".format(state.strain),
                "$signe%.2f".format(state.trendPerMin),
            )
        }

        // Diagnostics are only useful when something looks wrong: they stay
        // hidden unless technical details are enabled.
        if (prefs.showTechnicalDetails) {
            val recues = SharedState.readingsReceived
            val message = SharedState.lastMessage.ifBlank {
                if (recues == 0L) getString(R.string.no_packet_yet) else ""
            }
            tvDiag.text = getString(R.string.diagnostic_reception, recues, message)
        } else {
            tvDiag.text = ""
        }

        // --- link ---
        // Bluetooth is the only transport now, so a recent reading means the
        // Bluetooth socket is alive. "Recent" follows the watch's own sync
        // interval: between two two-hourly syncs the watch is not unreachable,
        // it is simply quiet.
        val recent = state.dataReceived
        tvLiaison.text = if (recent) getString(R.string.connection_bluetooth)
        else getString(R.string.connection_none)
        statusDot.backgroundTintList = ContextCompat.getColorStateList(
            this,
            if (recent) R.color.level_high else R.color.level_critical,
        )
    }

    private fun formaterDuree(heures: Double): String {
        val h = heures.toInt()
        val m = ((heures - h) * 60).toInt().coerceIn(0, 59)
        return getString(R.string.hours_minutes, h, m)
    }

    private fun openHistory() {
        startActivity(Intent(this, HistoryActivity::class.java))
    }

    /**
     * Draws the last 24 hours.
     *
     * The history gains a point every five minutes, so the card is rebuilt at
     * most once a minute: redrawing it on every reading would be work for a
     * curve that does not move.
     */
    private fun afficherCourbe() {
        val now = System.currentTimeMillis()
        if (now - lastChartRenderMs < 60_000) return
        lastChartRenderMs = now
        if (!HistoryStore.isReady()) {
            chartToday.visibility = View.GONE
            tvChartEmpty.visibility = View.VISIBLE
            return
        }
        val from = now - 24 * 60 * 60 * 1000L
        chartToday.setData(HistoryStore.since(from), from, now)
        val hasData = chartToday.hasData
        chartToday.visibility = if (hasData) View.VISIBLE else View.GONE
        tvChartEmpty.visibility = if (hasData) View.GONE else View.VISIBLE
    }

    private companion object {
        /** A sync is asked for when the screen opens with data older than this. */
        const val OPEN_SYNC_INTERVAL_MS = 2 * 60_000L
    }
}