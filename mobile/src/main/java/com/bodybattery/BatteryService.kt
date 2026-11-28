package com.bodybattery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.bodybattery.core.BatteryState
import com.bodybattery.core.Phase
import com.bodybattery.core.etatVersJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.app.Service

/**
 * Background service that receives the watch's readings over Bluetooth.
 *
 * There is exactly one transport: a Bluetooth RFCOMM socket. The two devices are
 * paired at the system level, so it works on any network, with the phone on
 * mobile data, and without depending on Play Services — the three cases where
 * the previous Wi-Fi and Data Layer channels kept failing.
 *
 * The listening socket is opened once and kept for the lifetime of the service:
 * closing and reopening it between sessions made the watch's next connection
 * fail with "socket might closed or timeout".
 */
class BatteryService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var bridge: BluetoothBridge? = null
    private var notificationJob: Job? = null

    /** Last time a reading produced a line in the plain view. */
    private var lastPlainReadingMs = 0L

    override fun onCreate() {
        super.onCreate()
        SharedState.initialise(this)
        Journal.initialise(this)
        Journal.log(
            getString(R.string.journal_service_started),
            "service onCreate, pid=${android.os.Process.myPid()}",
        )
        startForeground()
        startBluetooth()
        KeepAliveReceiver.schedule(this)
        Journal.log(
            getString(R.string.journal_watchdog),
            "KeepAlive alarm scheduled, every 15 min",
        )

        // Keeps the notification and the data age fresh.
        notificationJob = scope.launch {
            var lastAgeWarnedMin = -1
            while (true) {
                delay(30_000)
                updateNotification()
                val ageMin = (SharedState.state?.dataAgeS ?: 0.0) / 60.0
                // A silent watch is the most common failure: say it once, not
                // every tick.
                if (ageMin >= 5.0 && ageMin.toInt() / 5 != lastAgeWarnedMin) {
                    lastAgeWarnedMin = ageMin.toInt() / 5
                    Journal.log(
                        getString(R.string.journal_stale, ageMin.toInt()),
                        "no reading for ${"%.1f".format(ageMin)} min, " +
                            "readings=${SharedState.readingsReceived}",
                    )
                }
                if (ageMin < 5.0) lastAgeWarnedMin = -1
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The watchdog or a reboot may start us again while we are alive.
        if (bridge == null) startBluetooth()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startBluetooth() {
        bridge?.stop()
        Journal.log(
            getString(R.string.journal_bluetooth_listening),
            "BluetoothBridge.start() uuid=${com.bodybattery.core.Protocol.BLUETOOTH_UUID}",
        )
        bridge = BluetoothBridge(
            context = this,
            pairing = Pairing(this),
            onReading = { reading ->
                val before = SharedState.state
                SharedState.onReading(reading, System.currentTimeMillis())
                val after = SharedState.state
                if (after != null) {
                    val now = System.currentTimeMillis()
                    val plainDue = now - lastPlainReadingMs >= 5 * 60_000L
                    if (plainDue) lastPlainReadingMs = now
                    Journal.log(
                        if (plainDue) {
                            getString(
                                R.string.journal_reading,
                                reading.heartRate.toInt(),
                                reading.activity,
                                after.percentage,
                            )
                        } else {
                            ""
                        },
                        "reading hr=${"%.1f".format(reading.heartRate)} " +
                            "act=${"%.3f".format(reading.activity)} worn=${reading.watchWorn} " +
                            "-> level=${"%.2f".format(after.level)} " +
                            "strain=${"%.1f".format(after.strain)} phase=${after.phase} " +
                            "age=${"%.0f".format(after.dataAgeS)}s",
                    )
                    // Sleep transitions are the ones worth seeing explicitly.
                    if (before?.phase != Phase.ASLEEP && after.phase == Phase.ASLEEP) {
                        Journal.log(
                            getString(R.string.journal_sleep_start),
                            "asleep, level=${"%.2f".format(after.level)}",
                        )
                    }
                    if (before?.phase == Phase.ASLEEP && after.phase != Phase.ASLEEP) {
                        Journal.log(
                            getString(
                                R.string.journal_sleep_end,
                                "${"%.1f".format(after.sleepHours)} h",
                            ),
                            "awake after ${"%.2f".format(after.sleepHours)} h, " +
                                "quality=${"%.2f".format(after.sleepQuality)} " +
                                "level=${"%.2f".format(after.level)}",
                        )
                    }
                }
                updateNotification()
            },
            stateJson = {
                SharedState.state?.let { etatVersJson(it) } ?: """{"error":"no state yet"}"""
            },
        ).also { it.start() }
    }

    override fun onDestroy() {
        bridge?.stop()
        notificationJob?.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------ notification

    private fun startForeground() {
        val channel = "body_battery"
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(channel) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    channel,
                    getString(R.string.channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { description = getString(R.string.channel_description) },
            )
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            // Promotion to a foreground service can be refused when the system
            // started us in the background. Not fatal.
            Log.w(TAG, "foreground promotion refused: ${e.javaClass.simpleName}")
        }
    }

    fun updateNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.w(TAG, "notification update failed: ${e.message}")
        }
    }

    private fun buildNotification(): Notification {
        val state = SharedState.state
        val text = if (state == null) {
            getString(R.string.waiting_for_watch)
        } else {
            getString(R.string.notification_text, state.percentage, shortDescription(state))
        }
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, "body_battery")
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_battery)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .build()
    }

    private fun shortDescription(state: BatteryState): String = when {
        !state.dataReceived -> getString(R.string.mode_stale)
        state.phase == Phase.ASLEEP -> getString(R.string.mode_sleeping)
        state.trendPerMin >= 0 -> getString(R.string.mode_charging)
        else -> getString(R.string.mode_draining)
    }

    companion object {
        private const val TAG = "BatteryService"
        const val NOTIFICATION_ID = 42
    }
}