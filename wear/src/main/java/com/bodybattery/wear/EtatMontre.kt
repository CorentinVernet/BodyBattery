package com.bodybattery.wear

import com.bodybattery.core.EtatRecu

/**
 * Dernier état reçu du téléphone. Le service l'écrit, l'écran le lit : c'est le
 * chemin de retour du Data Layer, qui évite que la montre affiche une valeur
 * figée.
 */
object EtatMontre {
    @Volatile
    var dernierEtat: EtatRecu? = null
        private set

    @Volatile
    var nbPaquetsEnvoyes: Long = 0L
        private set

    @Volatile
    var tDernierEnvoiMs: Long = 0L
        private set

    /** Nombre d'éléments que le téléphone a lus et effacés : accusé réel. */
    @Volatile
    var accusesRecus: Long = 0L
        private set

    @Volatile
    var dernierMessage: String = ""

    /**
     * Vrai quand le service de collecte est vivant.
     *
     * Écrit par `CollecteService.onCreate`/`onDestroy` : l'activité peut ainsi
     * afficher le bon état du bouton même après avoir été recréée, sans passer
     * par `ActivityManager.getRunningServices`, qui ne voit que son propre
     * processus.
     */
    @Volatile
    var collecteEnCours: Boolean = false

    /** Mesures parties par le Data Layer (Bluetooth) faute de Wi-Fi. */
    @Volatile
    var nbHorsLigne: Long = 0L
        private set

    /** Dernier canal d'envoi utilisé : « Wi-Fi », « Bluetooth » ou vide. */
    @Volatile
    var dernierCanal: String = ""

    fun majEtat(e: EtatRecu) {
        dernierEtat = e
    }

    fun majEnvoi(nb: Long) {
        nbPaquetsEnvoyes = nb
        tDernierEnvoiMs = System.currentTimeMillis()
    }

    fun majAccuses(nb: Long) {
        accusesRecus = nb
    }

    fun majHorsLigne(nb: Long) {
        nbHorsLigne = nb
    }
}
