package com.bodybattery

import android.content.Context
import androidx.core.content.edit
import com.bodybattery.core.Reglages

/**
 * Préférences de l'application : profil et apparence.
 *
 * Le profil est **facultatif** : sans rien saisir, le moteur estime la FC max à
 * partir de l'âge et apprend la FC de repos à partir des mesures. Les champs
 * n'existent que pour affiner, ou pour figer une valeur connue.
 */
class Preferences(context: Context) {

    private val prefs = context.getSharedPreferences("body_battery", Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- profil

    /**
     * Âge en années. Sert uniquement à estimer la FC max (`220 − âge`) tant
     * qu'aucune valeur mesurée n'est fournie.
     */
    var age: Int
        get() = prefs.getInt(CLE_AGE, AGE_PAR_DEFAUT)
        set(v) = prefs.edit { putInt(CLE_AGE, v.coerceIn(10, 100)) }

    /** FC de repos en bpm, ou 0 pour la laisser s'apprendre toute seule. */
    var fcRepos: Int
        get() = prefs.getInt(CLE_FC_REPOS, 0)
        set(v) = prefs.edit { putInt(CLE_FC_REPOS, if (v in 35..110) v else 0) }

    /** FC max en bpm, ou 0 pour l'estimer à partir de l'âge. */
    var fcMax: Int
        get() = prefs.getInt(CLE_FC_MAX, 0)
        set(v) = prefs.edit { putInt(CLE_FC_MAX, if (v > 100) v else 0) }

    /** Construit les réglages du moteur à partir du profil. */
    fun reglages(): Reglages = Reglages(
        fcRepos = fcRepos.toDouble(),
        fcMax = fcMax.toDouble(),
        age = age,
    )

    // -------------------------------------------------------------- apparence

    var theme: Theme
        get() = when (prefs.getString(CLE_THEME, Theme.SYSTEME.name)) {
            Theme.SOMBRE.name -> Theme.SOMBRE
            Theme.CLAIR.name -> Theme.CLAIR
            else -> Theme.SYSTEME
        }
        set(v) = prefs.edit { putString(CLE_THEME, v.name) }

    var detailsTechniques: Boolean
        get() = prefs.getBoolean(CLE_DETAILS, false)
        set(v) = prefs.edit { putBoolean(CLE_DETAILS, v) }

    enum class Theme { SYSTEME, SOMBRE, CLAIR }

    companion object {
        /** Âge neutre : ni personnel, ni absurde pour l'estimation de la FC max. */
        const val AGE_PAR_DEFAUT = 30

        private const val CLE_AGE = "age"
        private const val CLE_FC_REPOS = "fc_repos"
        private const val CLE_FC_MAX = "fc_max"
        private const val CLE_THEME = "theme"
        private const val CLE_DETAILS = "details"
    }
}