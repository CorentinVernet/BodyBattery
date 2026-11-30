package com.bodybattery.drive

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.bodybattery.BuildConfig
import com.bodybattery.R
import org.json.JSONObject
import java.io.BufferedReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Google sign-in for the optional Drive backup.
 *
 * No Play Services and no secret of our own: this is the OAuth 2.0
 * authorization-code flow with PKCE, the one Google documents for installed
 * apps. The app listens on a **loopback** address, opens the system browser on
 * the consent page, and Google redirects back to that address with a code,
 * which is exchanged for tokens.
 *
 * Why loopback rather than a custom scheme: a client of type *Android* refuses a
 * custom URI scheme unless Google enables it on that client, and refuses
 * loopback as well. A client of type *Desktop app* accepts loopback on any port,
 * and its "secret" is documented as non-confidential: it is a public client, and
 * PKCE is what actually protects the exchange.
 *
 * The listening socket is bound to 127.0.0.1 only, accepts a single request,
 * gives up after [TIMEOUT_MS], and checks the `state` it generated before using
 * the code. The tokens stay in the app's private storage.
 */
class GoogleAuth(private val context: Context) {

    private val prefs = context.getSharedPreferences("drive", Context.MODE_PRIVATE)

    /** True when the build carries a Google Cloud client ID. */
    val isConfigured: Boolean get() = BuildConfig.DRIVE_CLIENT_ID.isNotBlank()

    /** True when a refresh token is stored, i.e. the person connected an account. */
    val isConnected: Boolean get() = prefs.getString(KEY_REFRESH, null) != null

    /** Account shown on the screen: the one that granted the access. */
    val account: String? get() = prefs.getString(KEY_EMAIL, null)

    fun lastBackupAt(): Long = prefs.getLong(KEY_LAST_BACKUP, 0L)

    fun setLastBackupAt(tMs: Long) {
        prefs.edit().putLong(KEY_LAST_BACKUP, tMs).apply()
    }

    /** Forgets everything: the tokens are deleted, not revoked server-side. */
    fun disconnect() {
        val last = lastBackupAt()
        prefs.edit().clear().apply()
        // The date of the last backup is not personal data and is useful to keep.
        if (last > 0L) setLastBackupAt(last)
    }

    /**
     * Starts the loopback listener and returns the consent page to open.
     *
     * [onResult] is called on a **worker thread** with null on success, or with
     * a short reason. The caller must post it back to its own thread.
     *
     * @return the URL to open in the browser, or null when not configured.
     */
    fun authorize(onResult: (String?) -> Unit): String? {
        if (!isConfigured) return null
        val verifier = randomToken()
        val state = randomToken(16)
        val server = try {
            ServerSocket(0, 1, InetAddress.getByName(LOOPBACK))
        } catch (e: Exception) {
            onResult("cannot listen on $LOOPBACK: ${e.message}")
            return null
        }
        val redirect = "http://$LOOPBACK:${server.localPort}/"
        prefs.edit()
            .putString(KEY_VERIFIER, verifier)
            .putString(KEY_STATE, state)
            .putString(KEY_REDIRECT, redirect)
            .apply()

        Thread {
            var outcome: String? = null
            try {
                server.soTimeout = TIMEOUT_MS
                server.accept().use { socket ->
                    val target = readRequestTarget(socket.getInputStream().bufferedReader())
                    val uri = Uri.parse("http://$LOOPBACK$target")
                    val code = uri.getQueryParameter("code")
                    val error = uri.getQueryParameter("error")
                    val returnedState = uri.getQueryParameter("state")

                    val ok = error.isNullOrBlank() && !code.isNullOrBlank() && returnedState == state
                    writeResponse(socket.getOutputStream(), ok)
                    outcome = when {
                        !error.isNullOrBlank() -> error
                        code.isNullOrBlank() -> "no code in redirect"
                        returnedState != state -> "state mismatch"
                        else -> exchangeCode(code, redirect)
                    }
                }
            } catch (e: java.net.SocketTimeoutException) {
                // Nobody came back from the browser: not an error worth showing.
                outcome = TIMEOUT_RESULT
            } catch (e: Exception) {
                outcome = e.message ?: e.javaClass.simpleName
            } finally {
                try {
                    server.close()
                } catch (_: Exception) {
                }
            }
            onResult(outcome)
        }.apply { isDaemon = true }.start()

        return Uri.parse(AUTH_ENDPOINT).buildUpon()
            .appendQueryParameter("client_id", BuildConfig.DRIVE_CLIENT_ID)
            .appendQueryParameter("redirect_uri", redirect)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("access_type", "offline")
            // Forces a refresh token even when the account already granted the
            // scope: without it a reconnect would leave us with a one-hour token.
            .appendQueryParameter("prompt", "consent")
            .build()
            .toString()
    }

    /**
     * A valid access token, refreshed when needed.
     *
     * @return null when not connected, or when the grant was revoked: the screen
     *         then asks the person to reconnect.
     */
    fun accessToken(): String? {
        val token = prefs.getString(KEY_ACCESS, null)
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        if (!token.isNullOrBlank() && System.currentTimeMillis() < expiresAt - 60_000L) {
            return token
        }
        val refresh = prefs.getString(KEY_REFRESH, null) ?: return null
        return try {
            val body = form(
                "client_id" to BuildConfig.DRIVE_CLIENT_ID,
                "client_secret" to BuildConfig.DRIVE_CLIENT_SECRET,
                "refresh_token" to refresh,
                "grant_type" to "refresh_token",
            )
            val json = post(TOKEN_ENDPOINT, body)
            val access = json.optString("access_token")
            if (access.isBlank()) return null
            prefs.edit()
                .putString(KEY_ACCESS, access)
                .putLong(KEY_EXPIRES_AT, System.currentTimeMillis() + json.optLong("expires_in", 3600) * 1000L)
                .apply()
            access
        } catch (_: Exception) {
            // A revoked or expired refresh token: the connection is over.
            prefs.edit().remove(KEY_REFRESH).remove(KEY_ACCESS).apply()
            null
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Exchanges the authorization code for tokens; returns null on success. */
    private fun exchangeCode(code: String, redirect: String): String? {
        val verifier = prefs.getString(KEY_VERIFIER, null) ?: return "no verifier"
        return try {
            val body = form(
                "client_id" to BuildConfig.DRIVE_CLIENT_ID,
                "client_secret" to BuildConfig.DRIVE_CLIENT_SECRET,
                "code" to code,
                "code_verifier" to verifier,
                "grant_type" to "authorization_code",
                "redirect_uri" to redirect,
            )
            val json = post(TOKEN_ENDPOINT, body)
            val access = json.optString("access_token")
            val refresh = json.optString("refresh_token")
            if (access.isBlank()) return "no access token"
            prefs.edit()
                .putString(KEY_ACCESS, access)
                .putLong(KEY_EXPIRES_AT, System.currentTimeMillis() + json.optLong("expires_in", 3600) * 1000L)
                .putString(KEY_REFRESH, refresh.ifBlank { prefs.getString(KEY_REFRESH, null) })
                .putString(KEY_EMAIL, emailFrom(json.optString("id_token")))
                .remove(KEY_VERIFIER)
                .remove(KEY_STATE)
                .apply()
            null
        } catch (e: Exception) {
            e.message?.take(160) ?: e.javaClass.simpleName
        }
    }

    /** First line of the browser's request: `GET /?code=... HTTP/1.1`. */
    private fun readRequestTarget(reader: BufferedReader): String {
        val line = reader.readLine().orEmpty()
        return line.split(' ').getOrNull(1) ?: "/"
    }

    /** Answers the browser so the tab does not look broken. */
    private fun writeResponse(out: OutputStream, ok: Boolean) {
        val message = context.getString(
            if (ok) R.string.drive_browser_ok else R.string.drive_browser_failed,
        )
        val html = "<!doctype html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>Body Battery</title></head>" +
            "<body style=\"font-family:sans-serif;background:#0B1219;color:#E8EEF2;" +
            "display:flex;align-items:center;justify-content:center;height:100vh;margin:0\">" +
            "<p style=\"padding:24px;text-align:center\">$message</p></body></html>"
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        try {
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.flush()
        } catch (_: Exception) {
        }
    }

    private fun emailFrom(idToken: String): String? {
        val payload = idToken.split('.').getOrNull(1) ?: return null
        return try {
            val json = String(
                Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                Charsets.UTF_8,
            )
            JSONObject(json).optString("email").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun randomToken(bytes: Int = 32): String {
        val buffer = ByteArray(bytes)
        SecureRandom().nextBytes(buffer)
        return Base64.encodeToString(buffer, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun form(vararg pairs: Pair<String, String>): String = pairs
        .filter { it.second.isNotBlank() }
        .joinToString("&") { "${Uri.encode(it.first)}=${Uri.encode(it.second)}" }

    /** Posts a form and parses the JSON answer; throws with Google's message. */
    private fun post(endpoint: String, body: String): JSONObject {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        connection.disconnect()
        if (code !in 200..299) throw IllegalStateException(httpMessage(code, text))
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    companion object {
        /** Result handed to the callback when the browser never came back. */
        const val TIMEOUT_RESULT = "timeout"

        private const val LOOPBACK = "127.0.0.1"
        const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
        const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
        const val SCOPE = "openid email https://www.googleapis.com/auth/drive.file"

        /** How long the app waits for the browser before giving up. */
        const val TIMEOUT_MS = 5 * 60_000

        const val KEY_ACCESS = "access_token"
        const val KEY_REFRESH = "refresh_token"
        const val KEY_EXPIRES_AT = "expires_at"
        const val KEY_EMAIL = "email"
        const val KEY_VERIFIER = "pkce_verifier"
        const val KEY_STATE = "oauth_state"
        const val KEY_REDIRECT = "redirect_uri"
        const val KEY_LAST_BACKUP = "last_backup"
    }
}

/** Google answers an OAuth error as `{"error":"invalid_grant","error_description":"..."}`. */
internal fun httpMessage(code: Int, body: String): String {
    val detail = try {
        val json = JSONObject(body)
        val error = json.optString("error")
        val description = json.optString("error_description")
        listOf(error, description).filter { it.isNotBlank() }.joinToString(": ")
    } catch (_: Exception) {
        body.take(160)
    }
    return "HTTP $code ${detail}".trim()
}