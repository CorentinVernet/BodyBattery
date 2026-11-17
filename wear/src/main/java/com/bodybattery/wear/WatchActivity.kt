package com.bodybattery.wear

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Écran de la montre : démarre ou arrête la collecte et affiche la jauge
 * renvoyée par le téléphone (aller-retour du Data Layer).
 */
class WatchActivity : AppCompatActivity() {

    private lateinit var batterie: BatterieWearView
    private lateinit var tvStatut: TextView
    private lateinit var tvDetail: TextView
    private lateinit var bouton: Button

    private var enMarche = false
    private val handler = Handler(Looper.getMainLooper())

    // L'écran n'a pas besoin d'être rafraîchi souvent : la jauge bouge de
    // quelques points par heure. Un rafraîchissement toutes les 30 s suffit et
    // évite de réveiller l'écran pour rien.
    private val maj = object : Runnable {
        override fun run() {
            afficherEtat()
            handler.postDelayed(this, 30_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_watch)

        batterie = findViewById(R.id.w_batterie)
        tvStatut = findViewById(R.id.w_statut)
        tvDetail = findViewById(R.id.w_detail)
        bouton = findViewById(R.id.w_bouton)

        bouton.setOnClickListener { if (enMarche) arreter() else demarrer() }
        demanderPermissions()
        afficherEtat()
    }

    /**
     * Démarre la collecte sans intervention si elle ne tourne pas déjà.
     *
     * Une batterie corporelle n'a de sens que si elle mesure en continu : on ne
     * peut pas demander à quelqu'un de penser à appuyer sur un bouton chaque
     * fois. Le bouton reste là pour arrêter ou relancer.
     *
     * On attend que les permissions soient accordées : démarrer avant ne
     * servirait à rien, la fréquence cardiaque serait refusée.
     */
    private fun demarrerSiNecessaire() {
        if (EtatMontre.collecteEnCours) return
        if (!permissionsAccordees()) return
        ContextCompat.startForegroundService(this, Intent(this, CollecteService::class.java))
        enMarche = true
        afficherEtat()
    }

    private fun permissionsAccordees(): Boolean = PERMISSIONS_ESSENTIELLES.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onResume() {
        super.onResume()
        // L'état est déduit du service réel : le drapeau en mémoire serait perdu
        // si l'activité est recréée, et le bouton afficherait « Démarrer » alors
        // que la collecte tourne déjà.
        enMarche = serviceEnCours()
        demarrerSiNecessaire()
        handler.removeCallbacks(maj)
        handler.post(maj)
    }

    /** Vrai si notre service de collecte est en cours d'exécution. */
    private fun serviceEnCours(): Boolean = EtatMontre.collecteEnCours

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(maj)
    }

    private fun demanderPermissions() {
        val voulues = mutableListOf(
            Manifest.permission.BODY_SENSORS,
            Manifest.permission.ACTIVITY_RECOGNITION,
            // Wear OS 5 exige ces permissions Health Services dédiées : sans
            // elles la fréquence cardiaque est refusée, même avec BODY_SENSORS.
            "android.permission.health.READ_HEART_RATE",
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            voulues += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            voulues += Manifest.permission.BLUETOOTH_CONNECT
        }
        val aDemander = voulues.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (aDemander.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, aDemander.toTypedArray(), 1)
        }
    }

    private fun demarrer() {
        ContextCompat.startForegroundService(this, Intent(this, CollecteService::class.java))
        enMarche = true
        afficherEtat()
    }

    private fun arreter() {
        stopService(Intent(this, CollecteService::class.java))
        enMarche = false
        afficherEtat()
    }

    /** Affiche la jauge renvoyée par le téléphone, ou l'état de la collecte. */
    private fun afficherEtat() {
        bouton.text = if (enMarche) getString(R.string.arreter) else getString(R.string.demarrer)
        val e = EtatMontre.dernierEtat

        if (e != null && e.tMs > 0) {
            val sommeil = e.phase == com.bodybattery.core.Phase.SOMMEIL
            batterie.maj(e.niveau, sommeil)
            tvStatut.text = when {
                sommeil -> getString(R.string.phase_sommeil)
                e.tendanceParMin >= 0.0 -> getString(R.string.en_charge)
                else -> getString(R.string.en_decharge)
            }
        } else {
            batterie.maj(0.0, false)
            tvStatut.text = if (enMarche) getString(R.string.en_attente_telephone)
            else getString(R.string.collecte_arretee)
        }

        val envoyes = EtatMontre.nbPaquetsEnvoyes
        val recus = EtatMontre.accusesRecus
        val diagnostic = EtatMontre.dernierMessage

        // On privilégie un total cumulé, lisible, et on n'affiche le message
        // brut du service que lorsqu'il apporte une information utile.
        val lignes = mutableListOf<String>()
        if (enMarche) {
            lignes += getString(R.string.envoyees_et_recues, envoyes, recus)
            if (EtatMontre.montreNonPortee) {
                lignes += getString(R.string.montre_non_portee)
            } else if (diagnostic.isNotBlank() && !diagnostic.contains("reçues par Wi-Fi")) {
                lignes += diagnostic
            }
        }
        tvDetail.text = if (lignes.isEmpty()) getString(R.string.aide_montre)
        else lignes.joinToString("\n")
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val refus = permissions.filterIndexed { i, _ ->
            grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED
        }
        if (refus.isNotEmpty()) {
            tvDetail.text = getString(R.string.permissions_refusees, refus.joinToString(", "))
        } else {
            // Permissions obtenues : on peut démarrer sans attendre un appui.
            demarrerSiNecessaire()
        }
    }

    private companion object {
        /**
         * Permissions sans lesquelles la collecte n'a pas de sens.
         *
         * Les notifications sont exclues volontairement : leur refus dégrade
         * l'expérience, il n'empêche pas de mesurer.
         */
        val PERMISSIONS_ESSENTIELLES = listOf(
            Manifest.permission.BODY_SENSORS,
            "android.permission.health.READ_HEART_RATE",
            Manifest.permission.ACTIVITY_RECOGNITION,
        )
    }
}
