package com.bodybattery

import android.util.Log
import com.bodybattery.core.Reading
import com.bodybattery.core.readingFromJson
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Small local HTTP server that receives readings from the watch.
 *
 * Why this channel exists: the Wear OS Data Layer would not deliver data from
 * watch to phone on this pair of devices, even though the opposite direction
 * worked. Rather than depending on a mechanism that will not let itself be
 * diagnosed, we open a direct channel on the local network: the watch posts its
 * readings over HTTP, and the phone replies with the current state.
 *
 * The server listens on all interfaces, on a fixed port. It accepts only POST
 * requests to `/reading` and never returns anything other than the gauge state.
 *
 * The starting port is a preference, not a constraint: if another application
 * is holding it, the following ones are tried. The port actually selected is
 * advertised over DNS-SD, so the watch discovers it without knowing anything.
 */
class MeasurementServer(
    private val port: Int = PORT,
    private val onReading: (Reading) -> Unit,
    private val etatCourant: () -> String,
) {

    private var server: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val executor = Executors.newFixedThreadPool(2)

    /** Port actually open. 0 as long as the server is not listening. */
    @Volatile
    var portEffectif: Int = 0
        private set

    /** Local IPv4 address, the one the watch must target. */
    fun localAddress(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }
                ?.hostAddress
        } catch (e: Exception) {
            Log.w(TAG, "local address not found: ${e.message}")
            null
        }
    }

    /**
     * Opens the port **then** starts the accept loop.
     *
     * Opening is synchronous: the caller knows [portEffectif] as soon as it
     * returns, which makes it possible to advertise the right port over DNS-SD
     * without waiting.
     */
    fun start() {
        if (!running.compareAndSet(false, true)) return

        val s = ouvrirPort()
        if (s == null) {
            Log.e(TAG, "no port available between $port and ${port + ESSAIS_PORTS - 1}")
            running.set(false)
            return
        }
        server = s
        portEffectif = s.localPort
        Log.i(TAG, "server listening on ${localAddress()}:${s.localPort}")

        thread(name = "server-readings", isDaemon = true) {
            while (running.get() && !s.isClosed) {
                val client = try {
                    s.accept()
                } catch (e: Exception) {
                    if (running.get()) Log.w(TAG, "accept interrupted: ${e.message}")
                    break
                }
                executor.execute { traiter(client) }
            }
        }
    }

    fun stop() {
        running.set(false)
        try {
            server?.close()
        } catch (_: Exception) {
        }
        portEffectif = 0
        executor.shutdownNow()
        Log.i(TAG, "server stopped")
    }

    /**
     * Opens the first free port starting from [port].
     *
     * Port 8080 is in high demand: another program may be holding it. So the
     * next ones are tried rather than failing, and the port selected goes out
     * in the DNS-SD advertisement.
     */
    private fun ouvrirPort(): ServerSocket? {
        for (essai in 0 until ESSAIS_PORTS) {
            val candidat = port + essai
            try {
                return ServerSocket(candidat)
            } catch (e: Exception) {
                Log.w(TAG, "port $candidat unavailable: ${e.message}")
            }
        }
        return null
    }

    /** Handles a request: request line, headers, then JSON body. */
    private fun traiter(client: Socket) {
        try {
            client.soTimeout = 10_000
            val entree = BufferedReader(InputStreamReader(client.getInputStream()))
            val line = entree.readLine() ?: return
            val parties = line.split(" ")
            val method = parties.getOrNull(0) ?: ""
            val path = parties.getOrNull(1) ?: ""

            // Read the headers to learn the body length.
            var longueur = 0
            while (true) {
                val h = entree.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Content-Length:", ignoreCase = true)) {
                    longueur = h.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            val body = if (longueur > 0) {
                val tampon = CharArray(longueur)
                var lus = 0
                while (lus < longueur) {
                    val n = entree.read(tampon, lus, longueur - lus)
                    if (n < 0) break
                    lus += n
                }
                String(tampon, 0, lus)
            } else ""

            val reponse = when {
                method == "GET" && path == "/state" -> etatCourant()
                method == "POST" && path.startsWith("/reading") -> {
                    val reading = readingFromJson(body)
                    if (reading != null) {
                        onReading(reading)
                        Log.i(TAG, "reading received live: heartRate=${reading.heartRate} act=%.2f"
                            .format(reading.activity))
                        etatCourant()
                    } else {
                        Log.w(TAG, "unreadable body (${body.length} chars)")
                        """{"error":"unreadable body"}"""
                    }
                }
                else -> """{"error":"unknown path"}"""
            }
            respond(client, if (path == "/state" || method == "POST") 200 else 404, reponse)
        } catch (e: Exception) {
            Log.w(TAG, "request failed: ${e.message}")
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun respond(client: Socket, code: Int, body: String) {
        val octets = body.toByteArray()
        val sortie = BufferedOutputStream(client.getOutputStream())
        val entetes = buildString {
            append("HTTP/1.1 $code OK\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ${octets.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        sortie.write(entetes.toByteArray())
        sortie.write(octets)
        sortie.flush()
    }

    companion object {
        private const val TAG = "MeasurementServer"

        /** Preferred port. The watch does not need to know it: it is advertised. */
        const val PORT = 8080

        /** Number of ports tried from [PORT] before giving up. */
        const val ESSAIS_PORTS = 10
    }
}