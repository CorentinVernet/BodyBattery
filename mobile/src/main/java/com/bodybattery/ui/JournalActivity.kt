package com.bodybattery.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import com.bodybattery.Journal
import com.bodybattery.Preferences
import com.bodybattery.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup

/**
 * Shows the journal, either as short sentences or as the raw technical log.
 *
 * The raw view exists to be copied and shared when something behaves oddly: it
 * carries the values and the decisions that the plain view deliberately hides.
 */
class JournalActivity : AppCompatActivity() {

    private lateinit var text: TextView
    private lateinit var empty: TextView
    private var raw = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val prefs = Preferences(this)
        Preferences.applyLanguage(prefs.language)
        ThemeSupport.applyStyle(this, prefs.theme)
        ThemeSupport.applyNightMode(prefs.theme)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_journal)

        findViewById<Toolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        text = findViewById(R.id.journal_text)
        empty = findViewById(R.id.journal_empty)

        val toggle = findViewById<MaterialButtonToggleGroup>(R.id.journal_toggle)
        toggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            raw = checkedId == R.id.journal_raw
            render()
        }
        toggle.check(if (raw) R.id.journal_raw else R.id.journal_plain)

        findViewById<MaterialButton>(R.id.journal_share).setOnClickListener { share() }
        findViewById<MaterialButton>(R.id.journal_clear).setOnClickListener { confirmClear() }

        render()
    }

    private fun render() {
        val lines = if (raw) Journal.rawLines() else Journal.plainLines()
        if (lines.isEmpty()) {
            text.text = ""
            text.visibility = View.GONE
            empty.visibility = View.VISIBLE
        } else {
            empty.visibility = View.GONE
            text.visibility = View.VISIBLE
            // Newest at the bottom, which is where the eye lands after opening.
            text.text = lines.joinToString("\n")
        }
    }

    /**
     * Clearing deletes every recorded event, in memory and on disk, with no way
     * back: it is asked for, never inferred from a tap on a small button.
     */
    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.journal_clear_confirm_title)
            .setMessage(R.string.journal_clear_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.journal_clear_confirm_action) { _, _ ->
                Journal.clear()
                render()
            }
            .show()
    }

    private fun share() {
        // The journal holds timestamped health measurements: ask before sending
        // it out of the app, where any chosen target could keep a copy.
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.journal_share_confirm_title)
            .setMessage(R.string.journal_share_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.journal_share_confirm_action) { _, _ ->
                startShare()
            }
            .show()
    }

    private fun startShare() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.journal_title))
            putExtra(Intent.EXTRA_TEXT, Journal.exportText(raw))
        }
        startActivity(Intent.createChooser(intent, getString(R.string.journal_share)))
    }
}