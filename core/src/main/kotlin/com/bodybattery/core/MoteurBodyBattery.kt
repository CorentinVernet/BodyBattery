package com.bodybattery.core

/**
 * Moteur de la Body Battery : intégration continue du bilan
 * recharge − décharge, alimentée par les mesures de la montre.
 *
 * C'est le portage temps réel du modèle Python validé sur 486 jours
 * (voir `bb/model.py` et `analyse/rapport.md`). Les différences sont assumées :
 *
 *  - pas de stades de sommeil ni de température cutanée côté Wear OS (ces
 *    données ne sont pas exposées), le sommeil est donc déduit d'une
 *    combinaison « mouvement faible + FC basse » tenue dans la durée ;
 *  - les références personnelles (activité soutenue, VFC de repos) sont
 *    apprises en ligne au lieu d'être lues dans 16 mois d'historique.
 *
 * Le moteur est volontairement sans dépendance Android : il est testable seul.
 */
class MoteurBodyBattery(reg: Reglages = Reglages()) {

    /** Réglages courants. Modifiables à chaud via [mettreAJourReglages]. */
    private var reg: Reglages = reg

    // ---- état interne -----------------------------------------------------
    private var niveau = reg.niveauInitial
    private var contrainte = 0.0
    private var chargeParMin = 0.0
    private var dechargeParMin = 0.0
    private var phase = Phase.EVEIL

    private var fc = 0.0
    private var rmssd = 0.0
    private var activite = 0.0
    private var tMesureMs = 0L
    private var tMajMs = 0L

    private var pointsCharges = 0.0
    private var pointsDecharges = 0.0
    private var jourComptable = -1

    private var enSommeil = false
    private var debutSommeilMs = 0L
    private var tDernierMouvementMs = 0L

    /** Qualité de la nuit en cours (0-1) : pilote le débit ET le plafond. */
    private var qualiteNuit = 1.0
    private var qualiteEnCours = 1.0
    private var derniereQualiteNuit = 1.0

    /** Faux quand la montre n'est pas au poignet (dernière mesure reçue). */
    private var montrePortee = true

    /** Durée de la dernière nuit terminée, en heures. */
    private var derniereDureeNuitH = 0.0

    /** Température cutanée observée cette nuit et sa référence habituelle. */
    private var temperatureNuit = Double.NaN
    private var temperatureNuitRef = Double.NaN

    /** VFC de repos : moyenne glissante lente, pour la modulation cardiaque. */
    private val referenceVfc = MoyenneGlissante(0.002, 45.0)

    /**
     * FC de repos **apprise**, utilisée quand aucune valeur n'est fournie.
     *
     * On descend vite vers les valeurs basses observées et on remonte très
     * lentement : la FC de repos est un minimum physiologique, pas une moyenne.
     * Cela permet à l'app de fonctionner sans que personne n'ait à connaître son
     * propre chiffre.
     */
    private var fcReposAppris = Double.NaN

    /** FC max réellement utilisée : valeur fournie, sinon estimation par l'âge. */
    val fcMaxEffective: Double
        get() = if (reg.fcMaxFournie) reg.fcMax else reg.fcMaxEstimee

    /** FC de repos réellement utilisée : valeur fournie, sinon valeur apprise. */
    val fcReposEffectif: Double
        get() = if (reg.fcReposFournie) reg.fcRepos
        else if (fcReposAppris.isFinite()) fcReposAppris
        else FC_REPOS_DEPART

    /** Réserve cardiaque, base du calcul de contrainte. */
    private val reserve: Double
        get() = (fcMaxEffective - fcReposEffectif).coerceAtLeast(40.0)

    private val suivi = Historique(24 * 60 * 60 * 1000L)

    /** Applique de nouveaux réglages sans perdre l'état de la jauge. */
    fun mettreAJourReglages(nouveaux: Reglages) {
        reg = nouveaux
    }

    /**
     * Intègre une mesure. `tMaintenantMs` est l'horloge du téléphone : on
     * l'utilise comme base de temps pour que les dérives d'horloge de la
     * montre ne faussent pas l'intégration.
     */
    fun ajouter(mesure: Mesure, tMaintenantMs: Long): EtatBatterie {
        val t = if (tMaintenantMs > 0) tMaintenantMs else System.currentTimeMillis()

        // Premier paquet : on cale la base de temps sans intégrer.
        if (tMajMs == 0L) {
            tMajMs = t
            tMesureMs = mesure.tHorlogeMontre
            tDernierMouvementMs = t
            jourComptable = jour(t)
            appliquerMesure(mesure)
            suivi.ajouter(t, niveau)
            return etat(t)
        }

        var dtMin = (t - tMajMs) / 60000.0
        // Un trou (montre retirée, app tuée) ne doit pas vider la jauge : on
        // ne compte que les deux premières minutes comme réellement vécues.
        if (dtMin < 0) dtMin = 0.0
        if (dtMin > 2.0) dtMin = 2.0
        tMajMs = t
        tMesureMs = mesure.tHorlogeMontre

        appliquerMesure(mesure)
        mettreAJourPhase(t, mesure)
        evaluerQualiteNuit(t)
        calculerFlux(t)
        integrer(t, dtMin)

        if (dtMin > 0.0) suivi.ajouter(t, niveau)
        return etat(t)
    }

    private fun appliquerMesure(m: Mesure) {
        montrePortee = m.montrePortee
        if (m.fc > 20.0) {
            fc = m.fc
            apprendreFcRepos(m.fc)
        }
        activite = m.activite
        if (m.rmssd > 0.0) {
            rmssd = m.rmssd
            referenceVfc.ajouter(m.rmssd)
        }
        if (m.temperatureCutanee.isFinite() && m.temperatureCutanee > 20.0) {
            temperatureNuit = m.temperatureCutanee
            // Référence : moyenne glissante lente des nuits précédentes.
            if (temperatureNuitRef.isFinite()) {
                temperatureNuitRef = 0.9 * temperatureNuitRef + 0.1 * m.temperatureCutanee
            } else {
                temperatureNuitRef = m.temperatureCutanee
            }
        }
    }

    /**
     * Apprend la FC de repos, sans configuration de la part de l'utilisateur.
     *
     * La FC de repos est un **minimum** physiologique : on descend donc vite vers
     * les valeurs basses observées, et on ne remonte que très lentement (une
     * vraie dérive se compte en semaines). Les valeurs aberrantes sont écartées
     * et le résultat est borné à une plage plausible.
     */
    private fun apprendreFcRepos(observee: Double) {
        if (observee < FC_REPOS_MIN_PLAUSIBLE || observee > FC_REPOS_MAX_PLAUSIBLE) return

        if (!fcReposAppris.isFinite()) {
            fcReposAppris = observee
            return
        }
        fcReposAppris = if (observee < fcReposAppris) {
            // Descente : quelques dizaines de mesures suffisent à trouver le plancher.
            fcReposAppris + (observee - fcReposAppris) * 0.02
        } else {
            // Remontée : quasi inerte, pour ignorer un jour de fatigue ou de fièvre.
            fcReposAppris + (observee - fcReposAppris) * 0.00002
        }
        fcReposAppris = fcReposAppris.coerceIn(FC_REPOS_MIN_PLAUSIBLE, FC_REPOS_MAX_PLAUSIBLE)
    }

    /** Sommeil = mouvement quasi nul et FC basse, tenus `dureeSommeilMin`. */
    private fun mettreAJourPhase(t: Long, m: Mesure) {
        val mouvement = m.activite >= reg.seuilSommeilActivite
        val coeurActif = fc > 0.0 && fc >= reg.seuilSommeilFc
        if (mouvement || coeurActif) tDernierMouvementMs = t

        if (!enSommeil) {
            val calmeDepuisMin = (t - tDernierMouvementMs) / 60000.0
            if (calmeDepuisMin >= reg.dureeSommeilMin) {
                enSommeil = true
                debutSommeilMs = t - (reg.dureeSommeilMin * 60000.0).toLong()
            }
        } else {
            val immobileDepuisMin = (t - tDernierMouvementMs) / 60000.0
            // réveil franc : mouvement net, ou FC qui remonte durablement
            if (immobileDepuisMin < 3.0 && mouvement) enSommeil = false
            if (immobileDepuisMin < 1.0 && coeurActif) enSommeil = false
        }
        phase = if (enSommeil) Phase.SOMMEIL else Phase.EVEIL
    }

    /**
     * Flux instantanés. On calcule d'abord la contrainte, car la recharge
     * passive éveillée en dépend.
     *
     * Pour le sommeil, deux effets distincts s'appliquent :
     *  - le **débit** de recharge (`chargeNuit`), qui dépend de la VFC ;
     *  - le **plafond** atteignable (`plafondNuit`), qui dépend de la qualité
     *    de la nuit. C'est ce plafond qui fait qu'une mauvaise nuit ne rend pas
     *    100 % : sans lui, une nuit assez longue finissait toujours par saturer.
     */
    private fun calculerFlux(t: Long) {
        contrainte = contrainteInstantanee()
        val ratio = (contrainte / reg.contrainteReference).coerceAtLeast(0.02)
        dechargeParMin = (reg.dechargeParHeure / 60.0) * ratio

        chargeParMin = if (phase == Phase.SOMMEIL) {
            reg.chargeSommeil * facteurDebutNuit(t) * facteurVfcNuit() * qualiteNuit
        } else {
            reg.reposEveilleMax * facteurRepos(t)
        }
    }

    /** Plafond de niveau atteignable pendant cette nuit (0-100). */
    private fun plafondNuit(): Double = (qualiteNuit * reg.niveauMax)
        .coerceIn(reg.plafondNuitMin, reg.niveauMax)

    /**
     * La récupération n'est pas uniforme sur la nuit : le début de nuit porte
     * l'essentiel du sommeil profond. Faute de stades, on applique une courbe
     * décroissante depuis l'endormissement.
     */
    private fun facteurDebutNuit(t: Long): Double {
        if (debutSommeilMs <= 0L) return 1.0
        val heuresDepuisEndormissement = (t - debutSommeilMs) / 3_600_000.0
        val bonus = reg.bonusDebutNuit * Math.exp(-heuresDepuisEndormissement / 2.5)
        return 1.0 + bonus
    }

    /**
     * Qualité de la nuit en cours (0-1), apprise au fil des mesures.
     *
     * Trois composantes, chacune bornée pour qu'aucune ne puisse à elle seule
     * ruiner ou sauver la nuit :
     *  - **durée** : une nuit courte récupère moins (plancher à 35 %) ;
     *  - **VFC** : une VFC nocturne basse signale une récupération médiocre ;
     *  - **température** : une peau plus chaude que d'habitude (fièvre, alcool)
     *    abaisse la qualité.
     *
     * La valeur par défaut (1.0) est utilisée tant qu'on n'a pas assez
     * d'historique pour juger.
     */
    private fun evaluerQualiteNuit(t: Long) {
        if (!enSommeil) {
            // Réveil : on mémorise la qualité **et la durée** de la nuit qui
            // vient de finir. Sans mémoriser la durée, l'écran afficherait
            // « 0 h 00 de sommeil » dès le réveil, ce qui n'a aucun sens.
            if (qualiteEnCours != 1.0 || debutSommeilMs > 0L) {
                derniereQualiteNuit = qualiteEnCours
                if (debutSommeilMs > 0L) {
                    derniereDureeNuitH = ((t - debutSommeilMs) / 3_600_000.0)
                        .coerceAtLeast(0.0)
                }
            }
            qualiteNuit = 1.0
            return
        }
        if (debutSommeilMs <= 0L) return

        val heures = ((t - debutSommeilMs) / 3_600_000.0).coerceAtLeast(0.0)
        // Durée : pleine qualité à partir de 7 h, dégradée en dessous.
        val partDuree = (heures / 7.0).coerceIn(0.0, 1.0)
        val noteDuree = 0.35 + 0.65 * partDuree

        // VFC nocturne comparée à la référence personnelle.
        var noteVfc = 1.0
        if (rmssd > 0.0) {
            val ref = referenceVfc.valeur()
            if (ref > 0.0) {
                noteVfc = (0.55 + 0.45 * (rmssd / ref)).coerceIn(0.55, 1.0)
            }
        }

        // Température : au-delà de +0,4 °C par rapport à l'habitude, pénalité.
        var noteTemp = 1.0
        if (temperatureNuit.isFinite() && temperatureNuitRef.isFinite()) {
            val ecart = temperatureNuit - temperatureNuitRef
            noteTemp = (1.0 - 0.35 * ((ecart - 0.4) / 1.5).coerceIn(0.0, 1.0))
                .coerceIn(0.65, 1.0)
        }

        qualiteEnCours = (noteDuree * 0.55 + noteVfc * 0.30 + noteTemp * 0.15)
            .coerceIn(reg.qualiteNuitMin, 1.0)
        qualiteNuit = qualiteEnCours
    }

    /**
     * Contrainte 0-100 : le maximum entre le mouvement (mesuré en permanence)
     * et le cœur (mesuré ponctuellement, mais qui capte les efforts intenses).
     * La référence de mouvement est absolue, donc la contrainte garde le même
     * sens d'un jour à l'autre et d'une personne à l'autre.
     */
    private fun contrainteInstantanee(): Double {
        val ref = reg.activiteReference.coerceAtLeast(0.3)
        val parMouvement = 100.0 * Math.pow(
            (activite / ref).coerceIn(0.0, 1.6), reg.exposantActivite
        )

        var parCoeur = 0.0
        if (fc > 20.0) {
            val r = ((fc - fcReposEffectif) / reserve).coerceIn(0.0, 1.2)
            parCoeur = 100.0 * r / 0.55
        }

        var c = maxOf(parMouvement, parCoeur)
        // plancher : l'organisme consomme même au repos (métabolisme de base)
        c = maxOf(c, PLANCHER_CONTRAINTE)
        return (c.coerceIn(0.0, 100.0) * facteurVfcJour()).coerceIn(0.0, 100.0)
    }

    private fun facteurVfcJour(): Double {
        if (rmssd <= 0.0) return 1.0
        val ref = referenceVfc.valeur()
        if (ref <= 0.0) return 1.0
        val ratio = rmssd / ref
        // VFC basse => contrainte accrue ; VFC haute => contrainte réduite
        return (1.0 + reg.vfcBasPenalite * (1.0 - ratio.coerceIn(0.0, 2.0)))
            .coerceIn(1.0 - reg.vfcHautBonus, 1.0 + reg.vfcBasPenalite)
    }

    private fun facteurVfcNuit(): Double {
        if (rmssd <= 0.0) return 1.0
        val ref = referenceVfc.valeur()
        if (ref <= 0.0) return 1.0
        val ratio = (rmssd / ref).coerceIn(0.0, 1.5)
        return 0.75 + reg.vfcNuitBonus * ratio
    }

    /** Recharge passive : nulle en pleine activité, maximale en fin de soirée. */
    private fun facteurRepos(t: Long): Double {
        val h = heureLocale(t)
        val phaseSoir = ((h - 19.0) / 4.0).coerceIn(0.0, 1.0)
        val calme = (1.0 - contrainte / 35.0).coerceIn(0.0, 1.0)
        return phaseSoir * calme
    }

    private fun integrer(t: Long, dtMin: Double) {
        val jourCourant = jour(t)
        if (jourCourant != jourComptable) {
            jourComptable = jourCourant
            pointsCharges = 0.0
            pointsDecharges = 0.0
        }
        val dCharge = chargeParMin * dtMin
        val dDecharge = dechargeParMin * dtMin
        pointsCharges += dCharge
        pointsDecharges += dDecharge

        var nouveau = niveau + dCharge - dDecharge
        // Pendant le sommeil, la qualité de la nuit plafonne la recharge : c'est
        // ce qui distingue une bonne nuit (on frôle 100 %) d'une mauvaise.
        if (phase == Phase.SOMMEIL) {
            nouveau = nouveau.coerceAtMost(plafondNuit())
        }
        niveau = nouveau.coerceIn(reg.niveauMin, reg.niveauMax)
        suivi.ajouter(t, niveau)
    }

    /** Instantané du sommeil, exposé pour l'interface et les tests. */
    fun qualiteSommeil(): QualiteSommeil = QualiteSommeil(
        enSommeil = enSommeil,
        debutMs = debutSommeilMs,
        dureeHeures = if (enSommeil && debutSommeilMs > 0L) {
            (tMajMs - debutSommeilMs) / 3_600_000.0
        } else 0.0,
        qualite = if (enSommeil) qualiteNuit else derniereQualiteNuit,
    )

    /** État figé, sans nouvelle mesure : l'âge de la donnée est calculé. */
    fun etat(tMaintenantMs: Long = System.currentTimeMillis()): EtatBatterie {
        // -1 = aucune donnée reçue depuis le démarrage. On n'utilise surtout pas
        // une très grande valeur : convertie en Int pour l'affichage, elle
        // déborde et produit un nombre d'heures absurde.
        val ageS = if (tMajMs == 0L) -1.0 else (tMaintenantMs - tMajMs) / 1000.0
        return EtatBatterie(
            niveau = niveau,
            contrainte = contrainte,
            chargeParMin = chargeParMin,
            dechargeParMin = dechargeParMin,
            phase = phase,
            fc = fc,
            rmssd = rmssd,
            activite = activite,
            tMesureMs = tMesureMs,
            tMajMs = tMajMs,
            ageDonneeS = ageS,
            donneesRecues = tMajMs > 0L && ageS in 0.0..(reg.delaiSansDonneeMin * 60.0),
            pointsChargesAujourdhui = pointsCharges,
            pointsDechargesAujourdhui = pointsDecharges,
            qualiteNuit = if (enSommeil) qualiteNuit else derniereQualiteNuit,
            dureeNuitHeures = if (enSommeil && debutSommeilMs > 0L) {
                (tMaintenantMs - debutSommeilMs) / 3_600_000.0
            } else derniereDureeNuitH,
            montrePortee = montrePortee,
        )
    }

    fun historique(): List<PointHistorique> = suivi.liste()

    /** Repart d'un état connu (restauration après redémarrage du téléphone). */
    fun restaurer(niveauRestaure: Double, tMs: Long) {
        niveau = niveauRestaure.coerceIn(reg.niveauMin, reg.niveauMax)
        tMajMs = tMs
        jourComptable = jour(tMs)
    }

    // ---- utilitaires ------------------------------------------------------
    private fun jour(t: Long): Int {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = t
        return c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR)
    }

    private fun heureLocale(t: Long): Double {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = t
        return c.get(java.util.Calendar.HOUR_OF_DAY) +
            c.get(java.util.Calendar.MINUTE) / 60.0
    }

    companion object {
        /**
         * Contrainte plancher : au repos strict la jauge se vide lentement,
         * comme dans le modèle validé (~9 points par jour).
         */
        const val PLANCHER_CONTRAINTE = 2.0

        /** FC de repos utilisée tant qu'aucune mesure n'a permis de l'apprendre. */
        const val FC_REPOS_DEPART = 60.0

        /** Bornes de plausibilité de la FC de repos apprise. */
        const val FC_REPOS_MIN_PLAUSIBLE = 38.0
        const val FC_REPOS_MAX_PLAUSIBLE = 90.0
    }
}

/** Percentile glissant sur une fenêtre bornée, avec valeur de départ. */
internal class ReferenceGlissante(
    private val quantile: Double,
    private val capacite: Int,
    private val depart: Double,
) {
    private val valeurs = DoubleArray(capacite)
    private var n = 0
    private var i = 0

    fun ajouter(v: Double) {
        if (v.isNaN() || v < 0.0) return
        valeurs[i] = v
        i = (i + 1) % capacite
        if (n < capacite) n++
    }

    fun valeur(): Double {
        if (n < 30) return depart
        val copie = valeurs.copyOf(n)
        copie.sort()
        val idx = ((n - 1) * quantile).toInt().coerceIn(0, n - 1)
        return copie[idx].coerceAtLeast(0.5)
    }
}

/** Moyenne exponentielle, pour une référence qui dérive lentement. */
internal class MoyenneGlissante(private val alpha: Double, private val depart: Double) {
    private var v = Double.NaN

    fun ajouter(x: Double) {
        if (x.isNaN() || x <= 0.0) return
        v = if (v.isNaN()) x else (1 - alpha) * v + alpha * x
    }

    fun valeur(): Double = if (v.isNaN()) depart else v
}

/**
 * Historique glissant échantillonné en tranches de 5 minutes.
 *
 * La tranche est déterminée par division entière du temps : deux mesures de la
 * même tranche écrasent le même point, et une mesure qui change de tranche crée
 * un point. Comparer au **dernier point** serait un bug : comme ce point est
 * réécrit à chaque fois, l'écart ne grandirait jamais et l'historique resterait
 * bloqué sur une seule valeur.
 */
internal class Historique(private val dureeMs: Long) {
    private val points = ArrayList<PointHistorique>()
    private var derniereTranche = Long.MIN_VALUE

    fun ajouter(tMs: Long, niveau: Double) {
        val tranche = Math.floorDiv(tMs, TRANCHE_MS)
        when {
            tranche == derniereTranche -> {
                // même tranche : on met à jour le point courant
                if (points.isNotEmpty()) {
                    points[points.size - 1] = PointHistorique(tMs, niveau)
                } else {
                    points.add(PointHistorique(tMs, niveau))
                }
            }
            tranche > derniereTranche -> {
                points.add(PointHistorique(tMs, niveau))
                derniereTranche = tranche
            }
            else -> return                     // horloge qui recule : on ignore
        }

        // élagage : on ne garde que la fenêtre demandée
        var retires = 0
        while (retires < points.size - 1 && tMs - points[retires].tMs > dureeMs) {
            retires++
        }
        if (retires > 0) points.subList(0, retires).clear()
    }

    fun liste(): List<PointHistorique> = points.toList()

    companion object {
        const val TRANCHE_MS = 5 * 60 * 1000L
    }
}
