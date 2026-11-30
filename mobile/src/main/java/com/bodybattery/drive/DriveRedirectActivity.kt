package com.bodybattery.drive

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.bodybattery.R
import com.bodybattery.ui.DriveSettingsActivity

/**
 * Receives the browser's redirect at the end of the Google sign-in.
 *
 * The scheme is derived from the OAuth client ID, so this activity is exported
 * (a browser cannot start anything else). What it accepts is checked: the
 * `state` must be the one the app generated, otherwise the code is refused.
 */
class DriveRedirectActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        if (uri == null) {
            finish()
            return
        }
        val auth = GoogleAuth(this)
        Thread {
            val error = auth.exchange(uri)
            runOnUiThread {
                if (error == null) {
                    Toast.makeText(this, R.string.drive_connected, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.drive_failed, error),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                startActivity(
                    Intent(this, DriveSettingsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
                finish()
            }
        }.start()
    }
}