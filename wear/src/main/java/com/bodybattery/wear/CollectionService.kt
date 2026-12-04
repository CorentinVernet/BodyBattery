package com.bodybattery.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.bodybattery.core.Reading
import com.bodybattery.core.SleepReport
import com.bodybattery.core.SleepTracker
import com.bodybattery.core.SleepTrackerState
import com.bodybattery.core.SyncAck
import com.bodybattery.core.readingFromJson
import com.bodybattery.core.sleepReportFromJson
import com.bodybattery.core.stateFromJson
import com.bodybattery.core.toJson
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Collects the watch's sensors and sends them to the phone.
 *
 * **There is exactly one transport: Bluetooth.** The watch and the phone are
 * paired at the system level, so an RFCOMM socket works on any network, at home
 * or elsewhere, with the phone on mobile data, and without depending on Play
 * Services. Wi-Fi was removed after it kept failing whenever the network changed.
 *
 * Readings are written to disk as they are produced, so nothing is lost while
 * the phone is out of range: they go out when it comes back.
 */
class CollectionService : Service() {

    private lateinit var sensors: Sensors
    private lateinit var executor: java.util.concurrent.ScheduledExecutorService

    /** Remembers which phone answered, so the watch only talks to it. */
    private val pairing by lazy { WatchPairing(this) }

    /** Bluetooth socket to the phone. */
    private val bluetooth by lazy { BluetoothChannel(this, pairing) }

    /** Watch-only options (battery saver, sync interval). */
    private val preferences by lazy { WatchPreferences(this) }

    /** Listens for a sync request from the phone: the watch opens the other channel. */
    private var syncServer: SyncServer? = null

    /** Last sync, whatever started it, and what started it. */
    private var lastSyncMs = 0L
    private var lastSyncTrigger = ""

    /**
     * When the next automatic sync is due.
     *
     * Kept apart from [lastSyncMs] so that a failed sync can be retried soon
     * without pretending the interval elapsed.
     */
    private var nextSyncAtMs = 0L

    /** Last sync asked for by hand: a manual request must not be blocked by an automatic one. */
    private var lastManualSyncMs = 0L

    /** When the previous reading was queued, to describe the window it covers. */
    private var lastQueuedAtMs = 0L

    /** Night report retries: when to try again, and how far the schedule has gone. */
    private var nightRetryAtMs = 0L
    private var nightRetryStep = 0

    /** Detects the night locally, so it can be reported once at waking. */
    private val sleepTracker = SleepTracker()

    /** Night waiting to be sent; kept on disk until the phone acknowledges it. */
    @Volatile private var pendingSleep: SleepReport? = null

    /** Throttles the on-disk copy of the night state. */
    private var lastSleepSaveMs = 0L

    // --- accumulators for the window in progress ---
    private val lock = Any()
    private val queue = ArrayDeque<Reading>()
    private var heartRateSum = 0.0
    private var heartRateCount = 0
    private var lastHeartRate = 0.0
    private var currentActivity = -1.0
    private var lastBurstAtMs = 0L

    /**
     * Interval that was in force for the last burst.
     *
     * The decay of the activity value is expressed relative to it, so that
     * stretching the interval does not lower the measured strain.
     */
    @Volatile private var lastBurstIntervalS = BURST_INTERVAL_S

    private var packetsSent = 0L
    private var offlinePackets = 0L
    private var acknowledged = 0L
    private var sequence = 0L

    @Volatile private var lastSuccessMs = 0L
    @Volatile private var lastPublishMs = 0L

    /** Throttles the notification: reposting it on every send wakes the system all night. */
    private var lastNotificationMs = 0L

    /** Throttles the on-disk copy of the pending queue. */
    private var lastSaveMs = 0L

    /** Serialises the queue file: one writer at a time, atomically replaced. */
    private val saveLock = Any()

    /** Readings waiting for a link, persisted so a restart loses nothing. */
    private val pendingFile: File by lazy { File(filesDir, "pending_readings.jsonl") }

    override fun onCreate() {
        super.onCreate()
        sensors = Sensors(this)
        executor = Executors.newSingleThreadScheduledExecutor()
        startForeground()

        // Anything collected while the phone was unreachable comes back first.
        loadQueue()
        // A night in progress survives a service restart.
        restoreSleepState()

        sensors.start(
            onFc = { heartRate ->
                synchronized(lock) {
                    heartRateSum += heartRate
                    heartRateCount++
                    lastHeartRate = heartRate
                }
            },
        )

        // One slow timer drives everything. The cadence adapts to whether the
        // phone answers: hammering a dead link all night is what cost half the
        // watch battery.
        executor.scheduleWithFixedDelay({ tick() }, TICK_S, TICK_S, TimeUnit.SECONDS)

        // The phone may ask for a sync at any time; the watch only listens.
        syncServer = SyncServer(
            context = this,
            pairing = pairing,
            onRequest = { trigger -> requestSync(trigger) },
            describe = { syncAck() },
        ).also { it.start() }

        WatchState.collecteEnCours = true
        Log.i(
            TAG,
            "collection started (tick ${TICK_S}s, sync every ${preferences.syncIntervalMin} min)",
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SYNC) {
            // Opening the watch screen asks for the newest data straight away.
            requestSync(intent.getStringExtra(EXTRA_TRIGGER) ?: "watch")
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Last heart-rate sensor availability, for the screen. */
    fun heartRateAvailability(): String = sensors.disponibiliteFc

    private fun tick() {
        try {
            val now = System.currentTimeMillis()
            val connected = now - lastSuccessMs < CONNECTED_WINDOW_MS
            val asleep = sleepTracker.isAsleep()

            // A night waiting for the phone is retried on its own schedule: with
            // a long sync interval, waiting for the next cycle would hide the
            // night for hours.
            if (pendingSleep != null && now >= nightRetryAtMs) {
                sendPendingSleep()
                return
            }

            // While the body sleeps the watch needs fewer samples:
            // enough to detect the waking, not enough to keep the radio busy.
            val burstEvery = burstIntervalSeconds(connected, asleep)
            if (now - lastBurstAtMs >= burstEvery * 1000L) {
                movementBurst(burstEvery)
                return
            }

            // The wireless link only wakes up on this schedule: the burst above
            // keeps measuring, the sync is what costs the radio.
            if (now >= nextSyncAtMs) {
                syncNow("scheduled", force = false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "tick failed: ${e.message}")
        }
    }

    /**
     * Gap between two sensor bursts.
     *
     * The burst is the expensive part of the measurement: the accelerometer and
     * the optical sensor only run during it, so this gap divides their cost
     * almost proportionally. It is widened at night, when the waking is the only
     * thing left to detect, and again when the battery saver is on.
     */
    private fun burstIntervalSeconds(connected: Boolean, asleep: Boolean): Long {
        val base = when {
            !connected -> BURST_INTERVAL_OFFLINE_S
            asleep -> BURST_INTERVAL_ASLEEP_S
            else -> BURST_INTERVAL_S
        }
        if (!preferences.batterySaver) return base
        return if (asleep) {
            // Capped deliberately: the waking detector needs two strong
            // movements less than ten minutes apart to call a waking.
            base.coerceAtLeast(BURST_INTERVAL_ASLEEP_SAVER_S)
        } else {
            base * BURST_INTERVAL_SAVER_FACTOR
        }
    }

    /**
     * One sync: queue the current window, then push everything waiting.
     *
     * Runs on the collection thread, which is what guarantees that two syncs can
     * never be in flight at once (the phone's request is posted with
     * [requestSync]).
     */
    private fun syncNow(trigger: String, force: Boolean) {
        val now = System.currentTimeMillis()
        val spacing = if (force) MANUAL_SYNC_COALESCE_MS else AUTO_SYNC_SPACING_MS
        val since = if (force) now - lastManualSyncMs else now - lastSyncMs
        if (since in 0 until spacing) {
            Log.i(TAG, "sync '$trigger' coalesced (another one just ran)")
            return
        }
        lastSyncMs = now
        if (force) lastManualSyncMs = now
        lastSyncTrigger = trigger
        nextSyncAtMs = now + preferences.syncIntervalMin * 60_000L
        WatchState.lastMessage = "Sync ($trigger)"
        Log.i(TAG, "sync '$trigger' started")
        publishWindow(flush = true)
        Log.i(TAG, "sync '$trigger' finished in ${System.currentTimeMillis() - now} ms")
    }

    /** A sync asked for by hand: the watch screen, or the phone over [SyncServer]. */
    fun requestSync(trigger: String) {
        if (!::executor.isInitialized) return
        executor.execute { syncNow(trigger, force = true) }
    }

    /** The answer to a phone request: what is waiting and what the watch is set to. */
    private fun syncAck(): SyncAck = SyncAck(
        accepted = true,
        queued = queueSize(),
        intervalMin = preferences.syncIntervalMin,
        watchBattery = watchBatteryPercent(),
    )

    /** Charge of the watch's own battery, -1 when the system does not expose it. */
    private fun watchBatteryPercent(): Int = try {
        val manager = getSystemService(BatteryManager::class.java)
        manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: -1
    } catch (_: Exception) {
        -1
    }

    /** One accelerometer burst, with heart rate sampled alongside. */
    private fun movementBurst(intervalS: Long) {
        lastBurstAtMs = System.currentTimeMillis()
        lastBurstIntervalS = intervalS
        // The optical sensor is the most expensive thing here: it is switched on
        // for the burst only, instead of running all night.
        sensors.beginHeartRate()
        sensors.burst(dureeMs = BURST_DURATION_S * 1000L, cadenceMicroS = 100_000) { mean ->
            sensors.endHeartRate()
            if (mean >= 0.0) {
                synchronized(lock) {
                    currentActivity = mean
                    lastBurstAtMs = System.currentTimeMillis()
                }
                executor.execute { publishWindow(flush = false) }
            }
        }
    }

    /**
     * Effective activity at [now].
     *
     * A burst only lasts a few seconds: holding its value until the next burst
     * meant a single brisk movement kept the strain pinned at 100 for ten
     * minutes, which drained the gauge far faster than reality. The value now
     * decays back to a resting level once the burst is old.
     */
    private fun effectiveActivity(now: Long): Double {
        val raw = synchronized(lock) { currentActivity }
        if (raw < 0.0) return 0.0
        val intervalS = lastBurstIntervalS.toDouble().coerceAtLeast(1.0)
        val ageS = ((now - lastBurstAtMs) / 1000.0).coerceAtLeast(0.0)
        // The value is held for two thirds of the interval, then decays with a
        // time constant equal to the interval. Expressing both relative to the
        // interval keeps the shape of the curve — and therefore the strain the
        // phone integrates — unchanged when the interval is lengthened.
        val holdS = intervalS * BURST_HOLD_RATIO
        if (ageS <= holdS) return raw
        val decayed = raw * Math.exp(-(ageS - holdS) / intervalS)
        return decayed.coerceAtLeast(RESTING_ACTIVITY)
    }

    /**
     * Queues the window that just ended.
     *
     * @param flush true at sync time (push everything to the phone), false after
     *        a burst (only queue it: sending is the expensive part, and it now
     *        happens on the sync schedule). This split is what lets the watch
     *        keep measuring at full resolution while the radio sleeps.
     */
    private fun publishWindow(flush: Boolean) {
        val now = System.currentTimeMillis()
        // The publish that follows a burst counts as the last one: without this
        // the timer published a second, empty window right after every burst,
        // doubling the radio traffic for nothing.
        lastPublishMs = now
        WatchState.montreNonPortee = !watchWornNow()

        val battery = watchBatteryPercent()
        val intervalMin = preferences.syncIntervalMin
        val windowS = if (lastQueuedAtMs == 0L) 0.0 else (now - lastQueuedAtMs) / 1000.0

        val reading: Reading? = synchronized(lock) {
            if (currentActivity < 0.0 && heartRateCount == 0) {
                null
            } else {
                val r = Reading(
                    watchTimeMs = now,
                    heartRate = when {
                        heartRateCount > 0 -> heartRateSum / heartRateCount
                        // The last known value is only sent while it is still
                        // fresh. Forwarding an hours-old heart rate made the phone
                        // believe the sensor was alive and the body awake, which
                        // is exactly how a night failed to open.
                        sensors.heartRateRecent() -> lastHeartRate
                        else -> 0.0
                    },
                    rr = emptyList(),          // not exposed by Wear OS
                    activity = effectiveActivity(now),
                    steps = 0, // steps are not collected any more: field kept for the protocol
                    durationS = windowS.coerceIn(0.0, MAX_WINDOW_S),
                    watchWorn = watchWornNow(),
                    watchBattery = battery,
                    syncIntervalMin = intervalMin,
                )
                heartRateSum = 0.0
                heartRateCount = 0
                r
            }
        }
        if (reading == null) {
            Log.d(TAG, "empty window: no burst, heart rate or steps received")
            if (flush) flushQueue()
            return
        }
        lastQueuedAtMs = now
        // Health values: debug builds only.
        if (BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "window: heartRate=%.1f act=%.3f steps=%d".format(
                    reading.heartRate, reading.activity, reading.steps,
                ),
            )
        }

        // The watch is the authority on the night: feed it the same sample the
        // phone receives, and send the report once, when it detects the waking.
        val report = sleepTracker.add(
            SleepTracker.Sample(
                tMs = now,
                heartRate = reading.heartRate,
                activity = reading.activity,
                worn = reading.watchWorn,
            ),
        )
        if (report != null) {
            pendingSleep = report
            // The night does not wait for the next sync, and it must not: the
            // report is what refills the gauge, and the periodic sync can be two
            // hours away. A report that could not be delivered is retried on its
            // own schedule.
            nightRetryAtMs = 0L
            nightRetryStep = 0
            WatchState.lastMessage = "Night recorded"
            Log.i(
                TAG,
                "night recorded: ${"%.1f".format(report.durationHours)} h, " +
                    "ending ${report.endMs}",
            )
        }
        saveSleepState(force = report != null)

        synchronized(queue) {
            queue.addLast(reading)
            while (queue.size > MAX_PENDING) queue.removeFirst()
        }
        // A night is the one moment the phone must hear about immediately.
        if (flush || report != null) flushQueue() else saveQueue()
        updateNotification(reading)
    }

    private fun flushQueue() {
        sendPendingSleep()
        val batch = synchronized(queue) {
            val list = queue.take(MAX_BATCH)
            repeat(list.size) { queue.removeFirst() }
            list
        }
        if (batch.isEmpty()) {
            WatchState.lastMessage = "nothing to send"
            return
        }

        var sent = 0
        val unsent = ArrayList<Reading>()
        for (reading in batch) {
            val answer = bluetooth.send(reading.toJson(++sequence))
            if (answer == null) {
                unsent.add(reading)
                break
            }
            sent++
            lastSuccessMs = System.currentTimeMillis()
            val state = stateFromJson(answer)
            if (state != null) {
                WatchState.majEtat(state)
                // The first valid state reply binds this watch to this phone.
                if (pairing.phoneAddress == null) {
                    bluetooth.remoteAddress?.let { pairing.phoneAddress = it }
                }
            }
        }
        // Everything from the first failure stays queued for the next tick.
        if (unsent.isNotEmpty()) {
            val firstFailed = batch.indexOf(unsent.first())
            if (firstFailed >= 0) unsent.addAll(batch.subList(firstFailed + 1, batch.size))
            synchronized(queue) { unsent.forEach { queue.addLast(it) } }
        }

        if (sent > 0) {
            packetsSent += sent
            acknowledged += sent
            WatchState.majEnvoi(packetsSent)
            WatchState.updateAcknowledged(acknowledged)
            // Tell the phone the batch is complete: it then applies everything
            // it buffered and answers with the up-to-date state, which is the
            // one the watch displays.
            val endAnswer = bluetooth.send(com.bodybattery.core.Protocol.END_OF_BATCH)
            if (endAnswer != null) {
                stateFromJson(endAnswer)?.let { WatchState.majEtat(it) }
            }
            WatchState.lastMessage = "$sent received over Bluetooth"
            Log.i(TAG, "sync '$lastSyncTrigger': sent $sent reading(s)")
        } else {
            offlinePackets += batch.size
            WatchState.majHorsLigne(offlinePackets)
            WatchState.lastMessage = "${bluetooth.status()}, ${queueSize()} pending"
            // Do not wait a whole interval to try again: the phone was simply
            // out of range for a moment.
            nextSyncAtMs = System.currentTimeMillis() + RETRY_AFTER_FAILURE_MS
            Log.i(TAG, "sync '$lastSyncTrigger' failed, ${queueSize()} reading(s) pending")
            Log.i(TAG, "Bluetooth unavailable, ${queueSize()} reading(s) pending")
        }
    }

    /**
     * Sends the night report, if one is waiting.
     *
     * The report is a single message sent at waking; it stays on disk until the
     * phone acknowledges it, so a link failure delays it instead of losing it.
     */
    private fun sendPendingSleep() {
        val report = pendingSleep ?: return
        val answer = bluetooth.send(report.toJson())
        if (answer == null) {
            // Spaced retries rather than polling: the night is the one thing the
            // person wants at waking, but a dead link must not wake the radio
            // every minute for it.
            val delayMin = NIGHT_RETRY_MINUTES[
                nightRetryStep.coerceIn(0, NIGHT_RETRY_MINUTES.lastIndex),
            ]
            nightRetryStep = (nightRetryStep + 1).coerceAtMost(NIGHT_RETRY_MINUTES.size)
            nightRetryAtMs = System.currentTimeMillis() + delayMin * 60_000L
            WatchState.lastMessage = "Night pending, retry in ${delayMin}min"
            Log.i(TAG, "night report failed (${bluetooth.status()}), retry in $delayMin min")
            return
        }
        lastSuccessMs = System.currentTimeMillis()
        val state = stateFromJson(answer) ?: return
        WatchState.majEtat(state)
        pendingSleep = null
        nightRetryAtMs = 0L
        nightRetryStep = 0
        saveSleepState(force = true)
        WatchState.lastMessage = "Night sent"
        Log.i(TAG, "night report sent")
    }

    private fun saveSleepState(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSleepSaveMs < SAVE_INTERVAL_MS) return
        lastSleepSaveMs = now
        try {
            val editor = getSharedPreferences(SLEEP_PREFS, MODE_PRIVATE).edit()
            editor.putString(KEY_SLEEP_TRACKER, sleepTracker.snapshot().toJson())
            val pending = pendingSleep
            if (pending == null) editor.remove(KEY_PENDING_SLEEP)
            else editor.putString(KEY_PENDING_SLEEP, pending.toJson())
            editor.apply()
        } catch (e: Exception) {
            Log.w(TAG, "could not persist the night state: ${e.message}")
        }
    }

    private fun restoreSleepState() {
        try {
            val prefs = getSharedPreferences(SLEEP_PREFS, MODE_PRIVATE)
            prefs.getString(KEY_SLEEP_TRACKER, null)?.let { text ->
                SleepTrackerState.fromJson(text)?.let { sleepTracker.restore(it) }
            }
            prefs.getString(KEY_PENDING_SLEEP, null)?.let { text ->
                pendingSleep = sleepReportFromJson(text)
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not restore the night state: ${e.message}")
        }
    }

    private fun queueSize(): Int = synchronized(queue) { queue.size }

    /**
     * Whether the watch is on the wrist.
     *
     * A plausible heart-rate sample is the ground truth: it can only be measured
     * through skin contact. The Health Services availability flag flaps
     * (`ACQUIRING`, then a momentary `UNAVAILABLE_DEVICE_OFF_BODY`) while the
     * optical sensor settles, so it is only used when no fresh sample exists.
     */
    private fun watchWornNow(): Boolean {
        if (sensors.heartRateRecent()) return true
        return !sensors.disponibiliteFc.contains("OFF_BODY", ignoreCase = true)
    }

    // ------------------------------------------------------------------ queue

    /**
     * Persists the pending queue.
     *
     * Throttled: rewriting the whole file on every send meant a full file write
     * every thirty seconds, and a growing one — with a queue of thousands of
     * readings — all night long. The queue is only ever a crash-recovery copy,
     * so a few minutes of lag is a fair trade.
     */
    private fun saveQueue(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveMs < SAVE_INTERVAL_MS) return
        lastSaveMs = now
        synchronized(saveLock) {
            try {
                val snapshot = synchronized(queue) { queue.toList() }
                writeAtomically(pendingFile, snapshot.joinToString("\n") { it.toJson(0L) })
            } catch (e: Exception) {
                Log.w(TAG, "could not persist the queue: ${e.message}")
            }
        }
    }

    /** Writes through a sibling temporary file, then renames it over [target]. */
    private fun writeAtomically(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            // Some storages refuse to rename over an existing file.
            target.writeText(content)
            tmp.delete()
        }
    }

    private fun loadQueue() {
        try {
            if (!pendingFile.exists()) return
            var loaded = 0
            pendingFile.readLines().forEach { line ->
                if (line.isBlank()) return@forEach
                val reading = readingFromJson(line) ?: return@forEach
                synchronized(queue) {
                    if (queue.size < MAX_PENDING) {
                        queue.addLast(reading)
                        loaded++
                    }
                }
            }
            pendingFile.delete()
            if (loaded > 0) {
                offlinePackets = loaded.toLong()
                WatchState.lastMessage = "$loaded reading(s) restored"
                Log.i(TAG, "$loaded pending reading(s) restored from disk")
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not restore the queue: ${e.message}")
        }
    }

    // ----------------------------------------------------------- notification

    private fun startForeground() {
        val channel = "body_battery_wear"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(channel) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        channel,
                        getString(R.string.channel_name),
                        NotificationManager.IMPORTANCE_LOW,
                    ),
                )
            }
        }
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(getString(R.string.collection_running)),
            )
        } catch (e: Exception) {
            Log.w(TAG, "foreground promotion refused: ${e.javaClass.simpleName}")
        }
    }

    /**
     * The notification is refreshed at most once every few minutes.
     *
     * On Wear OS every post is handed to the notification stream manager, which
     * converts, stores and logs it; reposting on every send kept the system
     * awake all night for a text that changes by one digit.
     */
    private fun updateNotification(reading: Reading) {
        val now = System.currentTimeMillis()
        if (now - lastNotificationMs < NOTIFICATION_MIN_INTERVAL_MS) return
        lastNotificationMs = now
        try {
            val hr = if (reading.heartRate > 0) "FC ${reading.heartRate.toInt()}" else "FC --"
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification("$hr · ${queueSize()} pending"))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(text: String): Notification {
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, WatchActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, "body_battery_wear")
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_battery)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .build()
    }

    // ---------------------------------------------------------------- standby

    // No wake lock is held: the foreground service is enough, and the old 12-hour
    // lock is what used to keep the watch from sleeping.

    override fun onDestroy() {
        WatchState.collecteEnCours = false
        saveQueue(force = true)
        saveSleepState(force = true)
        try {
            sensors.stop()
        } catch (_: Exception) {
        }
        try {
            syncServer?.stop()
        } catch (_: Exception) {
        }
        syncServer = null
        bluetooth.close()
        executor.shutdownNow()
        Log.i(TAG, "collection stopped")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CollectionService"

        /** Length of one accelerometer burst. */
        const val BURST_DURATION_S = 20L

        /** Cadence of the single service timer. */
        const val TICK_S = 30L

        /**
         * Burst interval while the phone answers.
         *
         * Five minutes rather than three: the burst is what costs the battery,
         * and the phone integrates over the elapsed time anyway, so a longer
         * gap costs nothing in accuracy for a walk lasting minutes.
         */
        const val BURST_INTERVAL_S = 300L

        /** Burst interval when it does not: enough to rebuild the day later. */
        const val BURST_INTERVAL_OFFLINE_S = 300L

        /**
         * Burst interval while asleep: enough to detect the waking.
         *
         * Not longer than ten minutes: the waking detector calls a waking on two
         * strong movements that are less than ten minutes apart, and a longer
         * night cadence would make that rule unreachable.
         */
        const val BURST_INTERVAL_ASLEEP_S = 420L

        /** Battery saver: the daytime interval is multiplied by this. */
        const val BURST_INTERVAL_SAVER_FACTOR = 2L

        /**
         * Battery saver at night.
         *
         * Nine minutes is the longest night cadence that still gives the waking
         * detector two consecutive strong movements inside its window.
         */
        const val BURST_INTERVAL_ASLEEP_SAVER_S = 540L

        /**
         * Part of the burst interval during which the activity is used as-is.
         *
         * The rest of the interval decays with a time constant equal to the
         * interval itself; both are ratios, so lengthening the interval keeps
         * the same curve.
         */
        const val BURST_HOLD_RATIO = 2.0 / 3.0

        /** Longest window a reading may describe, in seconds. */
        const val MAX_WINDOW_S = 3_600.0

        /** Activity floor once a burst has faded: sitting still, not zero. */
        const val RESTING_ACTIVITY = 0.06

        /** How long a successful send keeps the link considered alive. */
        const val CONNECTED_WINDOW_MS = 300_000L

        /** Retry delay after a sync that could not reach the phone. */
        const val RETRY_AFTER_FAILURE_MS = 5 * 60_000L

        /** Two automatic syncs closer than this are coalesced. */
        const val AUTO_SYNC_SPACING_MS = 30_000L

        /** Two manual syncs closer than this are coalesced (the phone and the screen can both ask). */
        const val MANUAL_SYNC_COALESCE_MS = 10_000L

        /**
         * Spaced retries for a night report that could not be delivered.
         *
         * In minutes: the first attempts are close because the link usually comes
         * back within a minute, then they spread out so a long outage does not
         * wake the radio every minute.
         */
        val NIGHT_RETRY_MINUTES = longArrayOf(1, 2, 5, 10, 20, 30)

        /** Minimum gap between two on-disk copies of the pending queue. */
        const val SAVE_INTERVAL_MS = 5 * 60_000L

        /** Minimum gap between two notification refreshes. */
        const val NOTIFICATION_MIN_INTERVAL_MS = 5 * 60_000L

        /** Cap on readings kept while offline. */
        const val MAX_PENDING = 10_000

        /** Readings sent per flush. */
        const val MAX_BATCH = 200

        const val NOTIFICATION_ID = 7

        /** Action asking an already running service for an immediate sync. */
        const val ACTION_SYNC = "com.bodybattery.wear.action.SYNC"
        const val EXTRA_TRIGGER = "trigger"

        /**
         * Asks the collection for a sync now, creating the service if needed.
         *
         * Used by the watch screen: opening the app should show real data, not
         * the one from the last two-hourly cycle.
         */
        fun requestSyncNow(context: Context, trigger: String) {
            val intent = Intent(context, CollectionService::class.java)
                .setAction(ACTION_SYNC)
                .putExtra(EXTRA_TRIGGER, trigger)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
            }
        }

        /** Private storage of the night in progress and of the pending report. */
        const val SLEEP_PREFS = "sleep"
        const val KEY_SLEEP_TRACKER = "tracker"
        const val KEY_PENDING_SLEEP = "pending"
    }
}