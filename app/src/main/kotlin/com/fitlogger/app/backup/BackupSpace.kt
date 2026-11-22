package com.fitlogger.app.backup

import java.io.File

/** Free-space check before a `VACUUM INTO` snapshot (plain files: tested on the JVM). */
object BackupSpace {
    private const val MB = 1024L * 1024L

    /** Bytes of the database [db] with its -wal (the -shm is an index SQLite rebuilds; not copied). */
    fun dbBytes(db: File): Long = db.length() + File(db.path + "-wal").length()

    /**
     * Null when [freeBytes] in the snapshot's filesystem is at least twice [dbBytes] (the snapshot, then the zip
     * written from it); otherwise the owner-facing refusal, with the need rounded up to whole MB.
     */
    fun refusal(dbBytes: Long, freeBytes: Long): String? {
        val needs = 2 * dbBytes
        if (freeBytes >= needs) return null
        return "Not enough free space for a backup (needs ${(needs + MB - 1) / MB} MB)"
    }

    /** Throws [IllegalStateException] with [refusal]'s text when [dir]'s filesystem has too little room for [db]. */
    fun check(db: File, dir: File) {
        refusal(dbBytes(db), dir.usableSpace)?.let { throw IllegalStateException(it) }
    }
}
