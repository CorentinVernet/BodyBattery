package com.bodybattery.wear

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.bodybattery.core.BluetoothLine
import com.bodybattery.core.LineTooLongException
import com.bodybattery.core.Protocol
import com.bodybattery.core.SyncAck
import com.bodybattery.core.syncAckToJson
import java.io.BufferedInputStream
import java.io.OutputStreamWriter
import java.util.UUID

/**
 * Lets the phone ask the watch for a sync, without the watch polling anything.
 *
 * The main channel is opened **by the watch**: it is what lets it send a reading
 * whenever it decides. A phone-triggered sync goes the other way, so the watch
 * listens here on a second service UUID. A listening RFCOMM socket is passive —
 * it wakes nothing until the phone connects — which is why it is acceptable on a
 * device whose battery is the constraint.
 *
 * The session is defensive, like the phone's bridge: only a bonded peer is
 * accepted, the pinned phone is checked when one is known, one bounded line is
 * read, and the answer is a single line.
 */
class SyncServer(
    private val context: Context,
    private val pairing: WatchPairing,
    /** Called when the phone asks for a sync. Runs on the server thread. */
    private val onRequest: (String) -> Unit,
    /** The answer sent back: queue size, interval, watch battery. */
    private val describe: () -> SyncAck,
) {

    private val uuid: UUID = UUID.fromString(Protocol.SYNC_UUID)

    @Volatile private var running = false
    private var thread: Thread? = null
    private var serverSocket: BluetoothServerSocket? = null

    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun start() {
        if (running) return
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            Log.i(TAG, "Bluetooth unavailable, sync server disabled")
            return
        }
        running = true
        thread = Thread { acceptLoop() }.also {
            it.name = "sync-server"
            it.isDaemon = true
            it.start()
        }
        Log.i(TAG, "sync server listening")
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        Log.i(TAG, "sync server stopped")
    }

    @SuppressLint("MissingPermission")
    private fun acceptLoop() {
        while (running) {
            try {
                val bt = adapter ?: run {
                    Log.w(TAG, "no Bluetooth adapter")
                    return
                }
                val server = serverSocket ?: bt.listenUsingRfcommWithServiceRecord(
                    Protocol.SYNC_SERVICE_NAME,
                    uuid,
                ).also { serverSocket = it }
                Log.i(TAG, "sync service registered, waiting for the phone")

                val socket = server.accept()
                try {
                    serve(socket)
                } finally {
                    closeQuietly(socket)
                }
            } catch (e: Exception) {
                if (!running) return
                Log.w(TAG, "sync accept failed: ${e.message}")
                try {
                    serverSocket?.close()
                } catch (_: Exception) {
                }
                serverSocket = null
                try {
                    Thread.sleep(5_000)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun serve(socket: BluetoothSocket) {
        // Only the paired phone may ask: the UUID is public.
        val peerOk = try {
            val bonded = socket.remoteDevice?.bondState == BluetoothDevice.BOND_BONDED
            val pinned = pairing.phoneAddress
            val same = pinned == null || socket.remoteDevice?.address == pinned
            bonded && same
        } catch (_: Exception) {
            false
        }
        if (!peerOk) {
            Log.w(TAG, "refused a sync request from an unexpected device")
            return
        }

        val line = try {
            BluetoothLine.readBoundedLine(BufferedInputStream(socket.inputStream))
        } catch (e: LineTooLongException) {
            Log.w(TAG, "sync request longer than ${e.limit} bytes")
            return
        } ?: return

        val wanted = try {
            org.json.JSONObject(line).optString(Protocol.KEY_TYPE) == Protocol.TYPE_SYNC
        } catch (_: Exception) {
            false
        }
        if (!wanted) {
            Log.w(TAG, "unexpected line on the sync channel")
            return
        }

        // The request is handled on the collection thread, which serialises it
        // with the timer and the queue: no two syncs can run at once.
        onRequest("phone")
        val ack = describe()
        try {
            val writer = OutputStreamWriter(socket.outputStream)
            writer.write(syncAckToJson(ack) + "\n")
            writer.flush()
        } catch (e: Exception) {
            Log.w(TAG, "could not answer the sync request: ${e.message}")
        }
        Log.i(TAG, "sync requested by the phone (${ack.queued} queued)")
    }

    private fun closeQuietly(socket: BluetoothSocket?) {
        if (socket == null) return
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val TAG = "SyncServer"
    }
}