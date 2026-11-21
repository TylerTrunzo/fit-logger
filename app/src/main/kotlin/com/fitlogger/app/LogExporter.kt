package com.fitlogger.app

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Bundles every saved capture into one zip that can be handed to the share sheet or saved to Downloads. */
object LogExporter {
    fun capturesDir(context: Context): File = File(context.filesDir, "captures")

    /** Zips every folder in `filesDir/captures/` into `cacheDir/fit-logger-captures-<date>.zip`. */
    fun zipCaptures(context: Context): File {
        val date = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        context.cacheDir.listFiles { f -> f.name.startsWith("fit-logger-captures-") && f.name.endsWith(".zip") }
            .orEmpty().forEach { it.delete() }
        val out = File(context.cacheDir, "fit-logger-captures-$date.zip")
        zipDirectory(capturesDir(context), out)
        return out
    }

    /**
     * Zips all captures and copies the zip into the phone's public `Download/FitLogger/` folder,
     * where it can be copied off over USB. Returns the path shown to the user.
     */
    fun saveToDownloads(context: Context): String {
        val zip = zipCaptures(context)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, zip.name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/FitLogger")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("could not create a file in Downloads")
        resolver.openOutputStream(uri)?.use { out -> zip.inputStream().use { it.copyTo(out) } }
            ?: throw IOException("could not write to Downloads")
        return "Download/FitLogger/${zip.name}"
    }

    /** Writes every file under [root] into [out], entry names relative to [root] with `/` separators. */
    fun zipDirectory(root: File, out: File) {
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            root.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { f ->
                zip.putNextEntry(ZipEntry(f.relativeTo(root).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }
}
