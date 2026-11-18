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
import com.bodybattery.core.Reading
import com.bodybattery.core.Protocol
import com.bodybattery.core.etatVersJson
import com.bodybattery.core.readingFromJson
import com.bodybattery.core.sequenceFromJson
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Receives readings from the watch and updates the gauge.
 *
 * The service runs in the background so the battery keeps being computed when
 * the app is not on screen, and shows a discreet notification with the current
 * percentage.
 */
class BatteryService : WearableListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null

    /**
     * Listeners registered at runtime, **in addition to** the service
     * declaration in the manifest.
     *
     * The manifest declaration is normally enough. If delivery does not happen,
     * this explicit registration receives the data through another route and
     * shows which of the two works.
     */
    private val dataListener =
        com.google.android.gms.wearable.DataClient.OnDataChangedListener { evenements ->
            Log.i(TAG, "runtime listener: ${evenements.count} data event(s)")
            onDataChanged(evenements)
        }

    private val messageListener =
        com.google.android.gms.wearable.MessageClient.OnMessageReceivedListener { evenement ->
            Log.i(TAG, "runtime listener: message ${evenement.path}")
            onMessageReceived(evenement)
        }

    /**
     * Fallback channel: the watch posts its readings over HTTP on the local
     * network. Used when the Data Layer does not deliver.
     */
    private var server: MeasurementServer? = null
    private var addressPublishingJob: Job? = null

    /** DNS-SD advertisement of the server, so the watch finds it on its own. */
    private var advertiser: NsdAdvertiser? = null

    /** Bluetooth channel with the watch, independent of Play Services. */
    private var bluetooth: BluetoothBridge? = null

    private fun registerListeners() {
        try {
            val data = Wearable.getDataClient(this)
            data.addListener(dataListener)
                .addOnSuccessListener { Log.i(TAG, "DataClient listener registered") }
                .addOnFailureListener { Log.w(TAG, "DataClient listener refused: ${it.message}") }
            Wearable.getMessageClient(this)
                .addListener(messageListener)
                .addOnSuccessListener { Log.i(TAG, "MessageClient listener registered") }
                .addOnFailureListener { Log.w(TAG, "MessageClient listener refused: ${it.message}") }
        } catch (e: Exception) {
            Log.w(TAG, "listener registration failed: ${e.message}")
        }
    }

    private fun removeListeners() {
        try {
            Wearable.getDataClient(this).removeListener(dataListener)
            Wearable.getMessageClient(this).removeListener(messageListener)
        } catch (_: Exception) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        SharedState.initialise(this)
        startForeground()
        declareCapability()
        registerListeners()
        startLocalServer()
        // Re-arms the watchdog: a background service can be killed by the system
        // (it was found dead after a night, so the watch was talking to nobody),
        // and this alarm is what brings it back.
        KeepAliveReceiver.schedule(this)
        // Items written while the app was closed are still there.
        scope.launch {
            delay(1_500)
            catchUpPendingItems()
        }
        loop = scope.launch {
            var tours = 0
            while (true) {
                delay(10_000)
                tours++
                // Re-reading the items written by the watch regularly makes the
                // link independent of delivery by the system: even if the event
                // never arrives, the reading still gets read.
                // Re-read every 10 s: this is what keeps the link working
                // off Wi-Fi (the watch falls back to the Bluetooth Data Layer).
                catchUpPendingItems()
                SharedState.refresh()
                updateNotification()
            }
        }
    }

    /**
     * Declares the "body_battery_phone" capability at runtime.
     *
     * The `res/values/wear.xml` queue already declares it when the process
     * starts, but the explicit call guarantees it is visible even if the Play
     * Services process initialised earlier.
     */
    private fun declareCapability() {
        try {
            Wearable.getCapabilityClient(this)
                .addLocalCapability(PHONE_CAPABILITY)
                .addOnSuccessListener { Log.i(TAG, "capability $PHONE_CAPABILITY declared") }
                .addOnFailureListener {
                    // 4006 = DUPLICATE_CAPABILITY: the `wear.xml` queue already
                    // declared it. This is not an error.
                    if (it.message?.contains("DUPLICATE") == true) {
                        Log.i(TAG, "capability $PHONE_CAPABILITY already declared")
                    } else {
                        Log.w(TAG, "capability refused: ${it.message}")
                    }
                }
        } catch (e: Exception) {
            Log.w(TAG, "capability unavailable: ${e.message}")
        }
    }

    /**
     * Opens the local server and publishes the phone's address to the Data
     * Layer, so the watch knows where to post.
     */
    private fun startLocalServer() {
        val s = MeasurementServer(
            onReading = { reading ->
                SharedState.onReading(reading, System.currentTimeMillis())
                replyToWatch()
                updateNotification()
            },
            etatCourant = {
                SharedState.state?.let { etatVersJson(it) } ?: """{"error":"no state yet"}"""
            },
        )
        server = s
        s.start()

        // DNS-SD advertisement: this is what lets the watch find the phone, and
        // on which port, without any address being configured.
        advertiser = NsdAdvertiser(this)
        advertiser?.start(s.portEffectif)

        // The address is shown in plain text on the main screen: useful for
        // diagnosing, and for an HTTP test from a computer.
        SharedState.serverAddress =
            s.localAddress()?.let { "$it:${s.portEffectif}" } ?: ""
        SharedState.report("local server at ${SharedState.serverAddress}")

        // Repeated publication of the address to the Data Layer: a bootstrap
        // channel, for when it feels like working.
        addressPublishingJob = scope.launch {
            while (true) {
                val ip = s.localAddress()
                if (ip != null) publishAddress(ip, s.portEffectif)
                delay(30_000)
            }
        }

        // Bluetooth channel: the only one that keeps working when the phone is
        // on mobile data and the watch is not on Wi-Fi, and it does not depend on
        // the Data Layer, which fails to deliver on some device pairs.
        bluetooth = BluetoothBridge(
            context = this,
            onReading = { reading -> SharedState.onReading(reading, System.currentTimeMillis()) },
            stateJson = {
                SharedState.state?.let { etatVersJson(it) } ?: """{"error":"no state yet"}"""
            },
        ).also { it.start() }
    }

    /** Writes the server address to the Data Layer, where the watch reads it. */
    private fun publishAddress(ip: String, port: Int) {
        if (port <= 0) return
        try {
            val payload = """{"ip":"$ip","port":$port}"""
            val requete = com.google.android.gms.wearable.PutDataRequest
                .create(Protocol.ADDRESS_PATH)
                .setData(payload.toByteArray())
            Wearable.getDataClient(this).putDataItem(requete)
                .addOnSuccessListener {
                    Log.i(TAG, "address published: $ip:$port")
                }
                .addOnFailureListener {
                    Log.w(TAG, "address publication refused: ${it.message}")
                }
        } catch (e: Exception) {
            Log.w(TAG, "publication failed: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // WearableListenerService also starts this service for messages.
        // onBind is deliberately not overridden: its internal binding must stay intact.
        SharedState.initialise(this)
        return START_STICKY
    }

    override fun onMessageReceived(event: MessageEvent) {
        SharedState.report("message ${event.path} received (${event.data.size} bytes)")
        Log.i(TAG, "message received: path=${event.path} (${event.data.size} bytes) " +
            "from ${event.sourceNodeId}")
        try {
            // The watch is asking where to post: republish immediately.
            if (event.path == Protocol.ADDRESS_REQUEST_PATH) {
                server?.let { s -> s.localAddress()?.let { publishAddress(it, s.portEffectif) } }
                return
            }
            if (event.path != Protocol.MEASUREMENT_PATH) return
            val reading: Reading = readingFromJson(String(event.data)) ?: run {
                Log.w(TAG, "unreadable message (${event.data.size} bytes)")
                return
            }
            SharedState.onReading(reading, System.currentTimeMillis())
            Log.i(TAG, "reading integrated (message): heartRate=${reading.heartRate}")
            replyToWatch()
            updateNotification()
        } catch (e: Exception) {
            Log.e(TAG, "message processing failed", e)
        }
    }

    /** Called by the Data Layer when the watch becomes reachable. */
    override fun onPeerConnected(node: com.google.android.gms.wearable.Node) {
        Log.i(TAG, "watch connected: ${node.displayName} / ${node.id}")
    }

    /**
     * Receives readings through the Data Layer.
     *
     * The watch writes data items (rather than messages): the system keeps them
     * and delivers them to us even if the app was closed. That is what makes
     * the link reliable — a message, by contrast, is lost when nobody is listening.
     */
    override fun onDataChanged(events: com.google.android.gms.wearable.DataEventBuffer) {
        val all = events.toList()
        val toRead = all
            .filter { it.type == com.google.android.gms.wearable.DataEvent.TYPE_CHANGED }
            .filter { Protocol.isMeasurementPath(it.dataItem.uri.path) }
        Log.i(TAG, "onDataChanged: ${all.size} event(s), ${toRead.size} reading(s)")
        if (toRead.isEmpty()) return
        val traites = processItems(toRead.map { it.dataItem }, "event")
        if (traites > 0) {
            replyToWatch()
            updateNotification()
        }
    }

    /**
     * Re-reads the pending items, then **deletes** them.
     *
     * Deletion serves two purposes: it avoids processing the same readings
     * again on the next cycle, and it makes delivery observable — an item that
     * disappears after being read proves the phone really received it.
     *
     * Called every 10 s: this is also what makes the link usable **off
     * Wi-Fi**, when the watch falls back to the Data Layer (Bluetooth).
     */
    private fun catchUpPendingItems() {
        // A request is already in flight: do not stack another, wait for the next one.
        if (lectureEnCours.get()) return
        lectureEnCours.set(true)
        try {
            Wearable.getDataClient(this).dataItems
                .addOnSuccessListener { elements ->
                    lectureEnCours.set(false)
                    val items = elements.toList()
                    val readings = items.filter { Protocol.isMeasurementPath(it.uri.path) }
                    if (readings.isEmpty()) {
                        // No pending reading is not an anomaly: it is the normal
                        // case when the watch goes through Wi-Fi, which delivers
                        // directly without dropping anything into the Data Layer.
                        Log.d(TAG, "Data Layer: ${items.size} item(s), no reading")
                        return@addOnSuccessListener
                    }
                    val traites = processItems(readings, "read")
                    if (traites > 0) {
                        SharedState.report("$traites reading(s) received over Bluetooth")
                        replyToWatch()
                        updateNotification()
                    }
                }
                .addOnFailureListener {
                    lectureEnCours.set(false)
                    Log.w(TAG, "read failed: ${it.message}")
                    SharedState.report("read failed: ${it.message}")
                }
        } catch (e: Exception) {
            lectureEnCours.set(false)
            Log.w(TAG, "read unavailable: ${e.message}")
            SharedState.report("Data Layer unavailable: ${e.message}")
        }
    }

    /** Prevents Data Layer reads from stacking up. */
    private val lectureEnCours = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Processes items in sequence order, then deletes them.
     *
     * Sorting is essential: the Data Layer does not guarantee delivery order,
     * and integrating an old reading after a recent one would make the gauge
     * go backwards.
     */
    private fun processItems(
        elements: List<com.google.android.gms.wearable.DataItem>,
        origin: String,
    ): Int {
        val tries = elements.sortedBy { sequenceFromJson(String(it.data ?: ByteArray(0))) }
        val client = Wearable.getDataClient(this)
        var traites = 0
        for (element in tries) {
            val text = element.data?.let { String(it) } ?: continue
            if (integrate(text, origin)) traites++
            // Whether it was kept or not, the item has been seen: delete it.
            client.deleteDataItems(element.uri)
                .addOnFailureListener { Log.w(TAG, "deletion failed: ${it.message}") }
        }
        return traites
    }

    /**
     * Integrates an item if it is more recent than the last one processed.
     *
     * The Data Layer keeps only the last item per path: on startup, catch-up
     * may re-read a reading that was already processed. The sequence number and
     * the send timestamp prevent counting it twice.
     */
    private fun integrate(text: String, origin: String): Boolean {
        val reading = readingFromJson(text) ?: run {
            Log.w(TAG, "unreadable item (${text.length} chars)")
            return false
        }
        val envoiMs = try {
            org.json.JSONObject(text).optLong("t", 0L)
        } catch (e: Exception) {
            0L
        }
        if (envoiMs in 1..derniereMesureMs) {
            Log.d(TAG, "$origin: reading already processed (t=$envoiMs)")
            return false
        }
        derniereMesureMs = envoiMs
        SharedState.onReading(reading, System.currentTimeMillis())
        Log.i(TAG, "$origin: heartRate=${reading.heartRate} act=%.2f -> %d %%"
            .format(reading.activity, SharedState.state?.percentage ?: 0))
        return true
    }

    private var derniereMesureMs = 0L

    /** Sends the state back to the watch, so it can show the same gauge. */
    private fun replyToWatch() {
        val e = SharedState.state ?: return
        val payload = etatVersJson(e).toByteArray()
        val messages = Wearable.getMessageClient(this)
        Wearable.getNodeClient(this).connectedNodes
            .addOnSuccessListener { nodes ->
                nodes.filter { it.isNearby }.forEach { node ->
                    messages.sendMessage(node.id, Protocol.STATE_PATH, payload)
                        .addOnFailureListener { err ->
                            Log.w(TAG, "sending state to the watch: ${err.message}")
                        }
                }
            }
            .addOnFailureListener { Log.w(TAG, "watches unreachable: ${it.message}") }
    }

    private fun startForeground() {
        val canal = "body_battery"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(canal) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        canal,
                        getString(R.string.channel_name),
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply { description = getString(R.string.channel_description) }
                )
            }
        }
        // The system may start the service to deliver a Wear message while the
        // app is in the background; Android then refuses promotion to a
        // foreground service. This is not fatal: the service stays alive long
        // enough to process the message.
        try {
            startForeground(NOTIFICATION_ID, construireNotification())
        } catch (e: Exception) {
            Log.w(TAG, "foreground service refused (${e.javaClass.simpleName}); " +
                "reception continues as long as the service is alive")
        }
    }

    private fun construireNotification(): Notification {
        val e = SharedState.state
        val text = if (e == null) {
            getString(R.string.waiting_for_watch)
        } else {
            getString(R.string.notification_text, e.percentage, descriptionCourte(e))
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, "body_battery")
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_battery)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    private fun descriptionCourte(e: com.bodybattery.core.BatteryState): String = when {
        !e.dataReceived -> getString(R.string.mode_stale)
        e.phase == com.bodybattery.core.Phase.ASLEEP -> getString(R.string.mode_sleeping)
        e.trendPerMin >= 0 -> getString(R.string.mode_charging)
        else -> getString(R.string.mode_draining)
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, construireNotification())
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        removeListeners()
        advertiser?.stop()
        bluetooth?.stop()
        server?.stop()
        addressPublishingJob?.cancel()
        loop?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "BatteryService"
        const val NOTIFICATION_ID = 42

        /** Must match `PHONE_CAPABILITY` in the watch module. */
        const val PHONE_CAPABILITY = "body_battery_phone"
    }
}