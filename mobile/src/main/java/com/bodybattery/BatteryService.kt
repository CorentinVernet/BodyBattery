package com.bodybattery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.bodybattery.core.Mesure
import com.bodybattery.core.Protocole
import com.bodybattery.core.etatVersJson
import com.bodybattery.core.mesureDepuisJson
import com.bodybattery.core.sequenceDepuisJson
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Reçoit les mesures de la montre et met à jour la jauge.
 *
 * Le service tourne en tâche de fond pour que la batterie continue de se
 * calculer quand l'app n'est pas à l'écran, et affiche une notification
 * discrète avec le pourcentage courant.
 */
class BatteryService : WearableListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var boucle: Job? = null

    /**
     * Écouteurs enregistrés à l'exécution, **en plus** de la déclaration du
     * service dans le manifeste.
     *
     * La déclaration dans le manifeste suffit normalement. Si la livraison ne
     * se fait pas, cet enregistrement explicite reçoit les données par une autre
     * voie et permet de savoir laquelle des deux fonctionne.
     */
    private val ecouteurData =
        com.google.android.gms.wearable.DataClient.OnDataChangedListener { evenements ->
            Log.i(TAG, "écouteur runtime : ${evenements.count} événement(s) de données")
            onDataChanged(evenements)
        }

    private val ecouteurMessage =
        com.google.android.gms.wearable.MessageClient.OnMessageReceivedListener { evenement ->
            Log.i(TAG, "écouteur runtime : message ${evenement.path}")
            onMessageReceived(evenement)
        }

    /**
     * Canal de secours : la montre poste ses mesures en HTTP sur le réseau
     * local. Utilisé quand le Data Layer ne livre pas.
     */
    private var serveur: ServeurMesures? = null
    private var tachePublicationIp: Job? = null

    /** Annonce DNS-SD du serveur, pour que la montre le trouve seule. */
    private var annonce: AnnonceNsd? = null

    private fun enregistrerEcouteurs() {
        try {
            val data = Wearable.getDataClient(this)
            data.addListener(ecouteurData)
                .addOnSuccessListener { Log.i(TAG, "écouteur DataClient enregistré") }
                .addOnFailureListener { Log.w(TAG, "écouteur DataClient refusé : ${it.message}") }
            Wearable.getMessageClient(this)
                .addListener(ecouteurMessage)
                .addOnSuccessListener { Log.i(TAG, "écouteur MessageClient enregistré") }
                .addOnFailureListener { Log.w(TAG, "écouteur MessageClient refusé : ${it.message}") }
        } catch (e: Exception) {
            Log.w(TAG, "enregistrement des écouteurs impossible : ${e.message}")
        }
    }

    private fun retirerEcouteurs() {
        try {
            Wearable.getDataClient(this).removeListener(ecouteurData)
            Wearable.getMessageClient(this).removeListener(ecouteurMessage)
        } catch (_: Exception) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        EtatPartage.initialiser(this)
        demarrerPremierPlan()
        declarerCapacite()
        enregistrerEcouteurs()
        demarrerServeurLocal()
        // Les éléments écrits pendant que l'app était fermée sont encore là.
        scope.launch {
            delay(1_500)
            rattraperElementsEnAttente()
        }
        boucle = scope.launch {
            var tours = 0
            while (true) {
                delay(10_000)
                tours++
                // Relire régulièrement les éléments écrits par la montre rend la
                // liaison indépendante de la livraison par le système : même si
                // l'événement n'arrive pas, la mesure finit par être lue.
                // Relecture toutes les 10 s : c'est ce qui fait fonctionner la liaison
                // hors Wi-Fi (la montre bascule sur le Data Layer Bluetooth).
                rattraperElementsEnAttente()
                EtatPartage.rafraichir()
                majNotification()
            }
        }
    }

    /**
     * Déclare la capacité « body_battery_phone » à l'exécution.
     *
     * Le fichier `res/values/wear.xml` la déclare déjà au démarrage du
     * processus, mais l'appel explicite garantit qu'elle est visible même si le
     * processus Play Services s'est initialisé avant.
     */
    private fun declarerCapacite() {
        try {
            Wearable.getCapabilityClient(this)
                .addLocalCapability(CAPACITE_TELEPHONE)
                .addOnSuccessListener { Log.i(TAG, "capacité $CAPACITE_TELEPHONE déclarée") }
                .addOnFailureListener {
                    // 4006 = DUPLICATE_CAPABILITY : le fichier `wear.xml` l'a déjà
                    // déclarée. Ce n'est pas une erreur.
                    if (it.message?.contains("DUPLICATE") == true) {
                        Log.i(TAG, "capacité $CAPACITE_TELEPHONE déjà déclarée")
                    } else {
                        Log.w(TAG, "capacité refusée : ${it.message}")
                    }
                }
        } catch (e: Exception) {
            Log.w(TAG, "capacité indisponible : ${e.message}")
        }
    }

    /**
     * Ouvre le serveur local et publie l'adresse du téléphone dans le Data
     * Layer, pour que la montre sache où poster.
     */
    private fun demarrerServeurLocal() {
        val s = ServeurMesures(
            onMesure = { mesure ->
                EtatPartage.surMesure(mesure, System.currentTimeMillis())
                repondreAMontre()
                majNotification()
            },
            etatCourant = {
                EtatPartage.etat?.let { etatVersJson(it) } ?: """{"erreur":"pas encore d'état"}"""
            },
        )
        serveur = s
        s.demarrer()

        // Annonce DNS-SD : c'est ce qui permet à la montre de trouver le
        // téléphone, et sur quel port, sans qu'aucune adresse soit configurée.
        annonce = AnnonceNsd(this)
        annonce?.demarrer(s.portEffectif)

        // On affiche l'adresse en clair sur l'écran principal : utile pour
        // diagnostiquer, et pour un test HTTP depuis un ordinateur.
        EtatPartage.adresseServeur =
            s.adresseLocale()?.let { "$it:${s.portEffectif}" } ?: ""
        EtatPartage.signaler("serveur local sur ${EtatPartage.adresseServeur}")

        // Publication répétée de l'adresse dans le Data Layer : canal
        // d'amorçage, quand il veut bien fonctionner.
        tachePublicationIp = scope.launch {
            while (true) {
                val ip = s.adresseLocale()
                if (ip != null) publierAdresse(ip, s.portEffectif)
                delay(30_000)
            }
        }
    }

    /** Écrit l'adresse du serveur dans le Data Layer, lu par la montre. */
    private fun publierAdresse(ip: String, port: Int) {
        if (port <= 0) return
        try {
            val charge = """{"ip":"$ip","port":$port}"""
            val requete = com.google.android.gms.wearable.PutDataRequest
                .create(Protocole.CHEMIN_ADRESSE)
                .setData(charge.toByteArray())
            Wearable.getDataClient(this).putDataItem(requete)
                .addOnSuccessListener {
                    Log.i(TAG, "adresse publiée : $ip:$port")
                }
                .addOnFailureListener {
                    Log.w(TAG, "publication de l'adresse refusée : ${it.message}")
                }
        } catch (e: Exception) {
            Log.w(TAG, "publication impossible : ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // WearableListenerService démarre aussi ce service pour les messages.
        // On ne surcharge pas onBind : sa liaison interne doit rester intacte.
        EtatPartage.initialiser(this)
        return START_STICKY
    }

    override fun onMessageReceived(event: MessageEvent) {
        EtatPartage.signaler("message ${event.path} reçu (${event.data.size} o)")
        Log.i(TAG, "message reçu : chemin=${event.path} (${event.data.size} octets) " +
            "de ${event.sourceNodeId}")
        try {
            // La montre demande où poster : on republie immédiatement.
            if (event.path == Protocole.CHEMIN_DEMANDE_ADRESSE) {
                serveur?.let { s -> s.adresseLocale()?.let { publierAdresse(it, s.portEffectif) } }
                return
            }
            if (event.path != Protocole.CHEMIN_MESURE) return
            val mesure: Mesure = mesureDepuisJson(String(event.data)) ?: run {
                Log.w(TAG, "message illisible (${event.data.size} octets)")
                return
            }
            EtatPartage.surMesure(mesure, System.currentTimeMillis())
            Log.i(TAG, "mesure intégrée (message) : fc=${mesure.fc}")
            repondreAMontre()
            majNotification()
        } catch (e: Exception) {
            Log.e(TAG, "traitement du message impossible", e)
        }
    }

    /** Appelé par le Data Layer quand la montre devient joignable. */
    override fun onPeerConnected(node: com.google.android.gms.wearable.Node) {
        Log.i(TAG, "montre connectée : ${node.displayName} / ${node.id}")
    }

    /**
     * Réception des mesures par le Data Layer.
     *
     * La montre écrit des éléments de données (pas des messages) : le système
     * les conserve et nous les livre même si l'app était fermée. C'est ce qui
     * rend la liaison fiable — un message, lui, se perd si personne n'écoute.
     */
    override fun onDataChanged(events: com.google.android.gms.wearable.DataEventBuffer) {
        val tous = events.toList()
        val aLire = tous
            .filter { it.type == com.google.android.gms.wearable.DataEvent.TYPE_CHANGED }
            .filter { Protocole.estCheminMesure(it.dataItem.uri.path) }
        Log.i(TAG, "onDataChanged : ${tous.size} événement(s), ${aLire.size} mesure(s)")
        if (aLire.isEmpty()) return
        val traites = traiterElements(aLire.map { it.dataItem }, "événement")
        if (traites > 0) {
            repondreAMontre()
            majNotification()
        }
    }

    /**
     * Relit puis **efface** les éléments en attente.
     *
     * L'effacement a deux rôles : il évite de retraiter les mêmes mesures au
     * prochain cycle, et il rend la livraison observable — un élément qui
     * disparaît après lecture prouve que le téléphone l'a bien reçu.
     *
     * Appelé toutes les 10 s : c'est aussi ce qui rend la liaison utilisable
     * **hors du Wi-Fi**, quand la montre bascule sur le Data Layer (Bluetooth).
     */
    private fun rattraperElementsEnAttente() {
        // Une requête déjà en cours : on ne l'empile pas, on attend la suivante.
        if (lectureEnCours.get()) return
        lectureEnCours.set(true)
        try {
            Wearable.getDataClient(this).dataItems
                .addOnSuccessListener { elements ->
                    lectureEnCours.set(false)
                    val liste = elements.toList()
                    val mesures = liste.filter { Protocole.estCheminMesure(it.uri.path) }
                    if (mesures.isEmpty()) {
                        // Aucune mesure en attente n'est pas une anomalie : c'est
                        // le cas normal quand la montre passe par le Wi-Fi, qui
                        // livre directement sans rien déposer dans le Data Layer.
                        Log.d(TAG, "Data Layer : ${liste.size} élément(s), aucune mesure")
                        return@addOnSuccessListener
                    }
                    val traites = traiterElements(mesures, "lecture")
                    if (traites > 0) {
                        EtatPartage.signaler("$traites mesure(s) reçue(s) par Bluetooth")
                        repondreAMontre()
                        majNotification()
                    }
                }
                .addOnFailureListener {
                    lectureEnCours.set(false)
                    Log.w(TAG, "lecture impossible : ${it.message}")
                    EtatPartage.signaler("lecture impossible : ${it.message}")
                }
        } catch (e: Exception) {
            lectureEnCours.set(false)
            Log.w(TAG, "lecture indisponible : ${e.message}")
            EtatPartage.signaler("Data Layer indisponible : ${e.message}")
        }
    }

    /** Empêche d'empiler les lectures du Data Layer. */
    private val lectureEnCours = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Traite les éléments dans l'ordre des séquences puis les efface.
     *
     * Le tri est essentiel : le Data Layer ne garantit pas l'ordre de
     * livraison, et intégrer une mesure ancienne après une récente ferait
     * reculer la jauge.
     */
    private fun traiterElements(
        elements: List<com.google.android.gms.wearable.DataItem>,
        origine: String,
    ): Int {
        val tries = elements.sortedBy { sequenceDepuisJson(String(it.data ?: ByteArray(0))) }
        val client = Wearable.getDataClient(this)
        var traites = 0
        for (element in tries) {
            val texte = element.data?.let { String(it) } ?: continue
            if (integrer(texte, origine)) traites++
            // Qu'il ait été retenu ou non, l'élément a été vu : on l'efface.
            client.deleteDataItems(element.uri)
                .addOnFailureListener { Log.w(TAG, "effacement impossible : ${it.message}") }
        }
        return traites
    }

    /**
     * Intègre un élément s'il est plus récent que le dernier traité.
     *
     * Le Data Layer ne conserve que le dernier élément par chemin : au
     * démarrage, le rattrapage peut relire une mesure déjà traitée. Le numéro de
     * séquence et la date d'envoi évitent de la compter deux fois.
     */
    private fun integrer(texte: String, origine: String): Boolean {
        val mesure = mesureDepuisJson(texte) ?: run {
            Log.w(TAG, "élément illisible (${texte.length} car.)")
            return false
        }
        val envoiMs = try {
            org.json.JSONObject(texte).optLong("t", 0L)
        } catch (e: Exception) {
            0L
        }
        if (envoiMs in 1..derniereMesureMs) {
            Log.d(TAG, "$origine : mesure déjà traitée (t=$envoiMs)")
            return false
        }
        derniereMesureMs = envoiMs
        EtatPartage.surMesure(mesure, System.currentTimeMillis())
        Log.i(TAG, "$origine : fc=${mesure.fc} act=%.2f -> %d %%"
            .format(mesure.activite, EtatPartage.etat?.pourcentage ?: 0))
        return true
    }

    private var derniereMesureMs = 0L

    /** Renvoie l'état à la montre : elle peut ainsi afficher la même jauge. */
    private fun repondreAMontre() {
        val e = EtatPartage.etat ?: return
        val charge = etatVersJson(e).toByteArray()
        val messages = Wearable.getMessageClient(this)
        Wearable.getNodeClient(this).connectedNodes
            .addOnSuccessListener { noeuds ->
                noeuds.filter { it.isNearby }.forEach { noeud ->
                    messages.sendMessage(noeud.id, Protocole.CHEMIN_ETAT, charge)
                        .addOnFailureListener { err ->
                            Log.w(TAG, "envoi état à la montre : ${err.message}")
                        }
                }
            }
            .addOnFailureListener { Log.w(TAG, "montres injoignables : ${it.message}") }
    }

    private fun demarrerPremierPlan() {
        val canal = "body_battery"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(canal) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        canal,
                        getString(R.string.canal_notification),
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply { description = getString(R.string.canal_notification_desc) }
                )
            }
        }
        // Le service peut être démarré par le système pour livrer un message
        // Wear alors que l'app est en arrière-plan ; Android refuse alors la
        // promotion en service de premier plan. Ce n'est pas fatal : le service
        // reste vivant assez longtemps pour traiter le message.
        try {
            startForeground(ID_NOTIFICATION, construireNotification())
        } catch (e: Exception) {
            Log.w(TAG, "service de premier plan refusé (${e.javaClass.simpleName}) ; " +
                "la réception continue tant que le service est vivant")
        }
    }

    private fun construireNotification(): Notification {
        val e = EtatPartage.etat
        val texte = if (e == null) {
            getString(R.string.en_attente_montre)
        } else {
            getString(R.string.notif_texte, e.pourcentage, descriptionCourte(e))
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, "body_battery")
            .setContentTitle(getString(R.string.app_name))
            .setContentText(texte)
            .setSmallIcon(R.drawable.ic_batterie)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    private fun descriptionCourte(e: com.bodybattery.core.EtatBatterie): String = when {
        !e.donneesRecues -> getString(R.string.mode_perime)
        e.phase == com.bodybattery.core.Phase.SOMMEIL -> getString(R.string.mode_sommeil)
        e.tendanceParMin >= 0 -> getString(R.string.mode_recharge)
        else -> getString(R.string.mode_decharge)
    }

    private fun majNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(ID_NOTIFICATION, construireNotification())
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        retirerEcouteurs()
        annonce?.arreter()
        serveur?.arreter()
        tachePublicationIp?.cancel()
        boucle?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "BatteryService"
        const val ID_NOTIFICATION = 42

        /** Doit correspondre à `CAPACITE_TELEPHONE` du module montre. */
        const val CAPACITE_TELEPHONE = "body_battery_phone"
    }
}
