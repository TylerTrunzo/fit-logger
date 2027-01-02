package com.fitlogger.app.backup

import android.content.Context
import com.fitlogger.app.data.FitDatabase

/** Free bytes where the app keeps its data, and the database's size. Reads the filesystem: not on the main thread. */
fun phoneStorage(context: Context): Pair<Long, Long> {
    val free = context.filesDir.usableSpace
    return free to BackupSpace.dbBytes(context.getDatabasePath(FitDatabase.NAME))
}

/** The warning to show on a screen, or null (also when the check fails). Not on the main thread. */
fun storageWarning(context: Context): String? = runCatching {
    val (free, db) = phoneStorage(context)
    StorageSpace.message(StorageSpace.level(free, db), free)
}.getOrNull()
