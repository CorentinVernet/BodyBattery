package com.bodybattery.drive

import android.net.Uri
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * The three Drive calls the backup needs, on the REST API directly.
 *
 * Deliberately no client library: the app already speaks HTTP nowhere else, and
 * the whole surface is one search, one upload and one download.
 *
 * The upload is a **multipart create followed by a delete of the previous file**
 * rather than an update. Android's `HttpURLConnection` refuses the `PATCH` verb
 * that a media update requires, and a stray `ProtocolException` on the one
 * feature the person asked for is not worth the shorter call.
 */
object DriveApi {

    data class RemoteFile(val id: String, val modifiedMs: Long, val bytes: Long)

    private const val FILES = "https://www.googleapis.com/drive/v3/files"
    private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"

    /** Finds the backup by name, among the files this app created. */
    fun find(token: String, name: String): RemoteFile? {
        val query = "name = '${name.replace("'", "\\'")}' and trashed = false"
        val url = "$FILES?spaces=drive&orderBy=modifiedTime desc" +
            "&fields=files(id,modifiedTime,size)&q=${Uri.encode(query)}"
        val json = JSONObject(request("GET", url, token))
        val files = json.optJSONArray("files") ?: return null
        if (files.length() == 0) return null
        val first = files.optJSONObject(0) ?: return null
        val id = first.optString("id")
        if (id.isBlank()) return null
        return RemoteFile(
            id = id,
            modifiedMs = parseTime(first.optString("modifiedTime")),
            bytes = first.optString("size").toLongOrNull() ?: 0L,
        )
    }

    /**
     * Uploads the document, replacing the file found by [previous].
     *
     * @return the new file, so the caller can record it.
     */
    fun upload(token: String, name: String, content: String, previous: RemoteFile?): RemoteFile {
        val boundary = "bodybattery" + UUID.randomUUID().toString().replace("-", "")
        val metadata = JSONObject()
            .put("name", name)
            .put("mimeType", "application/json")
            .toString()
        val body = buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(metadata).append("\r\n")
            append("--").append(boundary).append("\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(content).append("\r\n")
            append("--").append(boundary).append("--\r\n")
        }
        val url = "$UPLOAD?uploadType=multipart&fields=id,modifiedTime,size"
        val answer = JSONObject(
            request(
                method = "POST",
                url = url,
                token = token,
                contentType = "multipart/related; boundary=$boundary",
                body = body.toByteArray(Charsets.UTF_8),
            ),
        )
        val id = answer.optString("id")
        if (id.isBlank()) throw IOException("upload returned no file id")

        // The old copy is only removed once the new one exists.
        if (previous != null && previous.id != id) {
            try {
                request("DELETE", "$FILES/${previous.id}", token)
            } catch (_: Exception) {
                // A backup that stayed in the trash is not a failure.
            }
        }
        return RemoteFile(
            id = id,
            modifiedMs = parseTime(answer.optString("modifiedTime")),
            bytes = answer.optString("size").toLongOrNull() ?: content.length.toLong(),
        )
    }

    /** Downloads the document. */
    fun download(token: String, fileId: String): String =
        request("GET", "$FILES/$fileId?alt=media", token)

    // ---------------------------------------------------------------- plumbing

    private fun request(
        method: String,
        url: String,
        token: String,
        contentType: String? = null,
        body: ByteArray? = null,
    ): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 15_000
        connection.readTimeout = 90_000
        connection.setRequestProperty("Authorization", "Bearer $token")
        if (contentType != null) connection.setRequestProperty("Content-Type", contentType)
        if (body != null) {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        val code = connection.responseCode
        val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        connection.disconnect()
        if (code !in 200..299) throw IOException(httpMessage(code, text))
        return text
    }

    private fun parseTime(value: String): Long {
        if (value.isBlank()) return 0L
        val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")
        patterns.forEach { pattern ->
            try {
                val format = SimpleDateFormat(pattern, Locale.US)
                format.timeZone = TimeZone.getTimeZone("UTC")
                return format.parse(value)?.time ?: 0L
            } catch (_: Exception) {
            }
        }
        return 0L
    }
}