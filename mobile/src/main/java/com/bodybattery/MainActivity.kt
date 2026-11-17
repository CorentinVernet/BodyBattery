package com.bodybattery

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.Toolbar
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.bodybattery.core.EtatBatterie
import com.bodybattery.core.Phase
import com.bodybattery.ui.BatterieView
import com.bodybattery.ui.ParametresActivity
import com.bodybattery.Preferences
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Écran principal : la batterie, son état, la nuit écoulée et le bilan du jour.
 *
 * L'écran se rafraîchit à chaque mesure reçue et, en complément, toutes les 10 s
 * pour que l'âge de la donnée reste juste même si la montre s'est tue.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var batterie: BatterieView
    private lateinit var tvEtat: TextView
    private lateinit var tvSousEtat: TextView
    private lateinit var tvNuit: TextView
    private lateinit var jaugeNuit: LinearProgressIndicator
    private lateinit var tvBilan: TextView
    private lateinit var tvDetail: TextView
    private lateinit var tvDiag: TextView
    private lateinit var tvLiaison: TextView
    private lateinit var pastille: View

    private lateinit var prefs: Preferences
    private val formatHeure = SimpleDateFormat("HH:mm", Locale.FRANCE)
    private val handler = Handler(Looper.getMainLooper())

    private val auditeur: (EtatBatterie?) -> Unit = { etat -> runOnUiThread { afficher(etat) } }

    private val rafraichisseur = object : Runnable {
        override fun run() {
            EtatPartage.rafraichir()
            afficher(EtatPartage.etat)
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Preferences(this)
        appliquerTheme()

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        batterie = findViewById(R.id.batterie)
        tvEtat = findViewById(R.id.tv_etat)
        tvSousEtat = findViewById(R.id.tv_sous_etat)
        tvNuit = findViewById(R.id.tv_nuit)
        jaugeNuit = findViewById(R.id.jauge_nuit)
        tvBilan = findViewById(R.id.tv_bilan)
        tvDetail = findViewById(R.id.tv_detail)
        tvDiag = findViewById(R.id.tv_diag)
        tvLiaison = findViewById(R.id.tv_liaison)
        pastille = findViewById(R.id.pastille)

        val barre = findViewById<Toolbar>(R.id.barre)
        barre.inflateMenu(R.menu.menu_principal)
        barre.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_parametres) {
                startActivity(Intent(this, ParametresActivity::class.java))
                true
            } else {
                false
            }
        }

        EtatPartage.initialiser(this)
        demanderPermissions()
        demarrerService()
        afficher(EtatPartage.etat)
    }

    override fun onResume() {
        super.onResume()
        // Le thème a pu changer dans les paramètres : on réapplique les couleurs
        // de la batterie, qui sont lues au dessin.
        if (::batterie.isInitialized) batterie.invalidate()
        appliquerTheme()
        EtatPartage.ajouterAuditeur(auditeur)
        EtatPartage.rafraichir()
        afficher(EtatPartage.etat)
        handler.removeCallbacks(rafraichisseur)
        handler.postDelayed(rafraichisseur, 10_000)
    }

    override fun onPause() {
        super.onPause()
        EtatPartage.retirerAuditeur(auditeur)
        handler.removeCallbacks(rafraichisseur)
    }

    private fun appliquerTheme() {
        val mode = when (prefs.theme) {
            Preferences.Theme.SYSTEME -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            Preferences.Theme.SOMBRE -> AppCompatDelegate.MODE_NIGHT_YES
            Preferences.Theme.CLAIR -> AppCompatDelegate.MODE_NIGHT_NO
        }
        if (AppCompatDelegate.getDefaultNightMode() != mode) {
            AppCompatDelegate.setDefaultNightMode(mode)
        }
    }

    private fun demarrerService() {
        val i = Intent(this, BatteryService::class.java)
        ContextCompat.startForegroundService(this, i)
    }

    private fun demanderPermissions() {
        val voulues = mutableListOf<String>()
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

    private fun afficher(etat: EtatBatterie?) {
        tvDetail.visibility = if (prefs.detailsTechniques) View.VISIBLE else View.GONE

        if (etat == null || etat.tMajMs == 0L) {
            batterie.maj(0.0, false)
            tvEtat.text = getString(R.string.en_attente_montre)
            tvSousEtat.text = getString(R.string.aide)
            tvNuit.text = getString(R.string.nuit_inconnue)
            jaugeNuit.visibility = View.GONE
            tvBilan.text = getString(R.string.bilan_vide)
            tvDetail.text = ""
            tvDiag.text = ""
            tvLiaison.text = getString(R.string.liaison_inconnue)
            pastille.setBackgroundResource(R.drawable.pastille)
            pastille.backgroundTintList = ContextCompat.getColorStateList(
                this, R.color.texte_secondaire_clair,
            )
            return
        }

        val sommeil = etat.phase == Phase.SOMMEIL
        batterie.maj(etat.niveau, sommeil)

        // --- état principal ---
        tvEtat.text = when {
            !etat.donneesRecues -> getString(R.string.mode_perime)
            sommeil -> getString(R.string.mode_sommeil)
            etat.tendanceParMin >= 0.001 -> getString(R.string.mode_recharge)
            else -> getString(R.string.mode_decharge)
        }
        tvSousEtat.text = if (!etat.montrePortee) {
            // Sans contact avec la peau, il n'y a pas de fréquence cardiaque :
            // le dire évite de croire à une panne.
            getString(R.string.montre_non_portee)
        } else {
            getString(R.string.derniere_mesure, formatHeure.format(Date(etat.tMajMs)))
        }

        // --- nuit ---
        val dureeH = etat.dureeNuitHeures
        val qualitePct = (etat.qualiteNuit * 100).toInt()
        if (sommeil && dureeH > 0.0) {
            tvNuit.text = getString(R.string.nuit_resume_courte, formaterDuree(dureeH), qualitePct)
            jaugeNuit.visibility = View.VISIBLE
            jaugeNuit.progress = qualitePct
        } else if (etat.qualiteNuit < 0.999) {
            tvNuit.text = getString(R.string.nuit_resume, formaterDuree(dureeH), qualitePct)
            jaugeNuit.visibility = View.VISIBLE
            jaugeNuit.progress = qualitePct
        } else {
            tvNuit.text = getString(R.string.nuit_inconnue)
            jaugeNuit.visibility = View.GONE
        }

        // --- bilan du jour ---
        tvBilan.text = if (etat.pointsChargesAujourdhui > 0.5 || etat.pointsDechargesAujourdhui > 0.5) {
            getString(
                R.string.bilan_jour,
                etat.pointsChargesAujourdhui,
                etat.pointsDechargesAujourdhui,
                etat.bilanJour,
            )
        } else {
            getString(R.string.bilan_vide)
        }

        // --- détails ---
        if (prefs.detailsTechniques) {
            val signe = if (etat.tendanceParMin >= 0) "+" else ""
            tvDetail.text = getString(
                R.string.detail,
                etat.fc.takeIf { it > 0 }?.let { "%.0f".format(it) } ?: "--",
                etat.rmssd.takeIf { it > 0 }?.let { "%.0f".format(it) } ?: "--",
                "%.0f".format(etat.contrainte),
                "$signe%.2f".format(etat.tendanceParMin),
            )
        }

        // --- diagnostic ---
        val recues = EtatPartage.nbMesuresRecues
        val message = EtatPartage.dernierMessage.ifBlank {
            if (recues == 0L) getString(R.string.aucun_paquet) else ""
        }
        val adresse = EtatPartage.adresseServeur
        tvDiag.text = buildString {
            append(getString(R.string.diagnostic_reception, recues, message))
            if (adresse.isNotBlank()) {
                append("\n")
                append(getString(R.string.adresse_serveur, adresse))
            }
        }

        // --- liaison ---
        val recent = etat.ageDonneeS in 0.0..120.0
        tvLiaison.text = if (recent) getString(R.string.liaison_wifi)
        else getString(R.string.liaison_aucune)
        pastille.backgroundTintList = ContextCompat.getColorStateList(
            this,
            if (recent) R.color.jauge_haute else R.color.jauge_critique,
        )
    }

    private fun formaterDuree(heures: Double): String {
        val h = heures.toInt()
        val m = ((heures - h) * 60).toInt().coerceIn(0, 59)
        return getString(R.string.heures_minutes, h, m)
    }
}