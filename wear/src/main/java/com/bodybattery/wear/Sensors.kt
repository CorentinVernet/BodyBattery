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
 * Watch data sources, in a frugal version.
 *
 * Written and tested on a Galaxy Watch 7 running Wear OS 5, but nothing here is
 * specific to that model: Health Services and the accelerometer are standard.
 *
 * What Wear OS actually exposes (verified in the sources of
 * `health-services-client` 1.1.0):
 *
 *  - **Heart rate**: `DataType.HEART_RATE_BPM`. Health Services manages the PPG
 *    sensor rate itself: it is the least expensive source.
 *  - **Movement**: Android accelerometer, read directly. Health Services does
 *    not expose it, and yet this is the sensor that carries the drain.
 *
 * ## What changed for the watch battery
 *
 * The first version left the accelerometer at ~50 Hz **permanently**: it
 * drained the watch. It is now read in **bursts** — 40 s of sampling every
 * 10 min, at 10 Hz — then **switched off**. That divides the sensor's power
 * draw by more than 70, while still giving a representative activity reading.
 *
 * What is **not** accessible: HRV (rmssd) and sleep stages. They are produced by
 * Samsung Health and never leave its sandbox.
 */
class Sensors(private val context: Context) {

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
     * Last availability reported by Health Services.
     *
     * Used to explain the lack of heart rate on screen:
     * `UNAVAILABLE_DEVICE_OFF_BODY` means the watch is not worn, which is not a
     * failure.
     */
    @Volatile var disponibiliteFc: String = ""

    private var fcCallback: MeasureCallback? = null
    private var pasCallback: MeasureCallback? = null
    private var accel: Sensor? = null
    private var accelListener: SensorEventListener? = null

    /** Consumer for heart-rate samples, kept so sampling can be turned on and off. */
    private var fcHandler: ((Double) -> Unit)? = null

    /**
     * Last moment a **plausible** heart-rate sample was received.
     *
     * A sample can only be measured on the wrist, so this is the ground truth for
     * "the watch is worn". The Health Services availability flag must not be
     * trusted on its own: it reports `UNAVAILABLE_DEVICE_OFF_BODY` for a moment
     * while the optical sensor acquires a signal, which is how the phone journal
     * saw a worn watch (heart rate 62 bpm) as "not worn".
     */
    @Volatile private var derniereFcMs = 0L

    /** Accumulators for the burst under way. */
    private var somme = 0.0
    private var sommeCarres = 0.0
    private var nb = 0

    /**
     * Prepares the sensors without turning the optical heart-rate sensor on.
     *
     * Continuous heart rate is by far the most expensive thing this app can ask
     * for: keeping it on all night is what cost half the battery. Sampling is
     * driven by the collection bursts instead, through [beginHeartRate] and
     * [endHeartRate], which brings the duty cycle down to a few percent.
     */
    fun start(onFc: (Double) -> Unit, onPas: (Int) -> Unit) {
        fcHandler = onFc
        demarrerPas(onPas)
        accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }

    /** Turns heart-rate sampling on for the duration of a burst. */
    fun beginHeartRate() {
        if (fcCallback != null) return
        val handler = fcHandler ?: return
        demarrerFc(handler)
    }

    /** Turns heart-rate sampling off again. */
    fun endHeartRate() {
        val cb = fcCallback ?: return
        fcCallback = null
        try {
            measureClient.unregisterMeasureCallbackAsync(DataType.HEART_RATE_BPM, cb)
        } catch (e: Throwable) {
            Log.w(TAG, "HR unregistration failed: ${e.message}")
        }
    }

    /**
     * True when a plausible heart-rate sample arrived within [fenetreMs].
     *
     * The default window covers one collection burst plus margin: the watch
     * samples the optical sensor every few minutes, so an older value says
     * nothing about the present.
     */
    fun heartRateRecent(fenetreMs: Long = FC_MEMORY_MS): Boolean {
        val t = derniereFcMs
        return t > 0L && System.currentTimeMillis() - t <= fenetreMs
    }

    // ----------------------------------------------------------------- HR ----
    private fun demarrerFc(onFc: (Double) -> Unit) {
        val cb = object : MeasureCallback {
            override fun onRegistered() {
                fcDisponible = true
                Log.i(TAG, "HR: registered")
            }

            override fun onRegistrationFailed(throwable: Throwable) {
                fcDisponible = false
                Log.w(TAG, "HR refused: ${throwable.message}")
            }

            override fun onAvailabilityChanged(
                dataType: DeltaDataType<*, *>,
                availability: Availability,
            ) {
                disponibiliteFc = availability.toString()
                Log.d(TAG, "HR availability: $availability")
            }

            override fun onDataReceived(data: DataPointContainer) {
                for (p in data.getData(DataType.HEART_RATE_BPM)) {
                    val v = p.value
                    if (v > 20.0 && v < 220.0) {
                        fcDisponible = true
                        derniereFcMs = System.currentTimeMillis()
                        onFc(v)
                    }
                }
            }
        }
        fcCallback = cb
        try {
            measureClient.registerMeasureCallback(DataType.HEART_RATE_BPM, cb)
        } catch (e: Throwable) {
            Log.w(TAG, "HR registration failed: ${e.message}")
        }
    }

    // --------------------------------------------------------------- Steps ---
    private fun demarrerPas(onPas: (Int) -> Unit) {
        val cb = object : MeasureCallback {
            override fun onRegistered() {
                pasDisponible = true
            }

            override fun onRegistrationFailed(throwable: Throwable) {
                pasDisponible = false
                Log.w(TAG, "steps refused: ${throwable.message}")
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
            Log.w(TAG, "steps registration failed: ${e.message}")
        }
    }

    // ---------------------------------------------------------- Movement ----
    /**
     * One sampling burst: sensor switched on, then **switched off** at the end.
     *
     * @param dureeMs burst duration.
     * @param cadenceMicroS sampling period (10 Hz = 100,000 µs).
     * @param onFin receives the **standard deviation** of the acceleration
     *        magnitude, or a negative value if no reading was obtained.
     */
    fun burst(dureeMs: Long, cadenceMicroS: Int, onFin: (Double) -> Unit) {
        val capteur = accel ?: run {
            onFin(-1.0)
            return
        }
        // A burst that is already running is ignored: no stacking of sensors.
        // The caller must still receive an answer, because its callback is what
        // switches the optical sensor off again — returning silently here used to
        // leave heart-rate sampling on indefinitely, all night.
        if (accelListener != null) {
            Log.w(TAG, "burst already running, ignored")
            onFin(-1.0)
            return
        }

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
            Log.w(TAG, "accelerometer unavailable")
            onFin(-1.0)
            return
        }
        mouvementDisponible = true

        // The scheduled stop is what guarantees that no sensor stays on between
        // bursts.
        principal.postDelayed({
            try {
                sensorManager.unregisterListener(listener)
            } catch (_: Throwable) {
            }
            accelListener = null
            // Standard deviation, not mean: the mean for a motionless watch is
            // ~9.8 m/s² (gravity) and would saturate the strain at 100 permanently.
            val variance = if (nb > 1) {
                (sommeCarres / nb - (somme / nb) * (somme / nb)).coerceAtLeast(0.0)
            } else 0.0
            onFin(if (nb > 0) kotlin.math.sqrt(variance) else -1.0)
        }, dureeMs)
    }

    fun stop() {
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
            if (fcDisponible) add("HR")
            if (mouvementDisponible) add("movement")
        }
        return if (actifs.isEmpty()) "no sensor" else actifs.joinToString(" + ")
    }

    companion object {
        private const val TAG = "Sensors"

        /** How long a heart-rate sample keeps describing the present. */
        const val FC_MEMORY_MS = 5 * 60_000L
    }
}
