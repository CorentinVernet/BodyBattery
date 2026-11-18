package com.bodybattery.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.bodybattery.core.Reading
import com.bodybattery.core.Protocol
import com.bodybattery.core.stateFromJson
import com.bodybattery.core.toJson
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.bodybattery.core.readingFromJson
import java.io.File
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Continuous collection on the watch and sending to the phone.
 *
 * Aggregation: the accelerometer produces ~50 readings per second, so each
 * 10-second window is summarized into one [Reading]:
 *
 *  - `activity` = **standard deviation** of the acceleration magnitude. It is
 *    ~0.05 at rest and rises to 1-2 while walking: this is our movement reading,
 *    insensitive to orientation and gravity;
 *  - `heartRate` = mean of the heart rates received during the window;
 *  - `steps` = steps accumulated during the window.
 *
 * The phone is looked up by **declared capability** (`body_battery_phone`) and,
 * failing that, by proximity. Packets go out over the Data Layer; if the phone
 * is unreachable, they are queued and resent as soon as it reappears — which is
 * reported on screen, so as not to leave the user staring at a silent
 * "pending".
 */
class CollectionService : WearableListenerService() {

    private lateinit var sensors: Sensors
    private lateinit var executor: ScheduledExecutorService

    // --- accumulators for the current window ---
    private val lock = Any()
    private var heartRateSum = 0.0
    private var heartRateCount = 0
    private var lastHeartRate = 0.0
    private var windowSteps = 0
    private var currentActivity = -1.0

    private val queue = ArrayDeque<Reading>()
    private val enCoursEnvoi = AtomicBoolean(false)
    private var packetsSent = 0L
    private var offlinePackets = 0L
    private var sequence = 0L

    /** Timestamp of the last successful send, and of the last burst/publish. */
    @Volatile private var lastSuccessMs = 0L
    @Volatile private var lastBurstMs = 0L
    @Volatile private var lastPublishMs = 0L
    @Volatile private var lastDiscoveryMs = 0L

    /**
     * Readings waiting for a link.
     *
     * The queue used to live only in memory, so everything collected while the
     * phone was unreachable — a whole day at work — was lost the first time the
     * service restarted. It is now written to disk.
     */
    private val pendingFile: File by lazy { File(filesDir, "pending_readings.jsonl") }

    private fun saveQueue() {
        try {
            val snapshot = synchronized(queue) { queue.toList() }
            pendingFile.writeText(snapshot.joinToString("\n") { it.toJson(0L) })
        } catch (e: Exception) {
            Log.w(TAG, "could not persist the queue: ${e.message}")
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
    private var accusésRecus = 0L

    /** True while the phone's Wi-Fi server responds. */
    @Volatile private var wifiAvailable = false

    /** Phone server address, learned via DNS-SD or the Data Layer. */
    @Volatile private var address: com.bodybattery.core.PhoneAddress? = null

    /** DNS-SD discovery of the phone on the local network. */
    private var decouverte: PhoneDiscovery? = null

    /** Bluetooth socket to the phone, independent of Play Services. */
    private val bluetooth by lazy { BluetoothChannel(this) }

    override fun onCreate() {
        super.onCreate()
        sensors = Sensors(this)
        executor = Executors.newSingleThreadScheduledExecutor()
        startForeground()

        // Readings collected while the phone was unreachable come back first.
        loadQueue()

        // Heart rate is handled by Health Services: it alone decides the optical
        // sensor rate, which is the least expensive channel.
        sensors.start(
            onFc = { heartRate -> synchronized(lock) { heartRateSum += heartRate; heartRateCount++; lastHeartRate = heartRate } },
            onPas = { n -> synchronized(lock) { windowSteps += n } },
        )

        // Everything is driven by one slow tick. The cadence adapts to whether the
        // phone answers: retrying a dead link every 30 s during a whole night is
        // what drained half the battery. When the phone is unreachable, the watch
        // collects less often and stops hammering the radio.
        executor.scheduleWithFixedDelay({ tick() }, TICK_S, TICK_S, TimeUnit.SECONDS)

        // Phone discovery on the local network (DNS-SD): this replaces any
        // hard-coded address.
        decouverte = PhoneDiscovery(this) { found ->
            val changement = address == null || address?.ip != found.ip
            address = found
            WatchState.dernierCanal = "Wi-Fi"
            WatchState.lastMessage = "phone found: ${found.ip}:${found.port}"
            lastDiscoveryMs = System.currentTimeMillis()
            if (changement) executor.execute { flushQueue() }
        }
        decouverte?.start()
        lastDiscoveryMs = System.currentTimeMillis()

        // The Data Layer remains a bootstrap channel: when it works, it avoids
        // waiting for network discovery.
        lookUpPublishedAddress()

        try {
            Wearable.getCapabilityClient(this).addListener(
                { info: CapabilityInfo -> onPhoneFound("capability ${info.nodes.size} node(s)") },
                PHONE_CAPABILITY,
            )
        } catch (e: Exception) {
            Log.w(TAG, "capability listening failed: ${e.message}")
        }
        WatchState.collecteEnCours = true
        Log.i(TAG, "collection started (adaptive tick every ${TICK_S}s)")
    }

    /** True when the watch is actually on the wrist. */
    private fun watchWornNow(): Boolean =
        !sensors.disponibiliteFc.contains("OFF_BODY", ignoreCase = true)

    /**
     * One timer for the whole service.
     *
     * Each pass decides what is due: a movement burst, a send, or a discovery
     * retry. Everything slows down when the phone does not answer, which is the
     * difference between a watch that lasts the night and one that does not.
     */
    private fun tick() {
        try {
            val now = System.currentTimeMillis()
            val connected = now - lastSuccessMs < CONNECTED_WINDOW_MS

            // Movement burst: often when the link is alive, rarely otherwise.
            val burstEvery = if (connected) CADENCE_RAFALE_S else CADENCE_RAFALE_HORS_LIGNE_S
            if (now - lastBurstMs >= burstEvery * 1000L) {
                lastBurstMs = now
                movementBurst()
                return
            }

            // Send: the window is what the phone integrates over.
            val sendEvery = if (connected) PERIODE_ENVOI_S else PERIODE_ENVOI_HORS_LIGNE_S
            if (now - lastPublishMs >= sendEvery * 1000L) {
                lastPublishMs = now
                publishWindow()
                return
            }

            // Discovery: only when there is no address, and not too often.
            if (address == null && now - lastDiscoveryMs >= DISCOVERY_RETRY_MS) {
                lastDiscoveryMs = now
                decouverte?.start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "tick failed: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    /** Last heart-rate sensor availability, for the screen. */
    fun disponibiliteFc(): String = sensors.disponibiliteFc

    /** One accelerometer burst: sensors on, reading, then off. */
    private fun movementBurst() {
        // Heart rate is sampled during the burst only. Leaving the optical sensor
        // registered all night was the main reason the watch lost half its charge.
        sensors.beginHeartRate()
        sensors.burst(
            dureeMs = DUREE_RAFALE_S * 1000L,
            cadenceMicroS = 100_000,           // 10 Hz: plenty
        ) { moyenne ->
            // Whatever the accelerometer did, heart-rate sampling stops here.
            sensors.endHeartRate()
            if (moyenne >= 0.0) {
                synchronized(lock) { currentActivity = moyenne }
                updateNotification()
                // Publish as soon as the burst ends: otherwise the first reading
                // would wait for the next cycle and the gauge would look frozen
                // at startup.
                executor.execute { publishWindow() }
            }
        }
    }

    override fun onPeerConnected(node: Node) {
        WatchState.lastMessage = "phone connected (${node.displayName})"
        Log.i(TAG, "peer connected: ${node.displayName} / ${node.id}")
        executor.execute { flushQueue() }
    }

    override fun onPeerDisconnected(node: Node) {
        WatchState.lastMessage = "phone disconnected"
        Log.i(TAG, "peer disconnected: ${node.displayName}")
    }

    private fun onPhoneFound(detail: String) {
        WatchState.lastMessage = detail
        executor.execute { flushQueue() }
    }

    /**
     * A window has elapsed: summarize it, queue it, try to send it.
     *
     * Movement comes from the last burst ([currentActivity]) and not from a
     * continuous stream: that is what makes collection acceptable for the
     * battery.
     */
    private fun publishWindow() {
        // The heart-rate sensor state is kept so it can be explained on screen:
        // "watch not worn" is not the same thing as "failure".
        WatchState.montreNonPortee =
            sensors.disponibiliteFc.contains("OFF_BODY", ignoreCase = true)

        val reading: Reading? = synchronized(lock) {
            if (currentActivity < 0.0 && heartRateCount == 0 && windowSteps == 0) {
                null
            } else {
                val m = Reading(
                    watchTimeMs = System.currentTimeMillis(),
                    // Off the wrist there is no heart rate: reusing the last value
                    // would keep feeding a stale number to the gauge for hours.
                    heartRate = when {
                        heartRateCount > 0 -> heartRateSum / heartRateCount
                        watchWornNow() -> lastHeartRate
                        else -> 0.0
                    },
                    rr = emptyList(),          // not exposed by Wear OS
                    activity = currentActivity.coerceAtLeast(0.0),
                    steps = windowSteps,
                    durationS = PERIODE_ENVOI_S.toDouble(),
                    watchWorn = watchWornNow(),
                )
                heartRateSum = 0.0
                heartRateCount = 0
                windowSteps = 0
                m
            }
        }
        if (reading == null) {
            Log.d(TAG, "empty window: no burst, heart rate or steps received")
            return
        }
        Log.d(TAG, "window: heartRate=%.1f act=%.3f steps=%d".format(reading.heartRate, reading.activity, reading.steps))

        synchronized(queue) {
            queue.addLast(reading)
            // The cap used to be 60 readings, i.e. half an hour. A whole day at
            // work produces far more than that, so readings were being dropped
            // exactly when they could not be sent.
            while (queue.size > MAX_PENDING) queue.removeFirst()
        }
        // Saved after the send attempt, never before: writing the queue first
        // would persist a reading that is about to be delivered.
        flushQueue()
        saveQueue()
        updateNotification(reading)
    }

    /**
     * Sends the queue to the phone.
     *
     * Two paths, in order:
     *
     *  1. **Direct HTTP** over the local network, if the phone has published its
     *     address. This is the reliable, immediate path, and the server response
     *     contains the gauge state;
     *  2. **Data Layer** (`DataClient`) as a fallback, which has never been
     *     willing to deliver in this direction on this pair of devices but costs
     *     nothing to attempt.
     *
     * The Data Layer is mainly a bootstrap channel: it is through it that we
     * learn the phone's address, and in that direction it works.
     */
    private fun flushQueue() {
        if (!enCoursEnvoi.compareAndSet(false, true)) return

        val batch = synchronized(queue) {
            // Bounded: after a long outage the queue can hold thousands of
            // readings, and sending them all in one pass would block the worker
            // for a long time. The rest goes out on the following ticks.
            val liste = queue.take(MAX_BATCH)
            repeat(liste.size) { queue.removeFirst() }
            liste
        }
        if (batch.isEmpty()) {
            WatchState.lastMessage = "nothing to send"
            enCoursEnvoi.set(false)
            return
        }

        val target = address
        if (target == null) {
            // No local network address — but Bluetooth does not need one. This
            // is the "phone on mobile data, watch off Wi-Fi" case, and it was
            // wrongly giving up here instead of trying the socket.
            if (sendOverBluetooth(batch)) return
            WatchState.lastMessage = "phone not found yet, ${queueSize()} pending"
            synchronized(queue) { batch.forEach { queue.addLast(it) } }
            enCoursEnvoi.set(false)
            return
        }
        sendOverHttp(target, batch)
    }

    /**
     * Fallback when no local network is available.
     *
     * That is the case as soon as you leave home on 5G: the watch and the phone
     * no longer share Wi-Fi. The readings are then written to the **Data
     * Layer**, which travels over Bluetooth — the channel that stays available
     * everywhere. The phone re-reads them periodically; if this channel does not
     * deliver (see README), the readings stay queued and will go out over HTTP
     * on the next return to the network.
     */
    private fun sendOverDataLayer(batch: List<Reading>) {
        try {
            val client = Wearable.getDataClient(this)
            var restants = batch.size
            var failures = 0
            batch.forEach { m ->
                val seq = ++sequence
                val requete = PutDataRequest
                    .createWithAutoAppendedId(Protocol.MEASUREMENT_PREFIX)
                    .setData(m.toJson(seq).toByteArray())
                client.putDataItem(requete)
                    .addOnSuccessListener {
                        offlinePackets++
                        WatchState.majHorsLigne(offlinePackets)
                        if (--restants == 0) {
                            WatchState.dernierCanal = "Bluetooth"
                            WatchState.lastMessage =
                                "off Wi-Fi: ${queueSize()} pending, ${offlinePackets} over Bluetooth"
                            enCoursEnvoi.set(false)
                        }
                    }
                    .addOnFailureListener { e ->
                        failures++
                        Log.w(TAG, "Data Layer rejected: ${e.message}")
                        synchronized(queue) { queue.addLast(m) }
                        if (--restants == 0) {
                            WatchState.lastMessage = "no channel available, ${queueSize()} pending"
                            enCoursEnvoi.set(false)
                        }
                    }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Data Layer fallback failed: ${e.message}")
            synchronized(queue) { batch.forEach { queue.addLast(it) } }
            WatchState.lastMessage = "no channel available"
            enCoursEnvoi.set(false)
        }
    }

    /**
     * Asks the phone to publish its server address.
     *
     * `MessageClient` is used because this is the direction that works reliably
     * on this pair of devices: the phone is awake when the app is open, and it
     * answers by republishing its address.
     */
    private fun requestAddress() {
        if (address != null) return
        try {
            val messages = Wearable.getMessageClient(this)
            Wearable.getNodeClient(this).connectedNodes
                .addOnSuccessListener { nodes ->
                    nodes.filter { it.isNearby }.forEach { node ->
                        messages.sendMessage(
                            node.id,
                            Protocol.ADDRESS_REQUEST_PATH,
                            ByteArray(0),
                        )
                    }
                    if (nodes.none { it.isNearby }) {
                        WatchState.lastMessage = "no phone reachable"
                    }
                }
                .addOnFailureListener {
                    Log.w(TAG, "address request: ${it.message}")
                }
        } catch (e: Exception) {
            Log.w(TAG, "address request failed: ${e.message}")
        }
    }

    /** HTTP POST of a batch of readings; the response brings the displayed gauge up to date. */
    private fun sendOverHttp(
        target: com.bodybattery.core.PhoneAddress,
        batch: List<Reading>,
    ) {
        var succeeded = 0
        var failures = 0
        for (m in batch) {
            try {
                val url = java.net.URL("http://${target.ip}:${target.port}/reading")
                val conn = url.openConnection() as java.net.HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.connectTimeout = 5_000
                    conn.readTimeout = 5_000
                    conn.setRequestProperty("Content-Type", "application/json")
                    val body = m.toJson(++sequence).toByteArray()
                    conn.setFixedLengthStreamingMode(body.size)
                    conn.outputStream.use { it.write(body) }

                    val code = conn.responseCode
                    if (code == 200) {
                        succeeded++
                        packetsSent++
                        lastSuccessMs = System.currentTimeMillis()
                        WatchState.majEnvoi(packetsSent)
                        // The response contains the state: no need to wait for a
                        // return message anymore.
                        conn.inputStream.bufferedReader().use { lecteur ->
                            val text = lecteur.readText()
                            com.bodybattery.core.stateFromJson(text)?.let {
                                WatchState.majEtat(it)
                            }
                        }
                    } else {
                        failures++
                        Log.w(TAG, "HTTP $code for a reading")
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                failures++
                Log.w(TAG, "POST failed: ${e.message}")
            }
        }
        saveQueue()
        if (succeeded > 0) {
            // Cumulative, not just the last batch: that total is what gets displayed.
            accusésRecus += succeeded
            WatchState.updateAcknowledged(accusésRecus)
        }

        when {
            // Everything went through: Wi-Fi is available, note it to avoid
            // retrying the Data Layer for hours.
            failures == 0 -> {
                wifiAvailable = true
                WatchState.dernierCanal = "Wi-Fi"
                WatchState.lastMessage = "$succeeded received over Wi-Fi"
                Log.i(TAG, "sent $succeeded reading(s) over Wi-Fi")
                enCoursEnvoi.set(false)
            }
            // None went through: we have probably left the local network.
            // Bluetooth comes first: it works wherever the phone is, and it does
            // not depend on the Data Layer, which fails on some device pairs.
            succeeded == 0 -> {
                wifiAvailable = false
                Log.i(TAG, "Wi-Fi unavailable, trying Bluetooth")
                if (!sendOverBluetooth(batch)) {
                    Log.i(TAG, "Bluetooth unavailable, falling back to the Data Layer")
                    sendOverDataLayer(batch)
                }
            }
            // Mixed case: keep what is left for the next cycle.
            else -> {
                synchronized(queue) { batch.takeLast(failures).forEach { queue.addLast(it) } }
                WatchState.lastMessage = "$succeeded over Wi-Fi, $failures pending"
                enCoursEnvoi.set(false)
            }
        }
    }

    private fun queueSize(): Int = synchronized(queue) { queue.size }

    /**
     * Sends the batch over a plain Bluetooth socket.
     *
     * Returns true when everything went out, false when the channel is not
     * available and the caller should try the Data Layer instead.
     *
     * This is the channel that answers the real need: the watch is always within
     * Bluetooth range of the phone, whatever the network, and unlike the Data
     * Layer it does not depend on Play Services delivering anything.
     */
    private fun sendOverBluetooth(batch: List<Reading>): Boolean {
        var sent = 0
        val remaining = ArrayList<Reading>()
        for (reading in batch) {
            val answer = bluetooth.send(reading.toJson(++sequence))
            if (answer == null) {
                remaining.add(reading)
                break
            }
            sent++
            com.bodybattery.core.stateFromJson(answer)?.let { WatchState.majEtat(it) }
            lastSuccessMs = System.currentTimeMillis()
        }
        // Everything after the first failure stays queued.
        if (remaining.isNotEmpty()) {
            val index = batch.indexOf(remaining.first())
            if (index > 0) remaining.addAll(batch.subList(index + 1, batch.size))
            synchronized(queue) { remaining.forEach { queue.addLast(it) } }
        }

        if (sent > 0) {
            packetsSent += sent
            WatchState.majEnvoi(packetsSent)
            WatchState.dernierCanal = "Bluetooth"
            WatchState.lastMessage = "$sent received over Bluetooth"
            Log.i(TAG, "sent $sent reading(s) over Bluetooth")
            enCoursEnvoi.set(false)
            return sent == batch.size
        }
        return false
    }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != Protocol.STATE_PATH) return
        val e = stateFromJson(String(event.data))
        if (e != null) {
            WatchState.majEtat(e)
            WatchState.lastMessage = "state received: ${e.percentage} %"
            Log.d(TAG, "state received from phone: ${e.percentage} %")
        }
    }

    /**
     * The phone deletes items after reading them: that is our acknowledgement.
     * Counting them distinguishes "sent" from "received", which the success of a
     * send does not tell us.
     *
     * The address published by the phone is also read here, which opens the HTTP
     * channel.
     */
    override fun onDataChanged(events: com.google.android.gms.wearable.DataEventBuffer) {
        var deleted = 0
        for (event in events) {
            if (event.type == com.google.android.gms.wearable.DataEvent.TYPE_DELETED &&
                Protocol.isMeasurementPath(event.dataItem.uri.path)
            ) {
                deleted++
            }
            if (event.type == com.google.android.gms.wearable.DataEvent.TYPE_CHANGED &&
                event.dataItem.uri.path == Protocol.ADDRESS_PATH
            ) {
                val text = event.dataItem.data?.let { String(it) }
                val nouvelle = text?.let { com.bodybattery.core.addressFromJson(it) }
                if (nouvelle != null && nouvelle != address) {
                    address = nouvelle
                    WatchState.lastMessage = "phone at ${nouvelle.ip}:${nouvelle.port}"
                    Log.i(TAG, "phone address received: ${nouvelle.ip}:${nouvelle.port}")
                    executor.execute { flushQueue() }
                }
            }
        }
        if (deleted > 0) {
            accusésRecus += deleted
            WatchState.updateAcknowledged(accusésRecus)
            Log.d(TAG, "phone consumed $deleted reading(s)")
        }
    }

    /**
     * At startup, re-read the phone address already published: otherwise we
     * would have to wait for the next publication (up to 30 s) before the first
     * HTTP send.
     */
    private fun lookUpPublishedAddress() {
        try {
            Wearable.getDataClient(this).dataItems
                .addOnSuccessListener { elements ->
                    for (element in elements) {
                        if (element.uri.path != Protocol.ADDRESS_PATH) continue
                        val text = element.data?.let { String(it) } ?: continue
                        val a = com.bodybattery.core.addressFromJson(text)
                        if (a != null) {
                            address = a
                            WatchState.lastMessage = "phone at ${a.ip}:${a.port}"
                            Log.i(TAG, "address found: ${a.ip}:${a.port}")
                        }
                    }
                }
                .addOnFailureListener { Log.w(TAG, "address read: ${it.message}") }
        } catch (e: Exception) {
            Log.w(TAG, "address read failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------ foreground
    private fun startForeground() {
        val canal = "body_battery_wear"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(canal) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        canal,
                        getString(R.string.channel_name),
                        NotificationManager.IMPORTANCE_LOW,
                    )
                )
            }
        }
        // The system can start this service to deliver a Wear message while the
        // app is in the background; promotion is then refused. We do not fail the
        // service because of that.
        try {
            startForeground(NOTIFICATION_ID, construireNotification("Collecting…"))
        } catch (e: Exception) {
            Log.w(TAG, "foreground service refused (${e.javaClass.simpleName})")
        }
    }

    private fun construireNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, WatchActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, "body_battery_wear")
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_battery)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    /**
     * The notification is only brought up to date on each send (every 5 min).
     * Refreshing it every 10 s woke the screen and was expensive.
     */
    private fun updateNotification(m: Reading) {
        try {
            val fcTxt = if (m.heartRate > 0) "FC ${m.heartRate.toInt()}" else "FC --"
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, construireNotification("$fcTxt · ${queueSize()} pending"))
        } catch (_: Exception) {
        }
    }

    /** Light update, without queue detail: once per burst. */
    private fun updateNotification() {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, construireNotification("Reading en cours"))
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ standby
    // No wake lock is taken. The old version held one for 12 h: that is what kept
    // the watch from sleeping and drained its battery. The foreground service is
    // enough to stay alive; bursts run when the processor is woken by the
    // scheduler alarm.

    override fun onDestroy() {
        WatchState.collecteEnCours = false
        // Anything still waiting for a link is written to disk before leaving.
        saveQueue()
        try {
            sensors.stop()
        } catch (_: Exception) {
        }
        try {
            decouverte?.stop()
        } catch (_: Exception) {
        }
        executor.shutdownNow()
        Log.i(TAG, "collection stopped")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CollectionService"

        /** Length of one accelerometer burst. */
        const val DUREE_RAFALE_S = 20L

        /** Cadence of the single service timer. */
        const val TICK_S = 15L

        /** Burst interval while the phone answers. */
        const val CADENCE_RAFALE_S = 180L

        /**
         * Burst interval when the phone does not answer.
         *
         * The point is not to keep a live gauge nobody can see: it is to record
         * enough to rebuild the day once the link is back. Sampling ten times
         * less matters over a whole night.
         */
        const val CADENCE_RAFALE_HORS_LIGNE_S = 600L

        /** Send interval while the phone answers. */
        const val PERIODE_ENVOI_S = 30L

        /** Send interval when it does not: nothing is lost, but the radio rests. */
        const val PERIODE_ENVOI_HORS_LIGNE_S = 300L

        /** How long a successful send keeps the link considered alive. */
        const val CONNECTED_WINDOW_MS = 300_000L

        /** Minimum gap between two DNS-SD retries when no address is known. */
        const val DISCOVERY_RETRY_MS = 300_000L

        /**
         * Cap on the number of readings kept while offline.
         *
         * At one reading every 5 minutes that is about 35 days, far more than any
         * realistic outage, and it keeps the file small.
         */
        const val MAX_PENDING = 10_000

        /** Readings sent per flush: the remainder waits for the next tick. */
        const val MAX_BATCH = 200

        /**
         * Capability the phone app declares so it can be found without relying on
         * Bluetooth proximity.
         */
        const val PHONE_CAPABILITY = "body_battery_phone"

        const val NOTIFICATION_ID = 7
    }
}
