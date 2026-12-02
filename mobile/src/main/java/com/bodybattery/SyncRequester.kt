package com.bodybattery

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.bodybattery.core.Protocol
import com.bodybattery.core.SyncAck
import com.bodybattery.core.syncAckFromJson
import com.bodybattery.core.syncRequestToJson
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID

/**
 * Asks the watch for an immediate sync.
 *
 * The main channel is opened by the **watch**, which is what lets it send a
 * reading whenever it decides. A phone-side request therefore needs its own
 * direction: the watch listens on a second service UUID, and this connects to
 * it, sends one line and reads the answer.
 *
 * Every Bluetooth call is bounded: `connect()` has no timeout, so it runs on a
 * worker thread and is abandoned after [CONNECT_TIMEOUT_MS]; the read is covered
 * by a watchdog that closes the socket. A watch that is out of range must never
 * hang the caller.
 */
object SyncRequester {

    data class Result(val accepted: Boolean, val ack: SyncAck?, val detail: String)

    @SuppressLint("MissingPermission")
    fun request(context: Context, replyTimeoutMs: Long = 30_000L): Result {
        // The first attempt can lose a race with the watch registering its
        // service (or waking its Bluetooth): a couple of retries turn a "watch
        // unreachable" into a sync, without polling anything.
        var last: Result? = null
        repeat(ATTEMPTS) { attempt ->
            last = attempt(context, replyTimeoutMs)
            if (last!!.accepted) return last!!
            if (attempt < ATTEMPTS - 1) {
                try {
                    Thread.sleep(RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    return last!!
                }
            }
        }
        return last!!
    }

    @SuppressLint("MissingPermission")
    private fun attempt(context: Context, replyTimeoutMs: Long): Result {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: return Result(false, null, "no Bluetooth")
        if (!adapter.isEnabled) return Result(false, null, "Bluetooth is off")

        val address = Pairing(context).watchAddress
            ?: return Result(false, null, "no watch remembered yet")
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: Exception) {
            return Result(false, null, "watch not found")
        }

        val uuid = UUID.fromString(Protocol.SYNC_UUID)
        var socket: BluetoothSocket? = null
        try {
            try {
                adapter.cancelDiscovery()
            } catch (_: Exception) {
            }
            val created = device.createRfcommSocketToServiceRecord(uuid)
            socket = created

            val connector = Thread {
                try {
                    created.connect()
                } catch (e: Exception) {
                    Log.w(TAG, "connect failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            }.apply {
                isDaemon = true
                start()
            }
            connector.join(CONNECT_TIMEOUT_MS)
            if (connector.isAlive || !created.isConnected) {
                Log.i(TAG, "sync request: no answer from the watch")
                return Result(false, null, "watch unreachable")
            }

            val writer = OutputStreamWriter(created.outputStream)
            writer.write(syncRequestToJson() + "\n")
            writer.flush()

            val watchdog = Thread {
                try {
                    Thread.sleep(replyTimeoutMs)
                    created.close()
                } catch (_: InterruptedException) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            val line = try {
                BufferedReader(InputStreamReader(created.inputStream)).readLine()
            } finally {
                watchdog.interrupt()
            }
            val ack = line?.let { syncAckFromJson(it) }
                ?: return Result(false, null, "unreadable answer")
            return Result(ack.accepted, ack, if (ack.accepted) "accepted" else (ack.reason ?: "refused"))
        } catch (e: Exception) {
            Log.w(TAG, "sync request failed: ${e.message}")
            return Result(false, null, e.message ?: e.javaClass.simpleName)
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private const val TAG = "SyncRequester"

    /** How long one connection attempt may take. */
    private const val CONNECT_TIMEOUT_MS = 8_000L

    /** Connection attempts per request: the first one can lose a race at start-up. */
    private const val ATTEMPTS = 3

    /** Gap between two attempts. */
    private const val RETRY_DELAY_MS = 1_500L
}