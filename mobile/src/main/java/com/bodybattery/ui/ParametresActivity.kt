package com.bodybattery.ui

import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.Toolbar
import com.bodybattery.EtatPartage
import com.bodybattery.Preferences
import com.bodybattery.R
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText

/**
 * Paramètres : profil cardiaque, thème et détails d'affichage.
 *
 * Tout est facultatif. Sans rien saisir, la FC max est estimée à partir de
 * l'âge et la FC de repos est apprise à partir des mesures — c'est le chemin
 * normal pour quelqu'un qui installe l'app sans connaître ses chiffres.
 *
 * Les changements s'appliquent immédiatement, sans bouton « Enregistrer ».
 */
class ParametresActivity : AppCompatActivity() {

    private lateinit var prefs: Preferences

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Preferences(this)
        appliquerTheme(prefs.theme)

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_parametres)

        EtatPartage.definirPreferences(prefs)

        findViewById<Toolbar>(R.id.barre).setNavigationOnClickListener { finish() }

        configurerProfil()
        configurerApparence()
    }

    // ------------------------------------------------------------------ profil

    private fun configurerProfil() {
        val champAge = findViewById<TextInputEditText>(R.id.champ_age)
        field(champAge, prefs.age.toString())

        val curseurFcMax = findViewById<Slider>(R.id.curseur_fc_max)
        val valeurFcMax = findViewById<TextView>(R.id.valeur_fc_max)
        val autoFcMax = findViewById<MaterialSwitch>(R.id.switch_fc_max_auto)

        val curseurFcRepos = findViewById<Slider>(R.id.curseur_fc_repos)
        val valeurFcRepos = findViewById<TextView>(R.id.valeur_fc_repos)
        val autoFcRepos = findViewById<MaterialSwitch>(R.id.switch_fc_repos_auto)

        // --- FC max ---
        autoFcMax.isChecked = !prefs.reglages().fcMaxFournie
        curseurFcMax.isEnabled = !autoFcMax.isChecked
        if (prefs.fcMax > 0) curseurFcMax.value = prefs.fcMax.toFloat()
        valeurFcMax.text = libelleFcMax(autoFcMax.isChecked)

        autoFcMax.setOnCheckedChangeListener { _, auto ->
            curseurFcMax.isEnabled = !auto
            if (auto) {
                prefs.fcMax = 0
                valeurFcMax.text = libelleFcMax(true)
            } else {
                prefs.fcMax = curseurFcMax.value.toInt()
                valeurFcMax.text = "${prefs.fcMax} bpm"
            }
            EtatPartage.appliquerProfil()
        }
        curseurFcMax.addOnChangeListener { _, valeur, fromUser ->
            if (!fromUser) return@addOnChangeListener
            prefs.fcMax = valeur.toInt()
            valeurFcMax.text = "${prefs.fcMax} bpm"
            autoFcMax.isChecked = false
            EtatPartage.appliquerProfil()
        }

        // --- FC de repos ---
        autoFcRepos.isChecked = !prefs.reglages().fcReposFournie
        curseurFcRepos.isEnabled = !autoFcRepos.isChecked
        if (prefs.fcRepos > 0) curseurFcRepos.value = prefs.fcRepos.toFloat()
        valeurFcRepos.text = libelleFcRepos(autoFcRepos.isChecked)

        autoFcRepos.setOnCheckedChangeListener { _, auto ->
            curseurFcRepos.isEnabled = !auto
            if (auto) {
                prefs.fcRepos = 0
                valeurFcRepos.text = libelleFcRepos(true)
            } else {
                prefs.fcRepos = curseurFcRepos.value.toInt()
                valeurFcRepos.text = "${prefs.fcRepos} bpm"
            }
            EtatPartage.appliquerProfil()
        }
        curseurFcRepos.addOnChangeListener { _, valeur, fromUser ->
            if (!fromUser) return@addOnChangeListener
            prefs.fcRepos = valeur.toInt()
            valeurFcRepos.text = "${prefs.fcRepos} bpm"
            autoFcRepos.isChecked = false
            EtatPartage.appliquerProfil()
        }
    }

    /** Le champ âge valide à la perte de focus, pas à chaque frappe. */
    private fun field(champ: TextInputEditText, valeur: String) {
        champ.setText(valeur)
        champ.setOnFocusChangeListener { _, aLeFocus ->
            if (aLeFocus) return@setOnFocusChangeListener
            val saisi = champ.text?.toString()?.trim()?.toIntOrNull()
            if (saisi != null && saisi in 10..100) {
                prefs.age = saisi
            } else {
                champ.setText(prefs.age.toString())
            }
            EtatPartage.appliquerProfil()
        }
    }

    private fun libelleFcMax(auto: Boolean): String = if (auto) {
        getString(R.string.fc_max_auto_valeur, prefs.reglages().fcMaxEstimee.toInt())
    } else {
        "${prefs.fcMax} bpm"
    }

    private fun libelleFcRepos(auto: Boolean): String =
        if (auto) getString(R.string.fc_repos_auto_valeur) else "${prefs.fcRepos} bpm"

    // --------------------------------------------------------------- apparence

    private fun configurerApparence() {
        val groupe = findViewById<RadioGroup>(R.id.groupe_theme)
        when (prefs.theme) {
            Preferences.Theme.SYSTEME -> groupe.check(R.id.theme_systeme)
            Preferences.Theme.SOMBRE -> groupe.check(R.id.theme_sombre)
            Preferences.Theme.CLAIR -> groupe.check(R.id.theme_clair)
        }
        groupe.setOnCheckedChangeListener { _, id ->
            val choix = when (id) {
                R.id.theme_sombre -> Preferences.Theme.SOMBRE
                R.id.theme_clair -> Preferences.Theme.CLAIR
                else -> Preferences.Theme.SYSTEME
            }
            if (choix != prefs.theme) {
                prefs.theme = choix
                appliquerTheme(choix)
            }
        }

        val details = findViewById<MaterialSwitch>(R.id.switch_details)
        details.isChecked = prefs.detailsTechniques
        details.setOnCheckedChangeListener { _, actif -> prefs.detailsTechniques = actif }

        findViewById<TextView>(R.id.tv_version).text =
            getString(R.string.version, versionInstallee())
    }

    private fun appliquerTheme(theme: Preferences.Theme) {
        val mode = when (theme) {
            Preferences.Theme.SYSTEME -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            Preferences.Theme.SOMBRE -> AppCompatDelegate.MODE_NIGHT_YES
            Preferences.Theme.CLAIR -> AppCompatDelegate.MODE_NIGHT_NO
        }
        if (AppCompatDelegate.getDefaultNightMode() != mode) {
            AppCompatDelegate.setDefaultNightMode(mode)
        }
    }

    /** Version de l'app, lue sur le paquet (pas de BuildConfig à activer). */
    private fun versionInstallee(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: PackageManager.NameNotFoundException) {
        "?"
    }
}