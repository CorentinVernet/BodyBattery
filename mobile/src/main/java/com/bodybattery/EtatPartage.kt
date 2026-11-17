package com.bodybattery

import android.content.Context
import com.bodybattery.core.EtatBatterie
import com.bodybattery.core.MoteurBodyBattery
import com.bodybattery.core.PointHistorique
import com.bodybattery.core.Reglages
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * État partagé entre le service (qui reçoit les mesures) et l'interface.
 *
 * La jauge et l'historique sont conservés sur disque : si le téléphone
 * redémarre ou si l'app est tuée, on repart de la dernière valeur connue au
 * lieu de retomber à 65 %.
 */
object EtatPartage {

    @Volatile
    var moteur: MoteurBodyBattery = MoteurBodyBattery(Reglages())
        private set

    /** Préférences courantes (profil et apparence), pour l'interface. */
    @Volatile
    var preferences: Preferences? = null
        private set

    /** Renseigne les préférences depuis un écran, sans repasser par le service. */
    fun definirPreferences(p: Preferences) {
        preferences = p
    }

    @Volatile
    var etat: EtatBatterie? = null
        private set

    @Volatile
    var derniereReceptionMs: Long = 0L
        private set

    @Volatile
    var nbMesuresRecues: Long = 0L
        private set

    /** Dernier message d'erreur ou d'état du service, affiché pour diagnostic. */
    @Volatile
    var dernierMessage: String = ""
        private set

    /**
     * Adresse du serveur local du téléphone (« ip:port »).
     *
     * Affichée à l'écran : c'est l'adresse que la montre doit viser. Utile
     * quand la découverte automatique ne fonctionne pas.
     */
    @Volatile
    var adresseServeur: String = ""

    private val auditeurs = mutableListOf<(EtatBatterie?) -> Unit>()
    private var fichier: File? = null

    fun initialiser(context: Context) {
        if (fichier != null) return
        val prefs = Preferences(context)
        preferences = prefs
        // Les réglages viennent du profil : sans rien configurer, ce sont les
        // valeurs par défaut (FC max estimée par l'âge, FC de repos apprise).
        moteur.mettreAJourReglages(prefs.reglages())
        val f = File(context.filesDir, "body_battery_state.json")
        fichier = f
        charger()
    }

    /**
     * Applique un changement de profil sans perdre l'état de la jauge.
     *
     * Appelé par l'écran Paramètres : le niveau courant, l'historique et la nuit
     * en cours restent intacts, seuls les paramètres cardiaques changent.
     */
    fun appliquerProfil() {
        preferences?.let { moteur.mettreAJourReglages(it.reglages()) }
    }

    fun ajouterAuditeur(a: (EtatBatterie?) -> Unit) {
        synchronized(auditeurs) { auditeurs.add(a) }
    }

    fun retirerAuditeur(a: (EtatBatterie?) -> Unit) {
        synchronized(auditeurs) { auditeurs.remove(a) }
    }

    /** Appelé par le service à chaque paquet reçu de la montre. */
    fun surMesure(mesure: com.bodybattery.core.Mesure, tMaintenantMs: Long) {
        val e = moteur.ajouter(mesure, tMaintenantMs)
        etat = e
        derniereReceptionMs = tMaintenantMs
        nbMesuresRecues++
        dernierMessage = "mesure ${nbMesuresRecues} reçue (fc ${mesure.fc.toInt()})"
        notifier()
        sauvegarder()
    }

    fun signaler(message: String) {
        dernierMessage = message
        notifier()
    }

    /** Rafraîchit l'âge de la donnée sans nouvelle mesure (appel périodique). */
    fun rafraichir() {
        val e = moteur.etat()
        etat = e
        notifier()
    }

    fun historique(): List<PointHistorique> = moteur.historique()

    private fun notifier() {
        val copie = synchronized(auditeurs) { auditeurs.toList() }
        copie.forEach { it(etat) }
    }

    private fun sauvegarder() {
        val f = fichier ?: return
        try {
            val e = etat ?: return
            val o = JSONObject()
            o.put("niveau", e.niveau)
            o.put("t", e.tMajMs)
            val h = JSONArray()
            moteur.historique().takeLast(2000).forEach {
                h.put(JSONArray().put(it.tMs).put(it.niveau))
            }
            o.put("hist", h)
            f.writeText(o.toString())
        } catch (_: Exception) {
        }
    }

    private fun charger() {
        val f = fichier ?: return
        if (!f.exists()) return
        try {
            val o = JSONObject(f.readText())
            val niveau = o.optDouble("niveau", 65.0)
            val t = o.optLong("t", System.currentTimeMillis())
            moteur.restaurer(niveau, t)
            etat = moteur.etat(t)
        } catch (_: Exception) {
        }
    }
}
