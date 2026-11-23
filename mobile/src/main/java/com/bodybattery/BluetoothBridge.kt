package com.bodybattery

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.bodybattery.core.Protocol
import com.bodybattery.core.Reading
import com.bodybattery.core.readingFromJson
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID

/**
 * Bluetooth channel with the watch, independent of Play Services.
 *
 * The Data Layer is the usual way to talk to a Wear OS watch, but on some device
 * pairs it simply does not deliver. Both devices are nevertheless paired at the
 * system level, so a plain RFCOMM socket between them works — and unlike the
 * local HTTP server, it keeps working when the phone is on mobile data and the
 * watch is not on Wi-Fi.
 *
 * Protocol: one JSON reading per line from the watch, one JSON state per line
 * back. The socket stays open between exchanges, which costs almost nothing
 * because Bluetooth is already up for the Wear connection.
 */
class BluetoothBridge(
    private val context: Context,
    private val onReading: (Reading) -> Unit,
    private val stateJson: () -> String,
) {

    private val uuid: UUID = UUID.fromString(Protocol.BLUETOOTH_UUID)

    @Volatile private var running = false
    private var thread: Thread? = null
    private var serverSocket: BluetoothServerSocket? = null

    /** True once the watch has been seen on this channel. */
    @Volatile var connected = false
        private set

    /** Readings received on this channel, for diagnostics. */
    @Volatile var readingCount = 0
        private set

    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun start() {
        if (running) return
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            Log.i(TAG, "Bluetooth unavailable, channel disabled")
            return
        }
        running = true
        thread = Thread { acceptLoop() }.also {
            it.name = "bluetooth-bridge"
            it.isDaemon = true
            it.start()
        }
        Log.i(TAG, "Bluetooth channel listening")
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        connected = false
        Log.i(TAG, "Bluetooth channel stopped")
    }

    @SuppressLint("MissingPermission")
    private fun acceptLoop() {
        while (running) {
            try {
                val bt = adapter ?: return
                // One listening socket for the whole lifetime of the service.
                val server = serverSocket ?: bt.listenUsingRfcommWithServiceRecord(
                    Protocol.BLUETOOTH_SERVICE_NAME,
                    uuid,
                ).also { serverSocket = it }

                val socket = server.accept()
                connected = true
                Log.i(TAG, "watch connected over Bluetooth")
                Journal.log(
                    context.getString(R.string.journal_watch_connected),
                    "RFCOMM session opened",
                )
                serve(socket)
            } catch (e: Exception) {
                if (!running) return
                Log.w(TAG, "Bluetooth accept failed: ${e.message}")
                Journal.log(
                    context.getString(R.string.journal_error, e.message ?: "accept"),
                    "accept failed: ${e.javaClass.simpleName}: ${e.message}",
                )
                // The listening socket is probably unusable: drop it so the next
                // pass recreates one.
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
            } finally {
                connected = false
            }
        }
    }

    /** Reads readings until the watch closes the connection. */
    private fun serve(socket: BluetoothSocket) {
        try {
            val reader = BufferedReader(InputStreamReader(socket.inputStream))
            val writer = OutputStreamWriter(socket.outputStream)
            while (running) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                if (line == Protocol.END_OF_BATCH) {
                    writer.write(stateJson() + "\n")
                    writer.flush()
                    continue
                }
                val reading = readingFromJson(line)
                if (reading == null) {
                    Log.w(TAG, "unreadable Bluetooth payload")
                    writer.write("""{"error":"unreadable"}""" + "\n")
                    writer.flush()
                    continue
                }
                onReading(reading)
                readingCount++
                if (readingCount % 10 == 1) {
                    Log.i(TAG, "reading # received over Bluetooth")
                }
                // Each reading is acknowledged with the current state, the same
                // contract as the HTTP channel.
                writer.write(stateJson() + "\n")
                writer.flush()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Bluetooth session ended: ${e.message}")
        } finally {
            // Only the client socket is closed here. The listening socket must
            // stay open: closing it after every session made the watch's next
            // connection fail with "socket might closed or timeout", which is
            // exactly why the phone looked dead for a whole night.
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private companion object {
        const val TAG = "BluetoothBridge"
    }
}