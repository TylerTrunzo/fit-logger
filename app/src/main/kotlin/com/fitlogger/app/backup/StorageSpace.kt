package com.fitlogger.app.backup

import java.util.Locale

/** How close the phone is to running out of space (recording stops without a word when it does). */
enum class StorageLevel { OK, LOW, CRITICAL }

/** Free-space warning levels and their owner-facing text (pure: tested on the JVM). */
object StorageSpace {
    private const val MB = 1024L * 1024L
    private const val GB = 1024L * MB

    /** LOW under max(1 GB, 2 × database); CRITICAL under max(300 MB, database / 2). */
    fun level(freeBytes: Long, dbBytes: Long): StorageLevel = when {
        freeBytes < maxOf(300 * MB, dbBytes / 2) -> StorageLevel.CRITICAL
        freeBytes < maxOf(GB, 2 * dbBytes) -> StorageLevel.LOW
        else -> StorageLevel.OK
    }

    /** "1.4 GB" or, below 1 GB, "820 MB"; rounded down so it never promises more room than there is. */
    fun freeText(freeBytes: Long): String =
        if (freeBytes < GB) "${freeBytes / MB} MB"
        else String.format(Locale.US, "%.1f GB", (freeBytes * 10 / GB) / 10.0)

    /** The warning for [level], or null when there is nothing to say. */
    fun message(level: StorageLevel, freeBytes: Long): String? {
        val start = when (level) {
            StorageLevel.OK -> return null
            StorageLevel.LOW -> "Phone storage is low"
            StorageLevel.CRITICAL -> "Phone storage is almost full"
        }
        return "$start: ${freeText(freeBytes)} free. Fit Logger needs room to record trips and make backups. Free up space."
    }
}
