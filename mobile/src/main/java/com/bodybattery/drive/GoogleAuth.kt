package com.bodybattery.drive

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.bodybattery.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Google sign-in for the optional Drive backup.
 *
 * No Play Services and no secret: this is the OAuth 2.0 authorization-code flow
 * with PKCE, the one Google documents for native apps. The app opens the system
 * browser, Google returns a code on the scheme derived from the client ID, and
 * the code is exchanged for an access token. A public client has no secret, so
 * the only thing to protect is the token itself, which stays in the app's
 * private storage.
 *
 * The scope is `drive.file`: the app only ever sees the files **it** created.
 * It cannot read the rest of the person's Drive.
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

    /** The redirect URI Google expects for this client ID. */
    private val redirectUri: String
        get() = "com.googleusercontent.apps." +
            BuildConfig.DRIVE_CLIENT_ID.substringBefore(".apps.googleusercontent.com") +
            ":/oauth2redirect"

    /**
     * Builds the URL to open in the browser.
     *
     * The PKCE verifier and the `state` are kept until the redirect comes back;
     * the state is what makes a forged redirect useless.
     */
    fun authorizationUrl(): String? {
        if (!isConfigured) return null
        val verifier = randomToken()
        val state = randomToken(16)
        prefs.edit()
            .putString(KEY_VERIFIER, verifier)
            .putString(KEY_STATE, state)
            .apply()

        return Uri.parse(AUTH_ENDPOINT).buildUpon()
            .appendQueryParameter("client_id", BuildConfig.DRIVE_CLIENT_ID)
            .appendQueryParameter("redirect_uri", redirectUri)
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
     * Handles the browser's redirect.
     *
     * @return null on success, otherwise a short reason to show on screen.
     */
    fun exchange(uri: Uri): String? {
        val error = uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) return error
        val returnedState = uri.getQueryParameter("state")
        val expectedState = prefs.getString(KEY_STATE, null)
        if (expectedState == null || returnedState != expectedState) {
            return "state mismatch"
        }
        val code = uri.getQueryParameter("code") ?: return "no code in redirect"
        val verifier = prefs.getString(KEY_VERIFIER, null) ?: return "no verifier"

        return try {
            val body = form(
                "client_id" to BuildConfig.DRIVE_CLIENT_ID,
                "code" to code,
                "code_verifier" to verifier,
                "grant_type" to "authorization_code",
                "redirect_uri" to redirectUri,
            )
            val json = post(TOKEN_ENDPOINT, body, null)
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
            describe(e)
        }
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
                "refresh_token" to refresh,
                "grant_type" to "refresh_token",
            )
            val json = post(TOKEN_ENDPOINT, body, null)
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

    private fun form(vararg pairs: Pair<String, String>): String = pairs.joinToString("&") {
        "${Uri.encode(it.first)}=${Uri.encode(it.second)}"
    }

    /** Posts a form and parses the JSON answer; throws with Google's message. */
    private fun post(endpoint: String, body: String, bearer: String?): JSONObject {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        if (bearer != null) connection.setRequestProperty("Authorization", "Bearer $bearer")
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        connection.disconnect()
        if (code !in 200..299) throw IllegalStateException(httpMessage(code, text))
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private fun describe(e: Exception): String =
        e.message?.take(160) ?: e.javaClass.simpleName

    private companion object {
        const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
        const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
        const val SCOPE = "openid email https://www.googleapis.com/auth/drive.file"

        const val KEY_ACCESS = "access_token"
        const val KEY_REFRESH = "refresh_token"
        const val KEY_EXPIRES_AT = "expires_at"
        const val KEY_EMAIL = "email"
        const val KEY_VERIFIER = "pkce_verifier"
        const val KEY_STATE = "oauth_state"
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