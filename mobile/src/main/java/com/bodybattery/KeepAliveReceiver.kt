package com.bodybattery

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Keeps the background service alive.
 *
 * A foreground service started from an activity is not guaranteed to survive:
 * phone manufacturers kill background processes to save power, and the service
 * was found dead after a night, which meant the watch collected readings nobody
 * received. `START_STICKY` alone is not enough.
 *
 * A repeating alarm therefore checks every 15 minutes and restarts the service
 * when it is not running. The alarm is rescheduled from the service itself, from
 * [BootReceiver], and after an app update.
 */
class KeepAliveReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "keep-alive tick (action=${intent.action})")
        start(context)
        schedule(context)
    }

    companion object {
        private const val TAG = "KeepAlive"

        /** How often the service is checked. */
        private const val INTERVAL_MS = 15 * 60 * 1000L

        private const val REQUEST_CODE = 1001

        /** Schedules the repeating check. Safe to call repeatedly. */
        fun schedule(context: Context) {
            val alarms = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: return
            val intent = Intent(context, KeepAliveReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val first = System.currentTimeMillis() + INTERVAL_MS
            try {
                alarms.setInexactRepeating(
                    AlarmManager.RTC_WAKEUP,
                    first,
                    INTERVAL_MS,
                    pending,
                )
            } catch (e: Exception) {
                Log.w(TAG, "could not schedule the alarm: ${e.message}")
            }
        }

        /** Cancels the repeating check. */
        fun cancel(context: Context) {
            val alarms = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: return
            val intent = Intent(context, KeepAliveReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            alarms.cancel(pending)
        }

        /** Starts the service, ignoring a refusal to promote it to foreground. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, BatteryService::class.java),
                )
            } catch (e: Exception) {
                // On Android 12+ a background start can be refused. The next
                // tick, or opening the app, will start it — but the person has
                // to be able to see that it happened.
                Log.w(TAG, "service start refused: ${e.message}")
                Journal.initialise(context)
                Journal.log(
                    context.getString(R.string.journal_service_start_refused),
                    "service start refused: ${e.javaClass.simpleName}: ${e.message}",
                )
            }
        }

        /** Asks the system to leave the app alone when optimising battery. */
        fun requestExemption(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            val power = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                ?: return
            if (power.isIgnoringBatteryOptimizations(context.packageName)) return
            try {
                val intent = Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                )
                intent.data = android.net.Uri.parse("package:${context.packageName}")
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.w(TAG, "battery exemption request refused: ${e.message}")
            }
        }
    }
}