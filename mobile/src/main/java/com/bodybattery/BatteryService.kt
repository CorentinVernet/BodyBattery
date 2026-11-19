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

    override fun onCreate() {
        super.onCreate()
        SharedState.initialise(this)
        startForeground()
        startBluetooth()
        KeepAliveReceiver.schedule(this)

        // Keeps the notification and the data age fresh.
        notificationJob = scope.launch {
            while (true) {
                delay(30_000)
                updateNotification()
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
        bridge = BluetoothBridge(
            context = this,
            onReading = { reading ->
                SharedState.onReading(reading, System.currentTimeMillis())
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