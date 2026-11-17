package com.bodybattery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.bodybattery.core.Protocole

/**
 * Annonce le serveur de mesures sur le réseau local (DNS-SD).
 *
 * C'est ce qui remplace l'adresse IP : la montre découvre le téléphone par le
 * type de service, donc personne n'a besoin de saisir quoi que ce soit. Le nom
 * annoncé est unique (suffixé par le port) pour que deux téléphones sur le même
 * réseau ne se marchent pas dessus.
 */
class AnnonceNsd(private val context: Context) {

    private var gestionnaire: NsdManager? = null
    private var ecouteur: NsdManager.RegistrationListener? = null
    private var portAnnonce = 0

    /** Enregistre le service. Sans effet si le port est déjà annoncé. */
    fun demarrer(port: Int) {
        if (ecouteur != null && portAnnonce == port) return
        arreter()

        val service = NsdServiceInfo().apply {
            serviceName = "${Protocole.NOM_SERVICE_NSD}-$port"
            serviceType = Protocole.TYPE_SERVICE_NSD
            setPort(port)
        }
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "service annoncé : ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "annonce refusée (code $code)")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "service retiré")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "retrait refusé (code $code)")
            }
        }
        try {
            @Suppress("DEPRECATION")
            nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
            gestionnaire = nsd
            ecouteur = listener
            portAnnonce = port
        } catch (e: Exception) {
            Log.w(TAG, "annonce impossible : ${e.message}")
        }
    }

    fun arreter() {
        val nsd = gestionnaire
        val listener = ecouteur
        if (nsd != null && listener != null) {
            try {
                nsd.unregisterService(listener)
            } catch (_: Exception) {
            }
        }
        gestionnaire = null
        ecouteur = null
        portAnnonce = 0
    }

    private companion object {
        const val TAG = "AnnonceNsd"
    }
}