package com.bodybattery

import android.util.Log
import com.bodybattery.core.Mesure
import com.bodybattery.core.mesureDepuisJson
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
 * Petit serveur HTTP local qui reçoit les mesures de la montre.
 *
 * Pourquoi ce canal existe : le Data Layer de Wear OS n'a pas voulu livrer les
 * données dans le sens montre → téléphone sur ce couple d'appareils, alors que
 * le sens inverse fonctionnait. Plutôt que de dépendre d'un mécanisme qui ne
 * se laisse pas diagnostiquer, on ouvre un canal direct sur le réseau local :
 * la montre poste ses mesures en HTTP, le téléphone répond avec l'état courant.
 *
 * Le serveur écoute sur toutes les interfaces, sur un port fixe. Il n'accepte
 * que des requêtes POST sur `/mesure` et ne renvoie jamais autre chose que
 * l'état de la jauge.
 *
 * Le port de départ est une préférence, pas une contrainte : si une autre
 * application l'occupe, on essaie les suivants. Le port réellement retenu est
 * annoncé en DNS-SD, donc la montre le découvre sans rien savoir.
 */
class ServeurMesures(
    private val port: Int = PORT,
    private val onMesure: (Mesure) -> Unit,
    private val etatCourant: () -> String,
) {

    private var serveur: ServerSocket? = null
    private val enMarche = AtomicBoolean(false)
    private val executeur = Executors.newFixedThreadPool(2)

    /** Port réellement ouvert. 0 tant que le serveur n'écoute pas. */
    @Volatile
    var portEffectif: Int = 0
        private set

    /** Adresse IPv4 locale, celle que la montre doit viser. */
    fun adresseLocale(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }
                ?.hostAddress
        } catch (e: Exception) {
            Log.w(TAG, "adresse locale introuvable : ${e.message}")
            null
        }
    }

    /**
     * Ouvre le port **puis** démarre la boucle d'acceptation.
     *
     * L'ouverture est synchrone : l'appelant connaît [portEffectif] dès le
     * retour, ce qui permet d'annoncer le bon port en DNS-SD sans attendre.
     */
    fun demarrer() {
        if (!enMarche.compareAndSet(false, true)) return

        val s = ouvrirPort()
        if (s == null) {
            Log.e(TAG, "aucun port disponible entre $port et ${port + ESSAIS_PORTS - 1}")
            enMarche.set(false)
            return
        }
        serveur = s
        portEffectif = s.localPort
        Log.i(TAG, "serveur à l'écoute sur ${adresseLocale()}:${s.localPort}")

        thread(name = "serveur-mesures", isDaemon = true) {
            while (enMarche.get() && !s.isClosed) {
                val client = try {
                    s.accept()
                } catch (e: Exception) {
                    if (enMarche.get()) Log.w(TAG, "accept interrompu : ${e.message}")
                    break
                }
                executeur.execute { traiter(client) }
            }
        }
    }

    fun arreter() {
        enMarche.set(false)
        try {
            serveur?.close()
        } catch (_: Exception) {
        }
        portEffectif = 0
        executeur.shutdownNow()
        Log.i(TAG, "serveur arrêté")
    }

    /**
     * Ouvre le premier port libre à partir de [port].
     *
     * Le port 8080 est très demandé : un autre logiciel peut l'occuper. On
     * essaie donc les suivants plutôt que d'échouer, et le port retenu part
     * dans l'annonce DNS-SD.
     */
    private fun ouvrirPort(): ServerSocket? {
        for (essai in 0 until ESSAIS_PORTS) {
            val candidat = port + essai
            try {
                return ServerSocket(candidat)
            } catch (e: Exception) {
                Log.w(TAG, "port $candidat indisponible : ${e.message}")
            }
        }
        return null
    }

    /** Traite une requête : ligne de commande, en-têtes, puis corps JSON. */
    private fun traiter(client: Socket) {
        try {
            client.soTimeout = 10_000
            val entree = BufferedReader(InputStreamReader(client.getInputStream()))
            val ligne = entree.readLine() ?: return
            val parties = ligne.split(" ")
            val methode = parties.getOrNull(0) ?: ""
            val chemin = parties.getOrNull(1) ?: ""

            // On lit les en-têtes pour connaître la longueur du corps.
            var longueur = 0
            while (true) {
                val h = entree.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Content-Length:", ignoreCase = true)) {
                    longueur = h.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            val corps = if (longueur > 0) {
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
                methode == "GET" && chemin == "/etat" -> etatCourant()
                methode == "POST" && chemin.startsWith("/mesure") -> {
                    val mesure = mesureDepuisJson(corps)
                    if (mesure != null) {
                        onMesure(mesure)
                        Log.i(TAG, "mesure reçue en direct : fc=${mesure.fc} act=%.2f"
                            .format(mesure.activite))
                        etatCourant()
                    } else {
                        Log.w(TAG, "corps illisible (${corps.length} car.)")
                        """{"erreur":"corps illisible"}"""
                    }
                }
                else -> """{"erreur":"chemin inconnu"}"""
            }
            repondre(client, if (chemin == "/etat" || methode == "POST") 200 else 404, reponse)
        } catch (e: Exception) {
            Log.w(TAG, "requête en échec : ${e.message}")
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun repondre(client: Socket, code: Int, corps: String) {
        val octets = corps.toByteArray()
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
        private const val TAG = "ServeurMesures"

        /** Port préféré. La montre n'a pas à le connaître : il est annoncé. */
        const val PORT = 8080

        /** Nombre de ports essayés à partir de [PORT] avant d'abandonner. */
        const val ESSAIS_PORTS = 10
    }
}
