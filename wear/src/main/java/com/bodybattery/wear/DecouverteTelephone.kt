package com.bodybattery.wear

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.bodybattery.core.AdresseTelephone
import com.bodybattery.core.Protocole

/**
 * Découvre le téléphone sur le réseau local (DNS-SD).
 *
 * Remplace l'ancienne adresse codée en dur : la montre cherche le service
 * `_bodybattery._tcp`, le résout, et obtient l'hôte et le port du serveur. Si le
 * téléphone change d'adresse ou si l'utilisateur change de réseau, la découverte
 * retrouve la nouvelle adresse sans intervention.
 *
 * La découverte est relancée périodiquement : un simple renouvellement de bail
 * DHCP par le téléphone suffit à invalider l'adresse précédente.
 */
class DecouverteTelephone(
    private val context: Context,
    private val onTrouve: (AdresseTelephone) -> Unit,
) {

    private var gestionnaire: NsdManager? = null
    private var ecouteur: NsdManager.DiscoveryListener? = null
    private var enCours = false

    fun demarrer() {
        if (enCours) return
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "recherche du téléphone lancée")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceType.startsWith(Protocole.TYPE_SERVICE_NSD)) return
                resoudre(nsd, info)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                Log.i(TAG, "téléphone disparu : ${info.serviceName}")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "recherche arrêtée")
            }

            override fun onStartDiscoveryFailed(serviceType: String, code: Int) {
                Log.w(TAG, "recherche impossible (code $code)")
                enCours = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, code: Int) {
                Log.w(TAG, "arrêt impossible (code $code)")
                enCours = false
            }
        }
        try {
            @Suppress("DEPRECATION")
            nsd.discoverServices(Protocole.TYPE_SERVICE_NSD, NsdManager.PROTOCOL_DNS_SD, listener)
            gestionnaire = nsd
            ecouteur = listener
            enCours = true
        } catch (e: Exception) {
            Log.w(TAG, "découverte impossible : ${e.message}")
        }
    }

    private fun resoudre(nsd: NsdManager, info: NsdServiceInfo) {
        @Suppress("DEPRECATION")
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, code: Int) {
                Log.w(TAG, "résolution échouée (code $code)")
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val hote = serviceInfo.host?.hostAddress ?: return
                val port = serviceInfo.port
                if (port <= 0) return
                Log.i(TAG, "téléphone trouvé : $hote:$port")
                onTrouve(AdresseTelephone(hote, port))
            }
        })
    }

    fun arreter() {
        val nsd = gestionnaire
        val listener = ecouteur
        if (nsd != null && listener != null) {
            try {
                nsd.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }
        gestionnaire = null
        ecouteur = null
        enCours = false
    }

    private companion object {
        const val TAG = "DecouverteTelephone"
    }
}