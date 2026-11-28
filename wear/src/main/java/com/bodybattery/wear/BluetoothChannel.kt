package com.bodybattery.wear

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.bodybattery.core.Protocol
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID

/**
 * Bluetooth channel to the phone, independent of Play Services.
 *
 * A Wear OS watch is paired with its phone at the system level, so a plain
 * RFCOMM socket works even when the Data Layer does not deliver — and, unlike
 * the local HTTP server, it works when the phone is on mobile data and the
 * watch is not on Wi-Fi.
 *
 * The socket is kept open between sends: Bluetooth is already up for the Wear
 * connection, so writing a line costs almost nothing, while reconnecting on
 * every send would page the phone each time.
 *
 * ## Why the reconnection is bounded and spaced out
 *
 * `BluetoothSocket.connect()` is blocking and has **no timeout**. When the
 * phone is asleep, out of range or its service is dead, that call pages the
 * controller for tens of seconds, and doing it on every send is what emptied a
 * fully charged watch overnight after the phone had been unreachable for a day.
 * A connection attempt is therefore bounded, and a failed link backs off
 * exponentially up to [MAX_BACKOFF_MS]. Readings are never lost: they stay on
 * disk meanwhile.
 */
class BluetoothChannel(private val context: Context, private val pairing: WatchPairing) {

    private val uuid: UUID = UUID.fromString(Protocol.BLUETOOTH_UUID)

    private var socket: BluetoothSocket? = null
    private var reader: BufferedReader? = null
    private var writer: OutputStreamWriter? = null

    /** Device that accepted the last connection: tried first next time. */
    private var lastGoodAddress: String? = null

    /** Consecutive failures, used to space the reconnections out. */
    private var failures = 0

    /** Earliest moment of the next connection attempt (epoch ms). */
    @Volatile private var nextAttemptAtMs = 0L

    /** True when a socket is currently open. */
    val connected: Boolean
        get() = socket?.isConnected == true

    /** Address of the phone currently connected, or null. Never logged. */
    val remoteAddress: String?
        get() = try {
            socket?.remoteDevice?.address
        } catch (_: Exception) {
            null
        }

    /** Short state for the watch screen, when the link is in trouble. */
    fun status(): String {
        if (connected) return "Bluetooth connected"
        val leftS = (nextAttemptAtMs - System.currentTimeMillis()) / 1000
        return if (leftS > 0) "Bluetooth retry in ${leftS}s" else "Bluetooth offline"
    }

    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    /**
     * Sends one reading and returns the phone's state.
     *
     * Returns null when Bluetooth is unavailable or the link could not be
     * established; the caller then keeps the reading for later.
     */
    @SuppressLint("MissingPermission")
    fun send(payload: String): String? {
        return try {
            if (!ensureConnected()) return null
            val out = writer ?: return null
            out.write(payload + "\n")
            out.flush()

            // A Bluetooth socket has no read timeout, and a silent phone would
            // block this thread forever. A watchdog closes the socket, which is
            // what unblocks the read.
            val watchdog = Thread {
                try {
                    Thread.sleep(REPLY_TIMEOUT_MS)
                    close()
                } catch (_: InterruptedException) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            val answer = try {
                reader?.readLine()
            } finally {
                watchdog.interrupt()
            }

            if (answer.isNullOrBlank()) {
                close()
                noteFailure()
                null
            } else {
                noteSuccess()
                answer
            }
        } catch (e: Exception) {
            Log.w(TAG, "Bluetooth send failed: ${e.message}")
            close()
            noteFailure()
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureConnected(): Boolean {
        if (connected) return true
        close()

        if (System.currentTimeMillis() < nextAttemptAtMs) return false

        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            noteFailure()
            return false
        }

        for (device in orderedCandidates(bt)) {
            if (tryConnect(device, bt)) {
                lastGoodAddress = device.address
                noteSuccess()
                Log.i(TAG, "connected over Bluetooth")
                return true
            }
        }
        noteFailure()
        return false
    }

    /** The phone that last worked first, then every other paired device. */
    @SuppressLint("MissingPermission")
    private fun orderedCandidates(bt: BluetoothAdapter): List<BluetoothDevice> {
        val bonded = try {
            bt.bondedDevices
        } catch (e: Exception) {
            Log.w(TAG, "bonded devices unavailable: ${e.message}")
            null
        } ?: return emptyList()

        val list = bonded.toList()
        val pinned = pairing.phoneAddress
        if (pinned != null) {
            // Once a phone is known, only it is contacted: never fall back to
            // another paired device.
            return list.filter { it.address == pinned }
        }
        val good = list.firstOrNull { it.address == lastGoodAddress } ?: return list
        return listOf(good) + list.filter { it != good }
    }

    /**
     * One bounded connection attempt.
     *
     * `connect()` runs on a worker thread so that a dead phone cannot block the
     * collection thread beyond [CONNECT_TIMEOUT_MS]; closing the socket is what
     * aborts the blocking call.
     */
    @SuppressLint("MissingPermission")
    private fun tryConnect(device: BluetoothDevice, bt: BluetoothAdapter): Boolean {
        var candidate: BluetoothSocket? = null
        return try {
            bt.cancelDiscovery()
            val created = device.createRfcommSocketToServiceRecord(uuid)
            candidate = created

            val worker = Thread {
                try {
                    created.connect()
                } catch (_: Exception) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            worker.join(CONNECT_TIMEOUT_MS)

            if (worker.isAlive) {
                Log.i(TAG, "connect timed out, giving up")
                try {
                    created.close()
                } catch (_: Exception) {
                }
                return false
            }
            if (!created.isConnected) return false

            socket = created
            reader = BufferedReader(InputStreamReader(created.inputStream))
            writer = OutputStreamWriter(created.outputStream)
            true
        } catch (e: Exception) {
            Log.d(TAG, "no Bluetooth channel: ${e.message}")
            try {
                candidate?.close()
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun noteSuccess() {
        failures = 0
        nextAttemptAtMs = 0L
    }

    private fun noteFailure() {
        failures = (failures + 1).coerceAtMost(MAX_BACKOFF_STEPS + 1)
        val delay = backoffMs()
        nextAttemptAtMs = System.currentTimeMillis() + delay
        Log.i(TAG, "link down (failure $failures), next attempt in ${delay / 1000} s")
    }

    /** 30 s, 1 min, 2 min … capped: a dead phone must not page all night. */
    private fun backoffMs(): Long {
        val step = (failures - 1).coerceIn(0, MAX_BACKOFF_STEPS)
        return (BASE_BACKOFF_MS shl step).coerceAtMost(MAX_BACKOFF_MS)
    }

    fun close() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        reader = null
        writer = null
    }

    private companion object {
        const val TAG = "BluetoothChannel"

        /** How long to wait for the phone's answer before giving up. */
        const val REPLY_TIMEOUT_MS = 15_000L

        /** How long one RFCOMM connection attempt may take. */
        const val CONNECT_TIMEOUT_MS = 8_000L

        /** First retry delay after a failure. */
        const val BASE_BACKOFF_MS = 30_000L

        /** Longest retry delay: reconnecting more often only burns the battery. */
        const val MAX_BACKOFF_MS = 10 * 60_000L

        /** Number of doublings before the cap is reached. */
        const val MAX_BACKOFF_STEPS = 5
    }
}
