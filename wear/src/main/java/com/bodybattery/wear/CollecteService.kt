package com.bodybattery.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.bodybattery.core.Mesure
import com.bodybattery.core.Protocole
import com.bodybattery.core.etatDepuisJson
import com.bodybattery.core.versJson
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Collecte en continu sur la montre et envoi vers le téléphone.
 *
 * Agrégation : l'accéléromètre produit ~50 mesures par seconde, on résume donc
 * chaque fenêtre de 10 secondes en une [Mesure] :
 *
 *  - `activite` = **écart-type** de la norme d'accélération. Il vaut ~0,05 au
 *    repos et monte à 1-2 en marchant : c'est notre mesure de mouvement,
 *    insensible à l'orientation et à la gravité ;
 *  - `fc` = moyenne des fréquences cardiaques reçues pendant la fenêtre ;
 *  - `pas` = pas cumulés pendant la fenêtre.
 *
 * Le téléphone est cherché par **capacité déclarée** (`body_battery_phone`) et,
 * à défaut, par proximité. Les paquets partent par le Data Layer ; si le
 * téléphone est injoignable, ils sont mis en file et renvoyés dès qu'il
 * réapparaît — ce qui est signalé à l'écran, pour ne pas laisser l'utilisateur
 * devant un « en attente » muet.
 */
class CollecteService : WearableListenerService() {

    private lateinit var capteurs: Capteurs
    private lateinit var executeur: ScheduledExecutorService

    // --- accumulateurs de la fenêtre en cours ---
    private val verrou = Any()
    private var sommeFc = 0.0
    private var nbFc = 0
    private var derniereFc = 0.0
    private var pasFenetre = 0
    private var activiteCourante = -1.0

    private val file = ArrayDeque<Mesure>()
    private val enCoursEnvoi = AtomicBoolean(false)
    private var paquetsEnvoyes = 0L
    private var paquetsHorsLigne = 0L
    private var sequence = 0L
    private var accusésRecus = 0L

    /** Vrai tant que le serveur Wi-Fi du téléphone répond. */
    @Volatile private var wifiDisponible = false

    /** Adresse du serveur du téléphone, apprise par DNS-SD ou par le Data Layer. */
    @Volatile private var adresse: com.bodybattery.core.AdresseTelephone? = null

    /** Découverte DNS-SD du téléphone sur le réseau local. */
    private var decouverte: DecouverteTelephone? = null

    override fun onCreate() {
        super.onCreate()
        capteurs = Capteurs(this)
        executeur = Executors.newSingleThreadScheduledExecutor()
        demarrerPremierPlan()

        // La FC est gérée par Health Services : lui seul décide de la cadence du
        // capteur optique, c'est le canal le moins coûteux.
        capteurs.demarrer(
            onFc = { fc -> synchronized(verrou) { sommeFc += fc; nbFc++; derniereFc = fc } },
            onPas = { n -> synchronized(verrou) { pasFenetre += n } },
        )

        // Le mouvement n'est PAS lu en continu. Une rafale courte et répétée donne
        // une jauge réactive sans vider la montre : l'accéléromètre à 10 Hz ne
        // coûte presque rien, c'est le fait de le laisser allumé en permanence
        // qui coûtait cher.
        executeur.scheduleAtFixedRate({ rafaleMouvement() }, 3, CADENCE_RAFALE_S, TimeUnit.SECONDS)

        // Publication régulière : la FC évolue vite, on l'envoie donc souvent
        // même quand la dernière rafale de mouvement date de quelques minutes.
        executeur.scheduleAtFixedRate({ publierFenetre() }, PERIODE_ENVOI_S, PERIODE_ENVOI_S, TimeUnit.SECONDS)

        // Découverte du téléphone sur le réseau local (DNS-SD) : c'est ce qui
        // remplace toute adresse codée en dur. Relancée régulièrement, car un
        // renouvellement de bail DHCP suffit à changer l'adresse.
        decouverte = DecouverteTelephone(this) { trouvee ->
            val changement = adresse == null || adresse?.ip != trouvee.ip
            adresse = trouvee
            EtatMontre.dernierCanal = "Wi-Fi"
            EtatMontre.dernierMessage = "téléphone trouvé : ${trouvee.ip}:${trouvee.port}"
            if (changement) executeur.execute { envoyerFile() }
        }
        decouverte?.demarrer()
        executeur.scheduleAtFixedRate({
            // La découverte s'arrête parfois seule : on la relance.
            decouverte?.demarrer()
        }, 30, 120, TimeUnit.SECONDS)

        // Le Data Layer reste un canal d'amorçage : s'il fonctionne, il évite
        // d'attendre la découverte réseau.
        chercherAdressePubliee()

        try {
            Wearable.getCapabilityClient(this).addListener(
                { info: CapabilityInfo -> surTelephoneTrouve("capacité ${info.nodes.size} noeud(s)") },
                CAPACITE_TELEPHONE,
            )
        } catch (e: Exception) {
            Log.w(TAG, "écoute de capacité impossible : ${e.message}")
        }
        EtatMontre.collecteEnCours = true
        Log.i(TAG, "collecte démarrée (rafales de ${DUREE_RAFALE_S}s toutes les ${CADENCE_RAFALE_S/60} min)")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    /** Dernière disponibilité du capteur cardiaque, pour l'écran. */
    fun disponibiliteFc(): String = capteurs.disponibiliteFc

    /** Une rafale d'accéléromètre : capteur allumé, mesure, puis coupé. */
    private fun rafaleMouvement() {
        capteurs.rafale(
            dureeMs = DUREE_RAFALE_S * 1000L,
            cadenceMicroS = 100_000,           // 10 Hz : largement assez
        ) { moyenne ->
            if (moyenne >= 0.0) {
                synchronized(verrou) { activiteCourante = moyenne }
                majNotification()
                // On publie dès la fin de la rafale : sans cela, la première
                // mesure attendrait le prochain cycle et la jauge semblerait
                // figée au démarrage.
                executeur.execute { publierFenetre() }
            }
        }
    }

    override fun onPeerConnected(node: Node) {
        EtatMontre.dernierMessage = "téléphone connecté (${node.displayName})"
        Log.i(TAG, "pair connecté : ${node.displayName} / ${node.id}")
        executeur.execute { envoyerFile() }
    }

    override fun onPeerDisconnected(node: Node) {
        EtatMontre.dernierMessage = "téléphone déconnecté"
        Log.i(TAG, "pair déconnecté : ${node.displayName}")
    }

    private fun surTelephoneTrouve(detail: String) {
        EtatMontre.dernierMessage = detail
        executeur.execute { envoyerFile() }
    }

    /**
     * Une fenêtre écoulée : on résume, on met en file, on tente l'envoi.
     *
     * Le mouvement vient de la dernière rafale ([activiteCourante]) et non d'un
     * flux continu : c'est ce qui rend la collecte acceptable pour la batterie.
     */
    private fun publierFenetre() {
        // On retient l'état du capteur cardiaque pour pouvoir l'expliquer à
        // l'écran : « montre non portée » n'est pas la même chose que « panne ».
        EtatMontre.montreNonPortee =
            capteurs.disponibiliteFc.contains("OFF_BODY", ignoreCase = true)

        val mesure: Mesure? = synchronized(verrou) {
            if (activiteCourante < 0.0 && nbFc == 0 && pasFenetre == 0) {
                null
            } else {
                val m = Mesure(
                    tHorlogeMontre = System.currentTimeMillis(),
                    fc = if (nbFc > 0) sommeFc / nbFc else derniereFc,
                    rr = emptyList(),          // non exposé par Wear OS
                    activite = activiteCourante.coerceAtLeast(0.0),
                    pas = pasFenetre,
                    dureeS = PERIODE_ENVOI_S.toDouble(),
                    montrePortee = !capteurs.disponibiliteFc
                        .contains("OFF_BODY", ignoreCase = true),
                )
                sommeFc = 0.0
                nbFc = 0
                pasFenetre = 0
                m
            }
        }
        if (mesure == null) {
            Log.d(TAG, "fenêtre vide : aucune rafale, FC ni pas reçus")
            return
        }
        Log.d(TAG, "fenêtre : fc=%.1f act=%.3f pas=%d".format(mesure.fc, mesure.activite, mesure.pas))

        synchronized(file) {
            file.addLast(mesure)
            while (file.size > 60) file.removeFirst()
        }
        envoyerFile()
        majNotification(mesure)
    }

    /**
     * Envoie la file au téléphone.
     *
     * Deux voies, dans l'ordre :
     *
     *  1. **HTTP direct** sur le réseau local, si le téléphone a publié son
     *     adresse. C'est la voie fiable et immédiate, et la réponse du serveur
     *     contient l'état de la jauge ;
     *  2. **Data Layer** (`DataClient`) en secours, qui n'a pas voulu livrer
     *     dans ce sens sur ce couple d'appareils mais ne coûte rien à tenter.
     *
     * Le Data Layer sert surtout de canal d'amorçage : c'est par lui qu'on
     * apprend l'adresse du téléphone, et dans ce sens-là il fonctionne.
     */
    private fun envoyerFile() {
        if (!enCoursEnvoi.compareAndSet(false, true)) return

        val lot = synchronized(file) {
            val l = file.toList()
            file.clear()
            l
        }
        if (lot.isEmpty()) {
            EtatMontre.dernierMessage = "rien à envoyer"
            enCoursEnvoi.set(false)
            return
        }

        val cible = adresse ?: run {
            // Aucun serveur connu : on ne peut pas poster, on garde en file et on
            // laisse la découverte ou le prochain cycle trouver le téléphone.
            EtatMontre.dernierMessage = "téléphone pas encore trouvé, ${tailleFile()} en attente"
            synchronized(file) { lot.forEach { file.addLast(it) } }
            enCoursEnvoi.set(false)
            return
        }
        envoyerEnHttp(cible, lot)
    }

    /**
     * Repli quand aucun réseau local n'est disponible.
     *
     * C'est le cas dès qu'on sort de chez soi en 5G : la montre et le téléphone
     * ne partagent plus de Wi-Fi. On écrit alors les mesures dans le **Data
     * Layer**, qui circule par Bluetooth — le canal qui reste disponible
     * partout. Le téléphone les relit périodiquement ; si ce canal ne livre pas
     * (voir README), les mesures restent en file et repartiront en HTTP au
     * prochain retour sur le réseau.
     */
    private fun envoyerParDataLayer(lot: List<Mesure>) {
        try {
            val client = Wearable.getDataClient(this)
            var restants = lot.size
            var echecs = 0
            lot.forEach { m ->
                val seq = ++sequence
                val requete = PutDataRequest
                    .createWithAutoAppendedId(Protocole.PREFIXE_MESURE)
                    .setData(m.versJson(seq).toByteArray())
                client.putDataItem(requete)
                    .addOnSuccessListener {
                        paquetsHorsLigne++
                        EtatMontre.majHorsLigne(paquetsHorsLigne)
                        if (--restants == 0) {
                            EtatMontre.dernierCanal = "Bluetooth"
                            EtatMontre.dernierMessage =
                                "hors Wi-Fi : ${tailleFile()} en attente, ${paquetsHorsLigne} par Bluetooth"
                            enCoursEnvoi.set(false)
                        }
                    }
                    .addOnFailureListener { e ->
                        echecs++
                        Log.w(TAG, "Data Layer refusé : ${e.message}")
                        synchronized(file) { file.addLast(m) }
                        if (--restants == 0) {
                            EtatMontre.dernierMessage = "aucun canal disponible, ${tailleFile()} en attente"
                            enCoursEnvoi.set(false)
                        }
                    }
            }
        } catch (e: Exception) {
            Log.w(TAG, "repli Data Layer impossible : ${e.message}")
            synchronized(file) { lot.forEach { file.addLast(it) } }
            EtatMontre.dernierMessage = "aucun canal disponible"
            enCoursEnvoi.set(false)
        }
    }

    /**
     * Demande au téléphone de publier l'adresse de son serveur.
     *
     * On utilise `MessageClient` parce que c'est le sens qui fonctionne de
     * façon fiable sur ce couple d'appareils : le téléphone est éveillé quand
     * l'app est ouverte, et il répond en republiant son adresse.
     */
    private fun demanderAdresse() {
        if (adresse != null) return
        try {
            val messages = Wearable.getMessageClient(this)
            Wearable.getNodeClient(this).connectedNodes
                .addOnSuccessListener { noeuds ->
                    noeuds.filter { it.isNearby }.forEach { noeud ->
                        messages.sendMessage(
                            noeud.id,
                            Protocole.CHEMIN_DEMANDE_ADRESSE,
                            ByteArray(0),
                        )
                    }
                    if (noeuds.none { it.isNearby }) {
                        EtatMontre.dernierMessage = "aucun téléphone joignable"
                    }
                }
                .addOnFailureListener {
                    Log.w(TAG, "demande d'adresse : ${it.message}")
                }
        } catch (e: Exception) {
            Log.w(TAG, "demande d'adresse impossible : ${e.message}")
        }
    }

    /** POST HTTP d'un lot de mesures ; la réponse met à jour la jauge affichée. */
    private fun envoyerEnHttp(
        cible: com.bodybattery.core.AdresseTelephone,
        lot: List<Mesure>,
    ) {
        var reussis = 0
        var echecs = 0
        for (m in lot) {
            try {
                val url = java.net.URL("http://${cible.ip}:${cible.port}/mesure")
                val conn = url.openConnection() as java.net.HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.connectTimeout = 5_000
                    conn.readTimeout = 5_000
                    conn.setRequestProperty("Content-Type", "application/json")
                    val corps = m.versJson(++sequence).toByteArray()
                    conn.setFixedLengthStreamingMode(corps.size)
                    conn.outputStream.use { it.write(corps) }

                    val code = conn.responseCode
                    if (code == 200) {
                        reussis++
                        paquetsEnvoyes++
                        EtatMontre.majEnvoi(paquetsEnvoyes)
                        // La réponse contient l'état : plus besoin d'attendre un
                        // message de retour.
                        conn.inputStream.bufferedReader().use { lecteur ->
                            val texte = lecteur.readText()
                            com.bodybattery.core.etatDepuisJson(texte)?.let {
                                EtatMontre.majEtat(it)
                            }
                        }
                    } else {
                        echecs++
                        Log.w(TAG, "HTTP $code pour une mesure")
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                echecs++
                Log.w(TAG, "POST impossible : ${e.message}")
            }
        }
        if (reussis > 0) {
            // Cumul, et non le seul dernier lot : c'est ce total qui est affiché.
            accusésRecus += reussis
            EtatMontre.majAccuses(accusésRecus)
        }

        when {
            // Tout est passé : le Wi-Fi est disponible, on le note pour éviter
            // de retenter le Data Layer pendant des heures.
            echecs == 0 -> {
                wifiDisponible = true
                EtatMontre.dernierCanal = "Wi-Fi"
                EtatMontre.dernierMessage = "$reussis reçues par Wi-Fi"
                enCoursEnvoi.set(false)
            }
            // Aucun n'est passé : on est probablement sorti du réseau local.
            // On bascule sur le Data Layer (Bluetooth), disponible partout.
            reussis == 0 -> {
                wifiDisponible = false
                Log.i(TAG, "Wi-Fi indisponible, bascule sur le Data Layer")
                envoyerParDataLayer(lot)
            }
            // Cas mixte : on garde ce qui reste pour le prochain cycle.
            else -> {
                synchronized(file) { lot.takeLast(echecs).forEach { file.addLast(it) } }
                EtatMontre.dernierMessage = "$reussis par Wi-Fi, $echecs en attente"
                enCoursEnvoi.set(false)
            }
        }
    }

    private fun tailleFile(): Int = synchronized(file) { file.size }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != Protocole.CHEMIN_ETAT) return
        val e = etatDepuisJson(String(event.data))
        if (e != null) {
            EtatMontre.majEtat(e)
            EtatMontre.dernierMessage = "état reçu : ${e.pourcentage} %"
            Log.d(TAG, "état reçu du téléphone : ${e.pourcentage} %")
        }
    }

    /**
     * Le téléphone efface les éléments après les avoir lus : c'est notre accusé
     * de réception. Le compter permet de distinguer « envoyé » de « reçu », ce
     * que le succès d'un envoi ne dit pas.
     *
     * On y lit aussi l'adresse publiée par le téléphone, qui ouvre le canal HTTP.
     */
    override fun onDataChanged(events: com.google.android.gms.wearable.DataEventBuffer) {
        var effaces = 0
        for (event in events) {
            if (event.type == com.google.android.gms.wearable.DataEvent.TYPE_DELETED &&
                Protocole.estCheminMesure(event.dataItem.uri.path)
            ) {
                effaces++
            }
            if (event.type == com.google.android.gms.wearable.DataEvent.TYPE_CHANGED &&
                event.dataItem.uri.path == Protocole.CHEMIN_ADRESSE
            ) {
                val texte = event.dataItem.data?.let { String(it) }
                val nouvelle = texte?.let { com.bodybattery.core.adresseDepuisJson(it) }
                if (nouvelle != null && nouvelle != adresse) {
                    adresse = nouvelle
                    EtatMontre.dernierMessage = "téléphone à ${nouvelle.ip}:${nouvelle.port}"
                    Log.i(TAG, "adresse du téléphone reçue : ${nouvelle.ip}:${nouvelle.port}")
                    executeur.execute { envoyerFile() }
                }
            }
        }
        if (effaces > 0) {
            accusésRecus += effaces
            EtatMontre.majAccuses(accusésRecus)
            Log.d(TAG, "téléphone a consommé $effaces mesure(s)")
        }
    }

    /**
     * Au démarrage, on relit l'adresse du téléphone déjà publiée : sans cela il
     * faudrait attendre la prochaine publication (jusqu'à 30 s) avant le premier
     * envoi HTTP.
     */
    private fun chercherAdressePubliee() {
        try {
            Wearable.getDataClient(this).dataItems
                .addOnSuccessListener { elements ->
                    for (element in elements) {
                        if (element.uri.path != Protocole.CHEMIN_ADRESSE) continue
                        val texte = element.data?.let { String(it) } ?: continue
                        val a = com.bodybattery.core.adresseDepuisJson(texte)
                        if (a != null) {
                            adresse = a
                            EtatMontre.dernierMessage = "téléphone à ${a.ip}:${a.port}"
                            Log.i(TAG, "adresse trouvée : ${a.ip}:${a.port}")
                        }
                    }
                }
                .addOnFailureListener { Log.w(TAG, "lecture adresse : ${it.message}") }
        } catch (e: Exception) {
            Log.w(TAG, "lecture adresse impossible : ${e.message}")
        }
    }

    // ------------------------------------------------------------ premier plan
    private fun demarrerPremierPlan() {
        val canal = "body_battery_wear"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(canal) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        canal,
                        getString(R.string.canal_notification),
                        NotificationManager.IMPORTANCE_LOW,
                    )
                )
            }
        }
        // Le système peut démarrer ce service pour livrer un message Wear alors
        // que l'app est en arrière-plan ; la promotion est alors refusée. On ne
        // fait pas échouer le service pour autant.
        try {
            startForeground(ID_NOTIFICATION, construireNotification("Collecte en cours…"))
        } catch (e: Exception) {
            Log.w(TAG, "service de premier plan refusé (${e.javaClass.simpleName})")
        }
    }

    private fun construireNotification(texte: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, WatchActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, "body_battery_wear")
            .setContentTitle(getString(R.string.app_name))
            .setContentText(texte)
            .setSmallIcon(R.drawable.ic_batterie)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    /**
     * La notification n'est mise à jour qu'à chaque envoi (toutes les 5 min).
     * La rafraîchir toutes les 10 s réveillait l'écran et coûtait cher.
     */
    private fun majNotification(m: Mesure) {
        try {
            val fcTxt = if (m.fc > 0) "FC ${m.fc.toInt()}" else "FC --"
            getSystemService(NotificationManager::class.java)
                .notify(ID_NOTIFICATION, construireNotification("$fcTxt · ${tailleFile()} en attente"))
        } catch (_: Exception) {
        }
    }

    /** Mise à jour légère, sans détail de file : une fois par rafale. */
    private fun majNotification() {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(ID_NOTIFICATION, construireNotification("Mesure en cours"))
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ veille
    // Aucun wake lock n'est pris. L'ancienne version en posait un de 12 h : c'est
    // ce qui empêchait la montre de dormir et vidait sa batterie. Le service de
    // premier plan suffit à rester vivant ; les rafales s'exécutent quand le
    // processeur est réveillé par l'alarme du planificateur.

    override fun onDestroy() {
        EtatMontre.collecteEnCours = false
        try {
            capteurs.arreter()
        } catch (_: Exception) {
        }
        try {
            decouverte?.arreter()
        } catch (_: Exception) {
        }
        executeur.shutdownNow()
        Log.i(TAG, "collecte arrêtée")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CollecteService"

        /**
         * Durée d'une rafale d'accéléromètre.
         *
         * 30 s à 10 Hz : assez pour une moyenne stable, assez court pour ne pas
         * peser sur la batterie.
         */
        const val DUREE_RAFALE_S = 30L

        /**
         * Écart entre deux rafales : 3 minutes.
         *
         * Compromis entre réactivité et autonomie. C'est le capteur qu'il faut
         * espacer, pas l'envoi : une rafale ne dure que 30 s sur 180, soit 17 %
         * du temps, à une cadence très basse.
         */
        const val CADENCE_RAFALE_S = 180L

        /**
         * Écart entre deux envois au téléphone : 30 s.
         *
         * Un POST HTTP de quelques dizaines d'octets coûte infiniment moins que
         * le capteur optique ou l'accéléromètre. La FC évolue vite : l'envoyer
         * souvent garde la jauge vivante.
         */
        const val PERIODE_ENVOI_S = 30L

        /**
         * Capacité que l'app téléphone déclare pour être trouvée sans dépendre
         * de la proximité Bluetooth.
         */
        const val CAPACITE_TELEPHONE = "body_battery_phone"

        const val ID_NOTIFICATION = 7
    }
}
