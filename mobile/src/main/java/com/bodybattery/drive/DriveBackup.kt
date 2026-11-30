package com.bodybattery.drive

import android.content.Context
import com.bodybattery.Backup
import com.bodybattery.Journal

/**
 * Backup and restore of the whole document on the person's own Drive.
 *
 * Nothing here runs by itself: the person connects an account, then asks for a
 * backup. Without a connected account the app never touches the network.
 */
object DriveBackup {

    data class Outcome(
        val ok: Boolean,
        val detail: String,
        val points: Int = 0,
        val nights: Int = 0,
        val entries: Int = 0,
    )

    /** Builds the document and uploads it, replacing the previous copy. */
    fun backup(context: Context, auth: GoogleAuth): Outcome {
        if (!auth.isConnected) return Outcome(false, "not connected")
        val token = auth.accessToken() ?: return Outcome(false, "session expired")
        return try {
            val document = Backup.build(context)
            // The previous copy is looked up first: its id is what makes the
            // difference between replacing and duplicating.
            val previous = try {
                DriveApi.find(token, Backup.FILE_NAME)
            } catch (_: Exception) {
                null
            }
            val uploaded = DriveApi.upload(token, Backup.FILE_NAME, document, previous)
            auth.setLastBackupAt(System.currentTimeMillis())
            Journal.log(
                "Drive backup",
                "drive: uploaded ${document.length} bytes as ${uploaded.id.take(6)}…",
            )
            Outcome(true, "${document.length / 1024} kB")
        } catch (e: Exception) {
            Outcome(false, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Downloads the document and merges it into what is already on the phone. */
    fun restore(context: Context, auth: GoogleAuth): Outcome {
        if (!auth.isConnected) return Outcome(false, "not connected")
        val token = auth.accessToken() ?: return Outcome(false, "session expired")
        return try {
            val remote = DriveApi.find(token, Backup.FILE_NAME)
                ?: return Outcome(false, "no backup on Drive")
            val document = DriveApi.download(token, remote.id)
            val result = Backup.restore(document)
            if (!result.ok) return Outcome(false, result.error ?: "unreadable backup")
            Journal.log(
                "Drive restore",
                "drive: restored ${result.points} points, ${result.nights} nights",
            )
            Outcome(true, "${result.points} points", result.points, result.nights, result.entries)
        } catch (e: Exception) {
            Outcome(false, e.message ?: e.javaClass.simpleName)
        }
    }

    /** When the copy on Drive was written, or 0 when there is none. */
    fun remoteModifiedAt(auth: GoogleAuth): Long {
        if (!auth.isConnected) return 0L
        val token = auth.accessToken() ?: return 0L
        return try {
            DriveApi.find(token, Backup.FILE_NAME)?.modifiedMs ?: 0L
        } catch (_: Exception) {
            0L
        }
    }
}