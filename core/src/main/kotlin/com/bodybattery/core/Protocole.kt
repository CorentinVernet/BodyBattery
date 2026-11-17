package com.bodybattery.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Contrat d'échange entre la montre et le téléphone.
 *
 * La montre envoie des [Mesure] sur [CHEMIN_MESURE] ; le téléphone renvoie son
 * état sur [CHEMIN_ETAT] pour que la montre puisse aussi afficher la jauge.
 */
object Protocole {
    const val CHEMIN_MESURE = "/bodybattery/mesure"
    const val CHEMIN_ETAT = "/bodybattery/etat"
    const val VERSION = 1

    /**
     * Type du service réseau annoncé par le téléphone.
     *
     * La montre découvre le téléphone par ce type (DNS-SD), ce qui évite toute
     * adresse IP codée en dur : n'importe qui peut installer les deux apps, sur
     * n'importe quel réseau, sans rien configurer.
     */
    const val TYPE_SERVICE_NSD = "_bodybattery._tcp"

    /** Nom lisible du service annoncé. */
    const val NOM_SERVICE_NSD = "BodyBattery"

    /**
     * Préfixe des éléments de mesure.
     *
     * Chaque mesure part sur un chemin **unique** plutôt que d'écraser
     * toujours le même élément. Deux raisons :
     *  - le Data Layer ne conserve que le dernier élément d'un chemin, donc
     *    réécrire le même chemin peut empêcher la synchronisation des
     *    intermédiaires ;
     *  - la livraison devient vérifiable : un élément qui disparaît après
     *    lecture est la preuve que le téléphone a bien tout reçu.
     */
    const val PREFIXE_MESURE = "/bodybattery/mesure/"

    /** Chemin d'une mesure à partir de son numéro de séquence. */
    fun cheminMesure(sequence: Long): String = "$PREFIXE_MESURE$sequence"

    /** Vrai si le chemin correspond à une mesure (chemin fixe ou numéroté). */
    fun estCheminMesure(chemin: String?): Boolean =
        chemin != null && (chemin == CHEMIN_MESURE || chemin.startsWith(PREFIXE_MESURE))

    /** Clé du compteur de séquence glissé dans chaque mesure. */
    const val CLE_SEQUENCE = "seq"

    /**
     * Élément publié par le téléphone avec l'adresse de son serveur local.
     *
     * C'est le canal de secours : quand le Data Layer ne livre pas les mesures,
     * la montre poste ses données en HTTP à cette adresse. Le téléphone publie
     * donc son IP, et la montre la lit — ce sens-là fonctionne de façon fiable.
     */
    const val CHEMIN_ADRESSE = "/bodybattery/adresse"

    /**
     * Message envoyé par la montre pour demander l'adresse du serveur.
     *
     * Sans cette demande explicite, la montre devrait attendre la prochaine
     * publication du téléphone (jusqu'à 30 s) avant de pouvoir envoyer quoi que
     * ce soit. Le téléphone répond en republiant son adresse.
     */
    const val CHEMIN_DEMANDE_ADRESSE = "/bodybattery/demande-adresse"
}

/** Adresse du serveur du téléphone, publiée dans le Data Layer. */
data class AdresseTelephone(val ip: String, val port: Int)

fun adresseVersJson(a: AdresseTelephone): String =
    """{"ip":"${a.ip}","port":${a.port}}"""

fun adresseDepuisJson(texte: String): AdresseTelephone? = try {
    val o = JSONObject(texte)
    val ip = o.optString("ip", "")
    val port = o.optInt("port", 0)
    if (ip.isBlank() || port <= 0 || port > 65535) null else AdresseTelephone(ip, port)
} catch (e: Exception) {
    null
}

fun Mesure.versJson(sequence: Long): String {
    val o = JSONObject(versJson())
    o.put(Protocole.CLE_SEQUENCE, sequence)
    return o.toString()
}

/** Numéro de séquence d'un message, 0 s'il est absent. */
fun sequenceDepuisJson(texte: String): Long = try {
    JSONObject(texte).optLong(Protocole.CLE_SEQUENCE, 0L)
} catch (e: Exception) {
    0L
}

fun Mesure.versJson(): String {
    val o = JSONObject()
    o.put("v", Protocole.VERSION)
    o.put("t", tHorlogeMontre)
    o.put("fc", fc)
    o.put("act", activite)
    o.put("pas", pas)
    o.put("duree", dureeS)
    o.put("portee", montrePortee)
    if (rr.isNotEmpty()) {
        val a = JSONArray()
        rr.forEach { a.put(it) }
        o.put("rr", a)
    }
    return o.toString()
}

fun mesureDepuisJson(texte: String): Mesure? = try {
    val o = JSONObject(texte)
    val rrJson = o.optJSONArray("rr")
    val rr = if (rrJson == null) emptyList() else
        (0 until rrJson.length()).map { rrJson.optDouble(it, 0.0) }.filter { it > 0.0 }
    Mesure(
        tHorlogeMontre = o.optLong("t", 0L),
        fc = o.optDouble("fc", 0.0),
        rr = rr,
        activite = o.optDouble("act", 0.0),
        pas = o.optInt("pas", 0),
        dureeS = o.optDouble("duree", 10.0),
        montrePortee = o.optBoolean("portee", true),
    )
} catch (e: Exception) {
    null
}

/** État compact renvoyé à la montre : niveau, tendance, phase. */
fun etatVersJson(e: EtatBatterie): String {
    val o = JSONObject()
    o.put("v", Protocole.VERSION)
    o.put("niveau", e.niveau)
    o.put("pourcentage", e.pourcentage)
    o.put("contrainte", e.contrainte)
    o.put("phase", e.phase.name)
    o.put("fc", e.fc)
    o.put("tendance", e.tendanceParMin)
    o.put("t", e.tMajMs)
    return o.toString()
}

data class EtatRecu(
    val niveau: Double,
    val pourcentage: Int,
    val contrainte: Double,
    val phase: Phase,
    val fc: Double,
    val tendanceParMin: Double,
    val tMs: Long,
)

fun etatDepuisJson(texte: String): EtatRecu? = try {
    val o = JSONObject(texte)
    EtatRecu(
        niveau = o.optDouble("niveau", 0.0),
        pourcentage = o.optInt("pourcentage", 0),
        contrainte = o.optDouble("contrainte", 0.0),
        phase = if (o.optString("phase") == "SOMMEIL") Phase.SOMMEIL else Phase.EVEIL,
        fc = o.optDouble("fc", 0.0),
        tendanceParMin = o.optDouble("tendance", 0.0),
        tMs = o.optLong("t", 0L),
    )
} catch (e: Exception) {
    null
}
