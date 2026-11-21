package com.fitlogger.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Bundles every saved capture into one zip that can be handed to the share sheet. */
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
