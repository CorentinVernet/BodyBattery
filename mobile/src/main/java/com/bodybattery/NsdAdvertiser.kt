package com.bodybattery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.bodybattery.core.Protocol

/**
 * Advertises the measurement server on the local network (DNS-SD).
 *
 * This is what replaces the IP address: the watch discovers the phone by its
 * service type, so nobody has to type anything in. The advertised name is
 * unique (suffixed with the port) so two phones on the same network do not step
 * on each other.
 */
class NsdAdvertiser(private val context: Context) {

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var advertisedPort = 0

    /** Registers the service. No effect if the port is already advertised. */
    fun start(port: Int) {
        if (registrationListener != null && advertisedPort == port) return
        stop()

        val service = NsdServiceInfo().apply {
            serviceName = "${Protocol.NOM_SERVICE_NSD}-$port"
            serviceType = Protocol.TYPE_SERVICE_NSD
            setPort(port)
        }
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "service advertised: ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "advertisement refused (code $code)")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "service removed")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "removal refused (code $code)")
            }
        }
        try {
            @Suppress("DEPRECATION")
            nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = nsd
            registrationListener = listener
            advertisedPort = port
        } catch (e: Exception) {
            Log.w(TAG, "advertisement failed: ${e.message}")
        }
    }

    fun stop() {
        val nsd = nsdManager
        val listener = registrationListener
        if (nsd != null && listener != null) {
            try {
                nsd.unregisterService(listener)
            } catch (_: Exception) {
            }
        }
        nsdManager = null
        registrationListener = null
        advertisedPort = 0
    }

    private companion object {
        const val TAG = "NsdAdvertiser"
    }
}