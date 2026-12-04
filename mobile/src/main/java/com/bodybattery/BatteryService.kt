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
import kotlinx.coroutines.withContext
import android.app.Service
import android.content.Context
import androidx.core.content.ContextCompat
import com.bodybattery.core.Reading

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

    /**
     * Readings received but not applied yet.
     *
     * The watch sends a batch line by line, all in a fraction of a second. They
     * are collected here and applied together, which is what lets each one be
     * put back at its real instant instead of at the arrival.
     */
    private val incoming = ArrayList<Reading>()
    private val incomingLock = Any()

    /** Debounce: the batch is applied when the watch stops talking, or at END. */
    private var flushJob: Job? = null

    /** Readings brought in by the sync in progress. */
    @Volatile private var syncReadings = 0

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
                // every tick. The threshold is well above the night cadence
                // (Doze stretches it to 10-30 minutes between readings).
                if (ageMin >= 15.0 && ageMin.toInt() / 5 != lastAgeWarnedMin) {
                    lastAgeWarnedMin = ageMin.toInt() / 5
                    Journal.log(
                        getString(R.string.journal_stale, ageMin.toInt()),
                        "no reading for ${"%.1f".format(ageMin)} min, " +
                            "readings=${SharedState.readingsReceived}",
                    )
                }
                if (ageMin < 15.0) lastAgeWarnedMin = -1
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The watchdog or a reboot may start us again while we are alive.
        if (bridge == null) startBluetooth()
        // A sync asked for by the screen: the watch may have been quiet for two
        // hours, and the person wants fresh data now.
        if (intent?.action == ACTION_SYNC_NOW) {
            startSync(intent.getStringExtra(EXTRA_TRIGGER) ?: "phone")
        }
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
                receive(reading)
            },
            onBatchEnd = { flushIncoming("end of batch") },
            onSleep = { report ->
                // The night is detected on the watch and sent once, at waking.
                SharedState.applyNight(report)
                val start = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(report.startMs))
                val end = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(report.endMs))
                Journal.log(
                    getString(R.string.journal_night, "%.1f".format(report.durationHours)),
                    "night %.2f h, quality=%.2f, duration=%.0f min, from %s to %s".format(
                        report.durationHours, report.quality, report.durationMin, start, end,
                    ),
                )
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

    // ------------------------------------------------------------------ sync

    /**
     * Takes one reading from the bridge and waits for the rest of the batch.
     *
     * The watch sends its queue line by line; applying each line on its own
     * would lose the spacing between them. A short debounce collects the batch,
     * and the END marker the watch sends at the end applies it immediately.
     */
    private fun receive(reading: Reading) {
        synchronized(incomingLock) { incoming.add(reading) }
        flushJob?.cancel()
        flushJob = scope.launch {
            delay(FLUSH_DEBOUNCE_MS)
            flushIncoming("quiet")
        }
    }

    /** Applies everything received so far, then closes a pending sync. */
    private fun flushIncoming(reason: String) {
        val batch = synchronized(incomingLock) {
            if (incoming.isEmpty()) return
            val copy = incoming.toList()
            incoming.clear()
            copy
        }
        flushJob?.cancel()
        flushJob = null

        val applied = SharedState.onBatch(batch, System.currentTimeMillis())
        val after = SharedState.state
        if (applied <= 0) {
            Journal.logRaw("sync: ${batch.size} reading(s) arrived, nothing new to apply ($reason)")
            return
        }

        syncReadings += applied
        if (after != null) {
            val now = System.currentTimeMillis()
            val plainDue = now - lastPlainReadingMs >= 5 * 60_000L
            if (plainDue) lastPlainReadingMs = now
            // The activity range of the batch is what tells a still morning from
            // a moving one: it is the only way to know, after the fact, whether
            // the watch saw movement the waking detector missed.
            val actMax = batch.maxOf { it.activity }
            val actFirst = batch.first().activity
            val worn = batch.count { it.watchWorn }
            Journal.log(
                if (plainDue) {
                    getString(
                        R.string.journal_reading,
                        after.heartRate.toInt(),
                        after.activity,
                        after.percentage,
                    )
                } else {
                    ""
                },
                "batch of $applied/${batch.size} ($reason) -> level=${"%.2f".format(after.level)} " +
                    "strain=${"%.1f".format(after.strain)} phase=${after.phase} " +
                    "act ${"%.2f".format(actFirst)}..${"%.2f".format(actMax)} " +
                    "worn=$worn/${batch.size} watchBattery=${SharedState.watchBatteryPercent}",
            )
        }
        updateNotification()
        if (SharedState.syncInProgress) {
            finishSync(ok = true, detail = getString(R.string.journal_sync_count, applied))
        }
    }

    /**
     * Asks the watch for its data now.
     *
     * Never runs two syncs at once: when one is already in progress the request
     * is dropped and the running one finishes, which is what the person sees
     * anyway.
     */
    private fun startSync(trigger: String) {
        if (!SharedState.beginSync(trigger)) {
            Journal.logRaw("sync: '$trigger' ignored, one is already running")
            return
        }
        syncReadings = 0
        Journal.log(
            getString(R.string.journal_sync_started, trigger),
            "sync '$trigger' started",
        )
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                SyncRequester.request(this@BatteryService)
            }
            Journal.logRaw(
                "sync: request accepted=${result.accepted} detail=${result.detail} " +
                    "queued=${result.ack?.queued ?: -1} interval=${result.ack?.intervalMin ?: 0}",
            )
            if (!result.accepted) {
                finishSync(ok = false, detail = result.detail)
                return@launch
            }
            // The readings come back on the bridge thread: wait for them, but
            // not too long. An accepted request with nothing behind it means the
            // watch had nothing new, which is a success, not a failure.
            var waited = 0L
            while (SharedState.syncInProgress && syncReadings == 0 && waited < SYNC_GRACE_MS) {
                delay(200)
                waited += 200
            }
            if (SharedState.syncInProgress) {
                finishSync(ok = true, detail = getString(R.string.sync_done_empty))
            }
        }
    }

    /** Ends the sync and writes the one line that tells what happened. */
    private fun finishSync(ok: Boolean, detail: String) {
        val readings = syncReadings
        syncReadings = 0
        SharedState.finishSync(detail, readings, ok)
        val summary = SharedState.lastSync
        Journal.log(
            if (ok) {
                getString(R.string.journal_sync_done, readings)
            } else {
                getString(R.string.journal_sync_failed, detail)
            },
            "sync '${summary?.trigger ?: "?"}' ${if (ok) "ok" else "failed"} " +
                "in ${summary?.durationMs ?: 0} ms, $readings reading(s), " +
                "watch battery ${SharedState.watchBatteryPercent}%, detail=$detail",
        )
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

        /** Action asking for an immediate sync of the watch. */
        const val ACTION_SYNC_NOW = "com.bodybattery.action.SYNC_NOW"
        const val EXTRA_TRIGGER = "trigger"

        /** How long to wait for the rest of a batch before applying it. */
        const val FLUSH_DEBOUNCE_MS = 2_500L

        /** How long a manual sync waits for data before admitting there is none. */
        const val SYNC_GRACE_MS = 8_000L

        /** Asks the service for a sync now; used by the screen. */
        fun requestSyncNow(context: Context, trigger: String) {
            val intent = Intent(context, BatteryService::class.java)
                .setAction(ACTION_SYNC_NOW)
                .putExtra(EXTRA_TRIGGER, trigger)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
            }
        }
    }
}