package com.bodybattery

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
import com.bodybattery.core.Reading
import com.bodybattery.core.SleepReport
import java.io.BufferedInputStream
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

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
 * back. The socket is kept open between exchanges, which costs almost nothing
 * because Bluetooth is already up for the Wear connection.
 *
 * The session is defensive: only a bonded peer is accepted, a line is bounded
 * before it is buffered, parsing is guarded against the two `Error`s a hostile
 * payload can raise, and a silent session is closed after [IDLE_TIMEOUT_MS].
 */
class BluetoothBridge(
    private val context: Context,
    private val pairing: Pairing,
    private val onReading: (Reading) -> Unit,
    private val onSleep: (SleepReport) -> Unit,
    private val stateJson: () -> String,
    /**
     * Called when the watch says its batch is complete, before the answer is
     * written: the reply then carries the state **after** the whole batch.
     */
    private val onBatchEnd: () -> Unit = {},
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

    /** Socket of the session currently being served, if any. */
    @Volatile private var sessionSocket: BluetoothSocket? = null

    /** Thread serving [sessionSocket]; a new session replaces it. */
    private var sessionThread: Thread? = null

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
        closeQuietly(sessionSocket)
        sessionSocket = null
        sessionThread?.interrupt()
        sessionThread = null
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
                if (!isBonded(socket)) {
                    // The service UUID is public: a paired device other than the
                    // watch could otherwise inject readings.
                    Log.w(TAG, "refused a session from a device that is not bonded")
                    Journal.log(
                        context.getString(R.string.journal_error, "not bonded"),
                        "RFCOMM session refused: the peer is not bonded",
                    )
                    closeQuietly(socket)
                    continue
                }
                val pinned = pairing.watchAddress
                val candidate = try {
                    socket.remoteDevice?.address
                } catch (_: Exception) {
                    null
                }
                if (pinned != null && candidate != pinned) {
                    Log.w(TAG, "refused a session from another bonded device")
                    Journal.log(
                        context.getString(R.string.journal_other_device),
                        "RFCOMM session refused: not the paired watch",
                    )
                    closeQuietly(socket)
                    continue
                }
                startSession(socket)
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
            }
        }
    }

    /**
     * Serves [socket] on its own thread, replacing any session already open.
     *
     * The accept loop must never block on a session: while it did, a second
     * connection could not be accepted and a silent peer held the channel for
     * ever. Closing the previous socket is what ends its blocked read.
     */
    private fun startSession(socket: BluetoothSocket) {
        val previous = sessionSocket
        sessionSocket = socket
        connected = true
        Log.i(TAG, "watch connected over Bluetooth")
        Journal.log(
            context.getString(R.string.journal_watch_connected),
            "RFCOMM session opened",
        )
        closeQuietly(previous)
        sessionThread = Thread { serve(socket) }.apply {
            name = "bluetooth-session"
            isDaemon = true
            start()
        }
    }

    /**
     * True only for a device that is bonded with this phone.
     *
     * A secure RFCOMM channel is encrypted, but it does not check *which* paired
     * device is on the other end. The watch is always bonded, so anything else
     * is refused before a single line is read. The address is never logged.
     */
    @SuppressLint("MissingPermission")
    private fun isBonded(socket: BluetoothSocket): Boolean = try {
        socket.remoteDevice?.bondState == BluetoothDevice.BOND_BONDED
    } catch (_: SecurityException) {
        false
    } catch (_: Exception) {
        false
    }

    /** Reads readings until the watch closes the connection or goes silent. */
    private fun serve(socket: BluetoothSocket) {
        val lastLineAt = AtomicLong(System.currentTimeMillis())
        val watchdog = idleWatchdog(socket, lastLineAt)
        try {
            val input = BufferedInputStream(socket.inputStream)
            val writer = OutputStreamWriter(socket.outputStream)
            while (running) {
                val line = try {
                    BluetoothLine.readBoundedLine(input)
                } catch (e: LineTooLongException) {
                    Log.w(TAG, "line longer than ${e.limit} bytes, closing the session")
                    Journal.log(
                        context.getString(R.string.journal_error, "line too long"),
                        "RFCOMM line longer than ${e.limit} bytes, session closed",
                    )
                    return
                } ?: break
                lastLineAt.set(System.currentTimeMillis())
                if (line.isBlank()) continue
                if (line == Protocol.END_OF_BATCH) {
                    // Apply what was buffered before answering, so the watch
                    // receives the level of the batch it just sent.
                    onBatchEnd()
                    writer.write(stateJson() + "\n")
                    writer.flush()
                    continue
                }
                when (val message = BluetoothLine.parseMessage(line)) {
                    is BluetoothLine.WireMessage.Measurement -> {
                        val reading = message.reading
                        onReading(reading)
                        // The first valid reading binds this phone to this watch.
                        if (pairing.watchAddress == null) {
                            val address = try {
                                socket.remoteDevice?.address
                            } catch (_: Exception) {
                                null
                            }
                            if (address != null) pairing.watchAddress = address
                        }
                        readingCount++
                        if (readingCount % 10 == 1) {
                            Log.i(TAG, "reading # received over Bluetooth")
                        }
                    }
                    is BluetoothLine.WireMessage.Night -> {
                        // The watch detected the night; the phone only applies it.
                        onSleep(message.report)
                        Log.i(TAG, "night report received")
                    }
                    null -> {
                        Log.w(TAG, "unreadable Bluetooth payload")
                        writer.write("""{"error":"unreadable"}""" + "\n")
                        writer.flush()
                        continue
                    }
                }
                // Each message is acknowledged with the current state.
                writer.write(stateJson() + "\n")
                writer.flush()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Bluetooth session ended: ${e.message}")
        } finally {
            watchdog.interrupt()
            // Only the client socket is closed here. The listening socket must
            // stay open: closing it after every session made the watch's next
            // connection fail with "socket might closed or timeout", which is
            // exactly why the phone looked dead for a whole night.
            closeQuietly(socket)
            // A newer session may already have replaced this one: only the
            // current session is allowed to clear the shared state.
            if (sessionSocket === socket) {
                sessionSocket = null
                connected = false
            }
        }
    }

    /**
     * Closes a session that has gone silent.
     *
     * A Bluetooth socket has no read timeout: without this, a peer that keeps
     * the socket open but sends nothing blocks the accept loop for ever, and
     * the real watch can never reconnect. Closing the socket unblocks the read,
     * which lets [acceptLoop] take the next connection.
     */
    private fun idleWatchdog(socket: BluetoothSocket, lastLineAt: AtomicLong): Thread =
        Thread {
            try {
                while (running) {
                    Thread.sleep(WATCHDOG_TICK_MS)
                    if (System.currentTimeMillis() - lastLineAt.get() > IDLE_TIMEOUT_MS) {
                        Log.i(TAG, "closing an idle session")
                        closeQuietly(socket)
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {
                // The session ended on its own: nothing to close.
            }
        }.apply {
            name = "bluetooth-idle-watchdog"
            isDaemon = true
            start()
        }

    private fun closeQuietly(socket: BluetoothSocket?) {
        if (socket == null) return
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val TAG = "BluetoothBridge"

        /** How often the idle watchdog inspects the session. */
        const val WATCHDOG_TICK_MS = 60_000L

        /** A session without a complete line for this long is closed. */
        const val IDLE_TIMEOUT_MS = 90 * 60_000L
    }
}