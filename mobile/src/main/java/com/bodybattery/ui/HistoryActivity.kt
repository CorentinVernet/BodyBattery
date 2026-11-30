package com.bodybattery.ui

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import com.bodybattery.Backup
import com.bodybattery.HistoryStore
import com.bodybattery.Journal
import com.bodybattery.Preferences
import com.bodybattery.R
import com.bodybattery.core.DaySummary
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * The gauge over time: a curve for the chosen range, then the days one by one
 * with the night that ended each of them.
 *
 * The data comes from `HistoryStore`, which the service fills as readings
 * arrive. The screen is also where the person exports their data to a file of
 * their own: nothing leaves the phone without that gesture.
 */
class HistoryActivity : AppCompatActivity() {

    private lateinit var chart: TrendChartView
    private lateinit var daysList: LinearLayout
    private lateinit var tvRangeTitle: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var rangeGroup: MaterialButtonToggleGroup

    /** 1, 7 or 30 days. */
    private var rangeDays = 1

    private val dayFormat = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri -> if (uri != null) writeExport(uri) }
    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) readImport(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        val prefs = Preferences(this)
        Preferences.applyLanguage(prefs.language)
        ThemeSupport.applyStyle(this, prefs.theme)
        ThemeSupport.applyNightMode(prefs.theme)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)

        findViewById<Toolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        chart = findViewById(R.id.chart)
        daysList = findViewById(R.id.days_list)
        tvRangeTitle = findViewById(R.id.tv_range_title)
        tvEmpty = findViewById(R.id.tv_chart_empty)
        rangeGroup = findViewById(R.id.range_group)

        rangeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            rangeDays = when (checkedId) {
                R.id.range_week -> 7
                R.id.range_month -> 30
                else -> 1
            }
            render()
        }
        rangeGroup.check(R.id.range_day)

        findViewById<MaterialButton>(R.id.bouton_export).setOnClickListener { confirmExport() }
        findViewById<MaterialButton>(R.id.bouton_import).setOnClickListener { confirmImport() }

        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    // ------------------------------------------------------------------ render

    private fun render() {
        val now = System.currentTimeMillis()
        val from = when (rangeDays) {
            7 -> dayStartOf(now) - 6 * DAY_MS
            30 -> dayStartOf(now) - 29 * DAY_MS
            else -> now - DAY_MS
        }

        tvRangeTitle.setText(
            when (rangeDays) {
                7 -> R.string.history_range_week
                30 -> R.string.history_range_month
                else -> R.string.history_range_day
            },
        )

        val points = HistoryStore.since(from)
        chart.setData(points, from, now)
        val hasData = chart.hasData
        chart.visibility = if (hasData) View.VISIBLE else View.GONE
        tvEmpty.visibility = if (hasData) View.GONE else View.VISIBLE

        val days = HistoryStore.days(now, if (rangeDays == 1) 2 else rangeDays)
        daysList.removeAllViews()
        val inflater = LayoutInflater.from(this)
        days.forEach { day ->
            val row = inflater.inflate(R.layout.item_day_history, daysList, false)
            bindDay(row, day, now)
            daysList.addView(row)
        }
        if (days.isEmpty()) {
            val row = TextView(this).apply {
                setText(R.string.history_empty)
                setPadding(0, dp(10), 0, dp(10))
                setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            daysList.addView(row)
        }
    }

    private fun bindDay(row: View, day: DaySummary, now: Long) {
        val name = row.findViewById<TextView>(R.id.item_day)
        val range = row.findViewById<TextView>(R.id.item_range)
        val night = row.findViewById<TextView>(R.id.item_night)

        name.text = dayName(day.dayStartMs, now)
        range.text = getString(
            R.string.day_range,
            Math.round(day.minLevel).toInt(),
            Math.round(day.maxLevel).toInt(),
        )
        val record = day.night
        night.text = if (record == null) {
            getString(R.string.day_no_night)
        } else {
            getString(
                R.string.day_night,
                formaterDuree(record.hours),
                (record.quality * 100).toInt(),
            )
        }
    }

    /** "Today", "Yesterday", otherwise the date. */
    private fun dayName(dayStartMs: Long, now: Long): String {
        val today = dayStartOf(now)
        return when (dayStartMs) {
            today -> getString(R.string.day_today)
            today - DAY_MS -> getString(R.string.day_yesterday)
            else -> dayFormat.format(Date(dayStartMs))
        }
    }

    private fun formaterDuree(heures: Double): String {
        val h = heures.toInt()
        val m = ((heures - h) * 60).toInt().coerceIn(0, 59)
        return getString(R.string.hours_minutes, h, m)
    }

    // ------------------------------------------------------------ export/import

    /**
     * Writing the data out is a deliberate gesture: the destination is chosen
     * by the person in the system picker, and nothing is uploaded anywhere.
     */
    private fun confirmExport() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.export_confirm_title)
            .setMessage(R.string.export_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.export) { _, _ ->
                exportLauncher.launch(Backup.FILE_NAME)
            }
            .show()
    }

    private fun writeExport(uri: Uri) {
        try {
            val text = Backup.build(this)
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException("cannot write")
            Journal.log(getString(R.string.journal_export), "export ${text.length} bytes")
            Toast.makeText(this, R.string.export_done, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(R.string.export_failed, e.message ?: "?"),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /** Importing can only add: it never removes what is already on the phone. */
    private fun confirmImport() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_confirm_title)
            .setMessage(R.string.import_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.import_data) { _, _ ->
                importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
            .show()
    }

    private fun readImport(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: throw IllegalStateException("cannot read")
            val result = Backup.restore(text)
            if (!result.ok) {
                Toast.makeText(
                    this,
                    getString(R.string.import_failed, result.error ?: "?"),
                    Toast.LENGTH_LONG,
                ).show()
                return
            }
            Journal.log(
                getString(R.string.journal_import),
                "import: ${result.points} points, ${result.nights} nights, ${result.entries} entries",
            )
            Toast.makeText(
                this,
                getString(R.string.import_done, result.points),
                Toast.LENGTH_LONG,
            ).show()
            render()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(R.string.import_failed, e.message ?: "?"),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun themeColor(attr: Int): Int {
        val a = obtainStyledAttributes(intArrayOf(attr))
        return try {
            a.getColor(0, android.graphics.Color.GRAY)
        } finally {
            a.recycle()
        }
    }

    private fun dayStartOf(tMs: Long): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = tMs
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}