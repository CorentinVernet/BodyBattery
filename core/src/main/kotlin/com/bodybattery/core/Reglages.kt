package com.bodybattery.core

/**
 * Paramètres du modèle.
 *
 * Toutes les constantes ajustables sont ici. Les valeurs par défaut sont
 * **génériques** : l'app fonctionne sans rien configurer, et s'affine ensuite
 * avec les données de la personne qui la porte.
 *
 * Principe directeur : une journée ordinaire consomme à peu près ce qu'une nuit
 * ordinaire restitue, donc la jauge ne dérive ni vers le haut ni vers le bas.
 */
data class Reglages(
    /**
     * Fréquence cardiaque de repos, en bpm.
     *
     * `0.0` = **auto-calibrée** : le moteur apprend la valeur la plus basse
     * observée au repos. À ne renseigner que si l'on connaît sa valeur et qu'on
     * veut la figer.
     */
    val fcRepos: Double = 0.0,

    /**
     * Fréquence cardiaque maximale, en bpm.
     *
     * `0.0` = **auto** : estimée par la formule `220 − âge`. La renseigner si on
     * la connaît (test d'effort, montre qui l'a mesurée).
     */
    val fcMax: Double = 0.0,

    /** Âge en années, utilisé pour estimer la FC max si elle n'est pas fournie. */
    val age: Int = 30,

    /** Contrainte de référence : la valeur « journée normale ». */
    val contrainteReference: Double = 20.0,

    /**
     * Décharge en points par heure lorsque la contrainte vaut la référence.
     * Calibré pour qu'une journée ordinaire (bureau + quelques marches)
     * consomme ~50 points, soit l'ordre de grandeur d'une nuit de récupération.
     */
    val dechargeParHeure: Double = 2.4,

    /**
     * Écart-type d'accélération (m/s²) correspondant à une activité normale
     * soutenue — une marche. C'est une **référence absolue**, pas un percentile
     * appris : une référence apprise s'effondre sur les données elles-mêmes
     * (si la personne bouge peu, tout devient « intense »).
     *
     * Ordres de grandeur de l'écart-type de la norme d'accélération au poignet :
     * immobile 0,02-0,1 · bureau 0,1-0,4 · marche 1-2 · marche rapide 2-4 ·
     * course 4-10.
     */
    val activiteReference: Double = 1.5,
    val exposantActivite: Double = 1.0,

    /**
     * Recharge pendant le sommeil, en points par minute.
     *
     * Wear OS n'expose pas les stades de sommeil (les constructeurs les gardent
     * dans leur bac à sable) : impossible de distinguer profond / léger / REM. On
     * utilise donc un débit unique, modulé par la qualité de la nuit et par une
     * courbe circadienne qui reproduit le surplus de récupération du début de
     * nuit.
     */
    val chargeSommeil: Double = 0.145,

    /** Éveils nocturnes : la recharge continue, très lentement. */
    val chargeEveilNuit: Double = 0.02,

    /** Surcroît de récupération en début de nuit (effet du sommeil profond). */
    val bonusDebutNuit: Double = 0.35,

    /** Recharge passive en fin de soirée, au repos, éveillé. */
    val reposEveilleMax: Double = 0.010,

    /** Modulation par la VFC : basse VFC => contrainte accrue. */
    val vfcBasPenalite: Double = 0.45,
    val vfcHautBonus: Double = 0.20,

    /** Recharge supplémentaire quand la VFC nocturne est haute. */
    val vfcNuitBonus: Double = 0.35,

    /**
     * Détection du sommeil. Les seuils doivent rester **sous** le mouvement
     * d'une personne assise éveillée (~0,1-0,4 m/s²), sinon une journée de
     * bureau serait prise pour du sommeil — c'est l'erreur à ne pas refaire.
     */
    val seuilSommeilActivite: Double = 0.12,
    val dureeSommeilMin: Double = 30.0,
    val seuilSommeilFc: Double = 62.0,

    /** Sans donnée pendant ce délai (minutes), l'état est signalé comme périmé. */
    val delaiSansDonneeMin: Double = 5.0,

    /**
     * Bornes de qualité de nuit.
     *
     * `qualiteNuitMin` empêche une très mauvaise nuit de tout emporter ;
     * `plafondNuitMin` fixe le niveau plancher atteignable au réveil, pour que
     * la jauge reste utilisable même après une nuit de 3 h.
     */
    val qualiteNuitMin: Double = 0.30,
    val plafondNuitMin: Double = 35.0,

    /** Bornes de la jauge. */
    val niveauInitial: Double = 65.0,
    val niveauMin: Double = 0.0,
    val niveauMax: Double = 100.0,
) {
    /** Vrai si la FC de repos est fournie par la personne (et non apprise). */
    val fcReposFournie: Boolean get() = fcRepos in 35.0..110.0

    /** Vrai si la FC max est fournie par la personne. */
    val fcMaxFournie: Boolean get() = fcMax > 100.0

    /** FC max estimée, quand aucune valeur n'est fournie. */
    val fcMaxEstimee: Double get() = (220.0 - age.coerceIn(10, 100)).toDouble()
}
