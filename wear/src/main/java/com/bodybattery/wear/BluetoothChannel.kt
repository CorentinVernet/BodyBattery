package com.bodybattery.wear

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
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
 * the local HTTP server, it works when the phone is on mobile data and the watch
 * is not on Wi-Fi.
 *
 * The socket is kept open between sends: Bluetooth is already up for the Wear
 * connection, so writing a line costs almost nothing, while reconnecting on
 * every send would page the phone each time.
 */
class BluetoothChannel(private val context: Context) {

    private val uuid: UUID = UUID.fromString(Protocol.BLUETOOTH_UUID)

    private var socket: BluetoothSocket? = null
    private var reader: BufferedReader? = null
    private var writer: OutputStreamWriter? = null

    /** True when a socket is currently open. */
    val connected: Boolean
        get() = socket?.isConnected == true

    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    /**
     * Sends one reading and returns the phone's state.
     *
     * Returns null when Bluetooth is unavailable or the link could not be
     * established; the caller then falls back to the other channels.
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
                null
            } else {
                answer
            }
        } catch (e: Exception) {
            Log.w(TAG, "Bluetooth send failed: ${e.message}")
            close()
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureConnected(): Boolean {
        if (connected) return true
        close()

        val bt = adapter
        if (bt == null || !bt.isEnabled) return false

        // The phone is one of the paired devices; on a watch it is normally the
        // only one, but we try them all rather than assume an order.
        val candidates = try {
            bt.bondedDevices
        } catch (e: Exception) {
            Log.w(TAG, "bonded devices unavailable: ${e.message}")
            null
        } ?: return false

        for (device in candidates) {
            try {
                bt.cancelDiscovery()
                val candidate = device.createRfcommSocketToServiceRecord(uuid)
                candidate.connect()
                socket = candidate
                reader = BufferedReader(InputStreamReader(candidate.inputStream))
                writer = OutputStreamWriter(candidate.outputStream)
                Log.i(TAG, "connected over Bluetooth to ${device.name ?: device.address}")
                return true
            } catch (e: Exception) {
                Log.d(TAG, "no Bluetooth channel on ${device.address}: ${e.message}")
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                socket = null
                reader = null
                writer = null
            }
        }
        return false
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
    }
}