package com.bodybattery.wear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import androidx.health.services.client.HealthServices
import androidx.health.services.client.MeasureCallback
import androidx.health.services.client.MeasureClient
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DeltaDataType
import androidx.health.services.client.data.IntervalDataPoint

/**
 * Sources de données de la montre, en version économe.
 *
 * Écrit et testé sur une Galaxy Watch 7 sous Wear OS 5, mais rien n'est
 * spécifique à ce modèle : Health Services et l'accéléromètre sont standards.
 *
 * Ce que Wear OS expose réellement (vérifié dans les sources de
 * `health-services-client` 1.1.0) :
 *
 *  - **Fréquence cardiaque** : `DataType.HEART_RATE_BPM`. Health Services gère
 *    lui-même la cadence du capteur PPG : c'est la source la moins coûteuse.
 *  - **Mouvement** : capteur d'accélération Android, lu directement. Health
 *    Services ne l'expose pas, et c'est pourtant lui qui porte la décharge.
 *
 * ## Ce qui a changé pour la batterie de la montre
 *
 * La première version laissait l'accéléromètre à ~50 Hz **en permanence** : il
 * a vidé la montre. Il est maintenant lu en **rafales** — 40 s d'échantillonnage
 * toutes les 10 min, à 10 Hz — puis **coupé**. Cela divise la consommation du
 * capteur par plus de 70, tout en gardant une mesure d'activité représentative.
 *
 * Ce qui **n'est pas** accessible : la VFC (rmssd) et les stades de sommeil.
 * Ils sont produits par Samsung Health et ne sortent pas de son bac à sable.
 */
class Capteurs(private val context: Context) {

    private val measureClient: MeasureClient by lazy {
        HealthServices.getClient(context).measureClient
    }
    private val sensorManager by lazy {
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }
    private val principal = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile var fcDisponible = false; private set
    @Volatile var pasDisponible = false; private set
    @Volatile var mouvementDisponible = false; private set

    /**
     * Dernière disponibilité rapportée par Health Services.
     *
     * Sert à expliquer l'absence de FC à l'écran : `UNAVAILABLE_DEVICE_OFF_BODY`
     * signifie que la montre n'est pas portée, ce qui n'est pas une panne.
     */
    @Volatile var disponibiliteFc: String = ""

    private var fcCallback: MeasureCallback? = null
    private var pasCallback: MeasureCallback? = null
    private var accel: Sensor? = null
    private var accelListener: SensorEventListener? = null

    /** Accumulateurs de la rafale en cours. */
    private var somme = 0.0
    private var sommeCarres = 0.0
    private var nb = 0

    fun demarrer(onFc: (Double) -> Unit, onPas: (Int) -> Unit) {
        demarrerFc(onFc)
        demarrerPas(onPas)
        accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }

    // ---------------------------------------------------------------- FC ----
    private fun demarrerFc(onFc: (Double) -> Unit) {
        val cb = object : MeasureCallback {
            override fun onRegistered() {
                fcDisponible = true
                Log.i(TAG, "FC : enregistrée")
            }

            override fun onRegistrationFailed(throwable: Throwable) {
                fcDisponible = false
                Log.w(TAG, "FC refusée : ${throwable.message}")
            }

            override fun onAvailabilityChanged(
                dataType: DeltaDataType<*, *>,
                availability: Availability,
            ) {
                disponibiliteFc = availability.toString()
                Log.d(TAG, "FC disponibilité : $availability")
            }

            override fun onDataReceived(data: DataPointContainer) {
                for (p in data.getData(DataType.HEART_RATE_BPM)) {
                    val v = p.value
                    if (v > 20.0 && v < 220.0) {
                        fcDisponible = true
                        onFc(v)
                    }
                }
            }
        }
        fcCallback = cb
        try {
            measureClient.registerMeasureCallback(DataType.HEART_RATE_BPM, cb)
        } catch (e: Throwable) {
            Log.w(TAG, "enregistrement FC impossible : ${e.message}")
        }
    }

    // --------------------------------------------------------------- Pas ----
    private fun demarrerPas(onPas: (Int) -> Unit) {
        val cb = object : MeasureCallback {
            override fun onRegistered() {
                pasDisponible = true
            }

            override fun onRegistrationFailed(throwable: Throwable) {
                pasDisponible = false
                Log.w(TAG, "pas refusés : ${throwable.message}")
            }

            override fun onAvailabilityChanged(
                dataType: DeltaDataType<*, *>,
                availability: Availability,
            ) = Unit

            override fun onDataReceived(data: DataPointContainer) {
                for (p: IntervalDataPoint<Long> in data.getData(DataType.STEPS)) {
                    val n = p.value.toInt()
                    if (n > 0) {
                        pasDisponible = true
                        onPas(n)
                    }
                }
            }
        }
        pasCallback = cb
        try {
            measureClient.registerMeasureCallback(DataType.STEPS, cb)
        } catch (e: Throwable) {
            Log.w(TAG, "enregistrement des pas impossible : ${e.message}")
        }
    }

    // ---------------------------------------------------------- Mouvement ---
    /**
     * Une rafale d'échantillonnage : capteur allumé, puis **coupé** à la fin.
     *
     * @param dureeMs durée de la rafale.
     * @param cadenceMicroS période d'échantillonnage (10 Hz = 100 000 µs).
     * @param onFin reçoit l'**écart-type** de la norme d'accélération, ou une
     *        valeur négative si aucune mesure n'a été obtenue.
     */
    fun rafale(dureeMs: Long, cadenceMicroS: Int, onFin: (Double) -> Unit) {
        val capteur = accel ?: run {
            onFin(-1.0)
            return
        }
        // Une rafale déjà en cours est ignorée : pas d'empilement de capteurs.
        if (accelListener != null) return

        somme = 0.0
        sommeCarres = 0.0
        nb = 0

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val m = kotlin.math.sqrt((x * x + y * y + z * z).toDouble())
                somme += m
                sommeCarres += m * m
                nb++
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        accelListener = listener
        val ok = sensorManager.registerListener(listener, capteur, cadenceMicroS, 0)
        if (!ok) {
            accelListener = null
            Log.w(TAG, "accéléromètre indisponible")
            onFin(-1.0)
            return
        }
        mouvementDisponible = true

        // L'arrêt programmé est ce qui garantit qu'aucun capteur ne reste
        // allumé entre deux rafales.
        principal.postDelayed({
            try {
                sensorManager.unregisterListener(listener)
            } catch (_: Throwable) {
            }
            accelListener = null
            // Écart-type, et non moyenne : la moyenne d'une montre immobile vaut
            // ~9,8 m/s² (gravité) et saturerait la contrainte à 100 en permanence.
            val variance = if (nb > 1) {
                (sommeCarres / nb - (somme / nb) * (somme / nb)).coerceAtLeast(0.0)
            } else 0.0
            onFin(if (nb > 0) kotlin.math.sqrt(variance) else -1.0)
        }, dureeMs)
    }

    fun arreter() {
        try {
            fcCallback?.let {
                measureClient.unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM, it)
            }
        } catch (_: Throwable) {
        }
        try {
            pasCallback?.let {
                measureClient.unregisterMeasureCallbackAsync(DataType.STEPS, it)
            }
        } catch (_: Throwable) {
        }
        accelListener?.let {
            try {
                sensorManager.unregisterListener(it)
            } catch (_: Throwable) {
            }
        }
        accelListener = null
    }

    fun resume(): String {
        val actifs = buildList {
            if (fcDisponible) add("FC")
            if (mouvementDisponible) add("mouvement")
        }
        return if (actifs.isEmpty()) "aucun capteur" else actifs.joinToString(" + ")
    }

    companion object {
        private const val TAG = "Capteurs"
    }
}