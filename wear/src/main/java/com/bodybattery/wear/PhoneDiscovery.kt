package com.bodybattery.wear

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.bodybattery.core.PhoneAddress
import com.bodybattery.core.Protocol

/**
 * Discovers the phone on the local network (DNS-SD).
 *
 * Replaces the old hard-coded address: the watch looks for the
 * `_bodybattery._tcp` service, resolves it, and gets the server's host and
 * port. If the phone changes address or the user switches networks, discovery
 * finds the new address with no intervention.
 *
 * Discovery is restarted periodically: a mere DHCP lease renewal by the phone
 * is enough to invalidate the previous address.
 */
class PhoneDiscovery(
    private val context: Context,
    private val onFound: (PhoneAddress) -> Unit,
) {

    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var active = false

    fun start() {
        if (active) return
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "phone search started")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceType.startsWith(Protocol.TYPE_SERVICE_NSD)) return
                resolve(nsd, info)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                Log.i(TAG, "phone lost: ${info.serviceName}")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "search stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, code: Int) {
                Log.w(TAG, "search failed (code $code)")
                active = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, code: Int) {
                Log.w(TAG, "stop failed (code $code)")
                active = false
            }
        }
        try {
            @Suppress("DEPRECATION")
            nsd.discoverServices(Protocol.TYPE_SERVICE_NSD, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = nsd
            discoveryListener = listener
            active = true
        } catch (e: Exception) {
            Log.w(TAG, "discovery failed: ${e.message}")
        }
    }

    private fun resolve(nsd: NsdManager, info: NsdServiceInfo) {
        @Suppress("DEPRECATION")
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, code: Int) {
                Log.w(TAG, "resolution failed (code $code)")
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host?.hostAddress ?: return
                val port = serviceInfo.port
                if (port <= 0) return
                Log.i(TAG, "phone found: $host:$port")
                onFound(PhoneAddress(host, port))
            }
        })
    }

    fun stop() {
        val nsd = nsdManager
        val listener = discoveryListener
        if (nsd != null && listener != null) {
            try {
                nsd.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }
        nsdManager = null
        discoveryListener = null
        active = false
    }

    private companion object {
        const val TAG = "PhoneDiscovery"
    }
}