package com.fitlogger.app.backup

import android.content.ContentUris
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.fitlogger.app.MainActivity
import com.fitlogger.app.TripService
import com.fitlogger.app.restartApp
import com.fitlogger.app.data.FitDatabase
import com.fitlogger.app.export.ExportFiles
import com.fitlogger.app.ui.Prefs
import com.fitlogger.app.ui.appVersion
import com.fitlogger.obd.backup.BackupArchive
import com.fitlogger.obd.backup.BackupCheck
import com.fitlogger.obd.backup.BackupManifest
import com.fitlogger.obd.backup.BackupVerdict
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.time.temporal.ChronoUnit

private const val TAG = "Backup"

/** What [BackupManager.prepareRestore] decided. Only [Ready] may go on to [BackupManager.commitRestore]. */
sealed interface RestorePlan {
    /** Every check passed; the validated database waits in the staging folder. */
    class Ready(val manifest: BackupManifest, internal val staged: File) : RestorePlan
    /** Refused before anything was touched; [message] is for the owner. [verdict] is null for a non-verdict failure. */
    data class Refused(val verdict: BackupVerdict?, val message: String) : RestorePlan
}

/** Plain-language message for a refusing [BackupVerdict]; null for [BackupVerdict.Ok]. */
fun verdictMessage(v: BackupVerdict): String? = when (v) {
    BackupVerdict.Ok -> null
    BackupVerdict.UnknownFormat -> "This isn't a Fit Logger backup."
    is BackupVerdict.NewerSchema -> "This backup was made by a newer version of Fit Logger. Update the app first."
    BackupVerdict.BadChecksum, BackupVerdict.Truncated -> DAMAGED
}

private const val DAMAGED = "This backup file is damaged and can't be used. Your current data is unchanged."

/**
 * Backups of the trip database to `Download/FitLogger/backups/` and validated restore. [db] supplies the open
 * database (normally [FitDatabase.get]). Every function blocks or suspends on I/O: never on the main thread.
 *
 * Restore never touches the current database until every check has passed: the picked file is copied to
 * `filesDir/restore/`, its manifest, size and checksum are validated, the staged database gets `PRAGMA
 * integrity_check`, a `user_version` check and (same schema) a Room identity-hash check. Only then
 * [commitRestore] closes Room, keeps the current file as `fitlogger.db.before-restore`, moves the staged one in
 * and restarts the process.
 */
/** The safety copies next to the live database, and the swap marker in filesDir (outside `restore/`). */
fun safetyCopies(context: Context) = SafetyCopies(
    context.getDatabasePath(FitDatabase.NAME),
    File(context.applicationContext.filesDir, "restore-swap-in-progress"),
    ::fsyncDirectory,
)

/** fsync of a directory (FileChannel cannot open one on Android); errors are ignored by the caller. */
internal fun fsyncDirectory(dir: File) {
    val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
    try {
        Os.fsync(fd)
    } finally {
        Os.close(fd)
    }
}

class BackupManager(context: Context, private val db: () -> FitDatabase) {
    private val ctx = context.applicationContext
    private val restoreDir get() = File(ctx.filesDir, "restore")

    companion object {
        /** One backup at a time in this process (the worker and the Back up now button can overlap). */
        private val backupLock = Mutex()

        fun get(context: Context) = BackupManager(context) { FitDatabase.get(context) }
    }

    /**
     * Snapshots the database with `VACUUM INTO` and saves it with its manifest as a new backup zip. Refused while a
     * session runs (the VACUUM would block the recorder's writes) and when the cache filesystem has less than twice the
     * database's size free ([BackupSpace]). Records the snapshot time as the last backup.
     */
    suspend fun backupNow(): Result<Uri> = backupLock.withLock {
        runCatching {
            // VACUUM INTO holds the writer connection for its whole run and would stall a recording trip.
            if (!TripService.isIdle()) throw IllegalStateException("Stop logging first")
            val created = System.currentTimeMillis()
            val tmpDir = File(ctx.cacheDir, "backup").apply { mkdirs() }
            val snapshot = File(tmpDir, BackupArchive.DB_ENTRY)
            snapshot.delete()
            BackupSpace.check(ctx.getDatabasePath(FitDatabase.NAME), tmpDir)
            try {
                db().snapshotTo(snapshot)
                val (bytes, sha) = BackupArchive.measure(snapshot)
                val manifest = BackupManifest(
                    schemaVersion = FitDatabase.SCHEMA_VERSION,
                    appVersion = appVersion(ctx),
                    createdUtc = Instant.ofEpochMilli(created).truncatedTo(ChronoUnit.SECONDS).toString(),
                    dbBytes = bytes,
                    dbSha256 = sha,
                )
                val uri = ExportFiles.save(ctx, BackupNames.name(created), ExportFiles.MIME_ZIP, ExportFiles.BACKUP_DIR) { out ->
                    BackupArchive.write(out, manifest, snapshot)
                }
                Prefs.app(ctx).edit().putLong(Prefs.KEY_LAST_BACKUP_MS, created).apply()
                uri
            } finally {
                snapshot.delete()
            }
        }
    }

    /** The backups this app created that MediaStore lets it see, newest first. */
    fun list(): List<BackupInfo> {
        val projection = arrayOf(
            MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE, MediaStore.Downloads.DATE_ADDED,
        )
        val out = ArrayList<BackupInfo>()
        ctx.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
            arrayOf(ExportFiles.BACKUP_DIR, BackupNames.PREFIX + "%"),
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                val created = BackupNames.createdMs(name) ?: (c.getLong(3) * 1000)
                out += BackupInfo(name, created, c.getLong(0), c.getLong(2))
            }
        }
        return out.sortedWith(compareByDescending<BackupInfo> { it.createdMs }.thenByDescending { it.id })
    }

    fun uri(info: BackupInfo): Uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, info.id)

    /** Pure: which of [all] to keep (7 newest + newest of each of the last 12 months), see [BackupRetention]. */
    fun prune(all: List<BackupInfo>, nowMs: Long = System.currentTimeMillis()): List<BackupInfo> = BackupRetention.keep(all, nowMs)

    /** Deletes the backups [prune] does not keep; returns how many were deleted. */
    fun pruneNow(): Int {
        val all = list()
        val keep = prune(all).map { it.id }.toSet()
        return all.filter { it.id !in keep }.count { delete(it) }
    }

    /** Deletes every backup this app created and can see; returns how many. */
    fun deleteAll(): Int = list().count { delete(it) }

    private fun delete(info: BackupInfo): Boolean = runCatching { ctx.contentResolver.delete(uri(info), null, null) > 0 }
        .onFailure { Log.w(TAG, "could not delete ${info.name}", it) }.getOrDefault(false)

    /** Prepares and, if every check passes, carries out the restore (no confirmation: the UI asks first). */
    fun restore(uri: Uri): BackupVerdict = when (val plan = prepareRestore(uri)) {
        is RestorePlan.Refused -> plan.verdict ?: throw IOException(plan.message)
        is RestorePlan.Ready -> {
            commitRestore(plan)?.let { throw IOException(it) }
            BackupVerdict.Ok
        }
    }

    /**
     * Copies [uri] to the staging folder and runs every check. Never touches the current database. On anything but
     * [RestorePlan.Ready] the staging files are already deleted.
     */
    fun prepareRestore(uri: Uri): RestorePlan {
        val dir = restoreDir
        dir.deleteRecursively()
        val zip = File(dir, "staging.zip")
        val staged = File(dir, BackupArchive.DB_ENTRY)
        val plan = try {
            if (!dir.mkdirs()) throw IOException("could not create $dir")
            val input = ctx.contentResolver.openInputStream(uri) ?: throw IOException("could not open the file")
            input.use { i -> zip.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
            when (val x = BackupArchive.extract(zip, staged)) {
                BackupArchive.Extracted.NotABackup -> refused(BackupVerdict.UnknownFormat)
                is BackupArchive.Extracted.Found -> {
                    zip.delete()
                    when (val v = BackupCheck.validate(x.manifest, x.bytes, x.sha256, FitDatabase.SCHEMA_VERSION)) {
                        BackupVerdict.Ok -> checkDatabase(staged, x.manifest)
                        else -> refused(v)
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "restore preparation failed", e)
            RestorePlan.Refused(null, "Could not read the backup: ${e.message ?: e.javaClass.simpleName}. Your current data is unchanged.")
        } catch (e: SecurityException) {
            RestorePlan.Refused(null, "Fit Logger is not allowed to read that file. Your current data is unchanged.")
        } catch (e: Exception) {
            Log.w(TAG, "restore preparation failed", e)
            RestorePlan.Refused(null, "Could not check the backup: ${e.message ?: e.javaClass.simpleName}. Your current data is unchanged.")
        }
        if (plan !is RestorePlan.Ready) dir.deleteRecursively()
        return plan
    }

    private fun refused(v: BackupVerdict) = RestorePlan.Refused(v, verdictMessage(v) ?: DAMAGED)

    /** SQLite-level checks on the staged copy, opened read-only. */
    private fun checkDatabase(staged: File, m: BackupManifest): RestorePlan {
        if (!toRollbackJournalHeader(staged)) return refused(BackupVerdict.UnknownFormat)
        try {
            SQLiteDatabase.openDatabase(staged.path, null, SQLiteDatabase.OPEN_READONLY).use { sdb ->
                val integrity = sdb.rawQuery("PRAGMA integrity_check", null).use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(0)) }
                }
                if (integrity != listOf("ok")) {
                    Log.w(TAG, "integrity_check: ${integrity.take(5)}")
                    return RestorePlan.Refused(BackupVerdict.BadChecksum, DAMAGED)
                }
                val userVersion = sdb.rawQuery("PRAGMA user_version", null).use { c -> if (c.moveToFirst()) c.getInt(0) else -1 }
                if (userVersion != m.schemaVersion) {
                    Log.w(TAG, "user_version $userVersion != manifest ${m.schemaVersion}")
                    return RestorePlan.Refused(BackupVerdict.BadChecksum, DAMAGED)
                }
                if (BackupCheck.compareIdentityHash(m.schemaVersion, FitDatabase.SCHEMA_VERSION)) {
                    // Same version number but a different layout (e.g. a development build) would make Room refuse
                    // to open the restored file, so compare Room's identity hash with the current database's.
                    val backupHash = identityHash { sql -> sdb.rawQuery(sql, null) }
                    val currentHash = identityHash { sql -> db().openHelper.readableDatabase.query(sql) }
                    if (backupHash == null || (currentHash != null && backupHash != currentHash)) {
                        Log.w(TAG, "identity hash $backupHash != current $currentHash")
                        return RestorePlan.Refused(
                            null,
                            "This backup doesn't match this version of Fit Logger. Your current data is unchanged.",
                        )
                    }
                }
            }
        } catch (e: SQLiteException) {
            Log.w(TAG, "staged database check failed", e)
            return RestorePlan.Refused(BackupVerdict.BadChecksum, DAMAGED)
        }
        // A read-only open in rollback mode leaves nothing behind, but make sure no side file travels with it.
        sideFiles(staged).forEach { it.delete() }
        return RestorePlan.Ready(m, staged)
    }

    private fun identityHash(query: (String) -> android.database.Cursor): String? = runCatching {
        query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    /**
     * Checks the SQLite header and, if the file is marked WAL (format bytes 18/19 = 2), marks it rollback-journal
     * (1) so a read-only open needs no -wal/-shm. Safe: the file has no WAL of its own. Room switches back to WAL on
     * open. False when the file is not an SQLite database.
     */
    private fun toRollbackJournalHeader(f: File): Boolean = RandomAccessFile(f, "rw").use { raf ->
        if (raf.length() < 100) return false
        val header = ByteArray(20)
        raf.readFully(header)
        if (!header.copyOf(16).contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII))) return false
        if (header[18].toInt() == 2 || header[19].toInt() == 2) {
            raf.seek(18)
            raf.write(byteArrayOf(1, 1))
            raf.fd.sync()
        }
        true
    }

    /** Drops a prepared restore the owner did not confirm. */
    fun discard() {
        restoreDir.deleteRecursively()
    }

    /**
     * Swaps [plan]'s database in and restarts the process; does not return on success. Returns a message when it
     * refused or failed; the current database is then back in place (or the message says where it is).
     * Order: idle check → does the live db open? → close Room (WAL checkpointed, further opens blocked) → swap marker
     * written → live db set aside per [SafetyCopies.rotation] (`.before-restore`, previous one to `.before-restore.1`)
     * → staged file renamed into place → restart. The marker stays until the restored db opens after the restart
     * ([FitDatabase.open] recovers from an interrupted swap or an unopenable restored file).
     */
    fun commitRestore(plan: RestorePlan.Ready): String? {
        if (!TripService.isIdle()) return "Stop logging first"
        if (!plan.staged.isFile) return "The prepared backup is gone. Pick it again. Your current data is unchanged."
        val copies = safetyCopies(ctx)
        val dbFile = copies.dbFile
        dbFile.parentFile?.mkdirs()
        val liveExists = dbFile.exists()
        // A damaged file left in place is never opened here: it is moved aside as unopenable, and once it is gone
        // the next start must not try to move the restored file.
        val wasInPlace = FitDatabase.damagedInPlaceFlag(ctx)
        val liveOpens = liveExists && !wasInPlace && runCatching { db().openHelper.writableDatabase }.isSuccess
        val rotation = SafetyCopies.rotation(liveExists, liveOpens)
        val moved = ArrayList<Pair<File, File>>() // (from, to), to undo in reverse

        try {
            FitDatabase.closeForSwap()
            copies.writeMarker()
            copies.moveLiveAside(rotation, System.currentTimeMillis(), moved)
            if (wasInPlace) FitDatabase.setDamagedInPlaceFlag(ctx, false)
            rename(plan.staged, dbFile, moved)
            copies.syncDirs()
        } catch (e: Exception) {
            Log.e(TAG, "restore swap failed; rolling back", e)
            // Undo every step that happened (no short-circuit), newest first.
            val rolledBack = moved.asReversed().map { (from, to) -> to.renameTo(from) }.all { it }
            // The damaged file is back at the live path: the next start retries moving it again.
            if (wasInPlace && rolledBack) FitDatabase.setDamagedInPlaceFlag(ctx, true)
            restoreDir.deleteRecursively()
            return if (rolledBack) {
                copies.clearMarker()
                FitDatabase.endSwap()
                "Could not restore: ${e.message ?: e.javaClass.simpleName}. Your current data is unchanged."
            } else {
                // Keep the marker and keep the database blocked: the next start puts the safety copy back.
                "Could not restore: ${e.message ?: e.javaClass.simpleName}. Close and reopen Fit Logger; it puts your " +
                    "previous data back when it starts."
            }
        }
        // Nothing may carry over from the old file (a stray -wal would be replayed onto the restored one).
        sideFiles(dbFile).forEach { it.delete() }
        restoreDir.deleteRecursively()
        restart()
    }

    /** Delete all data: removes every restore safety copy, set-aside database, the marker and the staging folder. */
    fun deleteSafetyCopies(): Int {
        restoreDir.deleteRecursively()
        return safetyCopies(ctx).deleteAll()
    }

    private fun rename(from: File, to: File, moved: MutableList<Pair<File, File>>) {
        if (!from.renameTo(to)) throw IOException("could not move ${from.name} to ${to.name}")
        moved += from to to
    }

    private fun sideFiles(db: File) = listOf("-wal", "-shm", "-journal").map { File(db.path + it) }

    /** Relaunches the app in a fresh process: every singleton (database, store, caches) starts over on the new file. */
    private fun restart(): Nothing = restartApp(ctx, "restore")
}
