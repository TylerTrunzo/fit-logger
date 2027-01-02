package com.fitlogger.app.export

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import java.io.IOException
import java.io.OutputStream

/**
 * Saves exports to the public `Download/FitLogger/exports/` folder (copied off by USB) and hands them to the share sheet.
 * Backups use the same [save] with [BACKUP_DIR].
 */
object ExportFiles {
    const val RELATIVE_DIR = "Download/FitLogger/exports/"
    const val BACKUP_DIR = "Download/FitLogger/backups/"
    const val SCANS_DIR = "Download/FitLogger/scans/"
    const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    const val MIME_ZIP = "application/zip"

    /**
     * Creates [name] in [relativeDir] as a pending MediaStore download, lets [write] fill it, then publishes it. On any failure or
     * cancellation the pending entry is deleted, so a half-written export never shows up in Downloads.
     */
    suspend fun save(
        context: Context,
        name: String,
        mime: String,
        relativeDir: String = RELATIVE_DIR,
        write: suspend (OutputStream) -> Unit,
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, relativeDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("could not create $name in Downloads")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("could not write $name to Downloads")
            out.buffered(64 * 1024).use { write(it) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            return uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    /** Names of the files this app has already saved in [relativeDir], so a new file can take a free name. */
    fun existingNames(context: Context, relativeDir: String): Set<String> {
        val names = HashSet<String>()
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Downloads.DISPLAY_NAME),
            "${MediaStore.Downloads.RELATIVE_PATH} = ?",
            arrayOf(relativeDir),
            null,
        )?.use { c -> while (c.moveToNext()) names += c.getString(0) }
        return names
    }

    /** Opens the share sheet for [uris] (one or several files of type [mime]) with read permission granted. */
    fun share(context: Context, uris: List<Uri>, mime: String, title: String = "Share export") {
        if (uris.isEmpty()) return
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        send.type = mime
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newUri(context.contentResolver, "Fit Logger file", uris[0]).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        context.startActivity(Intent.createChooser(send, title).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}
