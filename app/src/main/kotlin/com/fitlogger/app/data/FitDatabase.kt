package com.fitlogger.app.data

import android.content.Context
import android.content.Intent
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import android.util.Log
import com.fitlogger.app.TripService
import com.fitlogger.app.restartApp
import com.fitlogger.app.backup.SafetyCopies
import com.fitlogger.app.backup.fsyncDirectory
import com.fitlogger.app.backup.safetyCopies
import com.fitlogger.app.ui.Prefs
import java.io.File
import java.io.IOException

/**
 * The trip database. The schema of every version is exported to `app/schemas/` and committed; a new version needs a
 * real migration (destructive fallback is forbidden: an update must never lose trips).
 */
@Database(
    entities = [
        TripEntity::class, ChannelEntity::class, SampleEntity::class, EventEntity::class, OncePerTripEntity::class,
        PollStatEntity::class, SummaryEntity::class, OdometerEntity::class,
        WarningEntity::class, WeatherEntity::class, TagEntity::class, NoteEntity::class,
        ScanRunEntity::class, ScanReplyEntity::class, FuelUpEntity::class,
    ],
    // 1 -> 2 only adds tables, 2 -> 3 only adds the nullable `scan_run.kind`, 3 -> 4 only adds the `fuel_up` table; Room generates both migrations from the
    // committed schemas (never destructive) and chains them for an older file.
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4)],
    version = FitDatabase.SCHEMA_VERSION,
    exportSchema = true,
)
abstract class FitDatabase : RoomDatabase() {
    abstract fun trips(): TripDao
    abstract fun channels(): ChannelDao
    abstract fun samples(): SampleDao
    abstract fun events(): EventDao
    abstract fun warnings(): WarningDao
    abstract fun context(): ContextDao
    abstract fun scans(): ScanDao
    abstract fun fuel(): FuelDao

    /**
     * Writes a consistent copy of the open database to [file] with `VACUUM INTO` (an existing [file] is replaced).
     * Blocking; not on the main thread.
     */
    fun snapshotTo(file: File) {
        if (file.exists() && !file.delete()) throw IOException("could not replace $file")
        val path = file.absolutePath.replace("'", "''")
        openHelper.writableDatabase.execSQL("VACUUM INTO '$path'")
    }

    /** What the start does about a damaged file that an earlier process could not move aside. */
    internal enum class DamagedStartup {
        /** No such file: open as usual. */
        Normal,
        /** The retried move worked: open as usual (a fresh database, like the moved case). */
        MovedNow,
        /** It is still in place: the database is unusable in this process, and the app stays up (no restart). */
        StillInPlace,
    }

    companion object {
        private const val TAG = "FitDatabase"

        /** Room schema version; also what a backup's manifest records and what a restore compares against. */
        const val SCHEMA_VERSION = 4
        const val NAME = "fitlogger.db"

        @Volatile private var instance: FitDatabase? = null
        /** Set while a restore swaps the database file: nothing in this process may open or use the database. */
        @Volatile private var swapping = false
        /** Set once a damaged database was set aside: this process must not touch the database again (it restarts). */
        @Volatile private var damaged = false
        /** Set when a damaged file is still at the live path at startup: unusable in this process, no restart. */
        @Volatile private var damagedInPlace = false

        /** Why the database may not be used in this process, or null when it may. Pure: tested on the JVM. */
        internal fun blockReason(swapping: Boolean, damaged: Boolean, inPlace: Boolean = false): String? = when {
            inPlace -> "the database is damaged and could not be moved aside; restore from a backup in Settings \u2192 Backups"
            damaged -> "database was damaged and set aside; the app restarts"
            swapping -> "database is being restored"
            else -> null
        }

        /** Why the database may not be used in this process right now, or null (no I/O; a first open may still refuse). */
        fun unusableReason(): String? = blockReason(swapping, damaged, damagedInPlace)

        /** Throws when [blockReason] says the database may not be used now. */
        internal fun checkUsable() {
            unusableReason()?.let { throw IllegalStateException(it) }
        }

        /** Pure: [retryMove] (true when the file moved) runs only when [flagSet]. Tested on the JVM. */
        internal fun startupDecision(flagSet: Boolean, retryMove: () -> Boolean): DamagedStartup = when {
            !flagSet -> DamagedStartup.Normal
            retryMove() -> DamagedStartup.MovedNow
            else -> DamagedStartup.StillInPlace
        }

        private fun build(context: Context): FitDatabase {
            val ctx = context.applicationContext
            return Room.databaseBuilder(ctx, FitDatabase::class.java, NAME)
                // Android's default corruption handler deletes the file; ours sets it aside and tells the owner.
                .openHelperFactory(
                    SetAsideOnCorruptionFactory(
                        saveMessage = { text -> saveDamagedMessage(ctx, text) },
                        afterSetAside = { afterCorruptSetAside(ctx) },
                    ) { file -> setAsideCorrupt(ctx, file) },
                )
                .build()
        }

        /**
         * Saves the "damaged" message, committed synchronously; the not-moved text also sets
         * [Prefs.KEY_DB_DAMAGED_IN_PLACE] in the same commit. Throws when the commit fails (the caller logs it).
         */
        private fun saveDamagedMessage(ctx: Context, text: String) {
            val edit = Prefs.app(ctx).edit().putString(Prefs.KEY_DB_DAMAGED, text)
            if (text == DAMAGED_NOT_MOVED_MESSAGE) edit.putBoolean(Prefs.KEY_DB_DAMAGED_IN_PLACE, true)
            if (!edit.commit()) throw IOException("could not save the damaged-database message")
        }

        /**
         * Before Room opens anything: a damaged file an earlier process could not move is moved now, while no
         * connection holds it (message first, as in the callback). Still stuck, the database is refused for this
         * process without a restart, so the app stays up, shows the message and can restore.
         */
        private fun handleDamagedInPlace(ctx: Context) {
            val decision = startupDecision(damagedInPlaceFlag(ctx)) {
                Log.w(TAG, "a damaged database was left in place; retrying the move")
                SetAsideOnCorruptionFactory.handleCorruption(
                    ctx.getDatabasePath(NAME).path, {}, { saveDamagedMessage(ctx, it) }, { setAsideCorrupt(ctx, it) },
                ) == SetAsideResult.MOVED
            }
            when (decision) {
                DamagedStartup.Normal -> Unit
                DamagedStartup.MovedNow -> setDamagedInPlaceFlag(ctx, false)
                DamagedStartup.StillInPlace -> {
                    damagedInPlace = true
                    damaged = true
                    throw IllegalStateException(unusableReason())
                }
            }
        }

        /** Whether a damaged file is recorded as still at the live path ([Prefs.KEY_DB_DAMAGED_IN_PLACE]). */
        internal fun damagedInPlaceFlag(ctx: Context): Boolean = Prefs.app(ctx).getBoolean(Prefs.KEY_DB_DAMAGED_IN_PLACE, false)

        /**
         * Sets or clears [Prefs.KEY_DB_DAMAGED_IN_PLACE] (committed synchronously). A restore clears it once it has
         * moved the live file aside, and sets it back if it rolls that move back.
         */
        internal fun setDamagedInPlaceFlag(ctx: Context, on: Boolean) {
            val edit = Prefs.app(ctx).edit()
            if (on) edit.putBoolean(Prefs.KEY_DB_DAMAGED_IN_PLACE, true) else edit.remove(Prefs.KEY_DB_DAMAGED_IN_PLACE)
            if (!edit.commit()) Log.e(TAG, "could not save the in-place flag")
        }

        private fun setAsideCorrupt(ctx: Context, file: File) {
            val copies = safetyCopies(ctx)
            val moved = SafetyCopies(file, copies.marker, ::fsyncDirectory).setAsideCorrupt(System.currentTimeMillis())
            Log.e(TAG, "damaged database set aside as ${moved.name}")
        }

        /**
         * After a damaged file was set aside (or could not be moved), Room would quietly reopen a file under writers
         * whose channel-id cache and open trip id belong to the old one (mislabelled, mis-attributed samples), or every
         * later call would fail with no word to the owner. So: block every further use in this process, drop the store
         * and its cache, ask the trip service to stop, and restart the app like a restore does; the next start shows
         * the saved message ([DAMAGED_MESSAGE] or [DAMAGED_NOT_MOVED_MESSAGE]) and begins on a clean database (when the
         * file did not move, it first retries the move and, if that fails too, stays up without the database instead
         * of restarting again). No locks are taken here (SQLite calls this from whichever thread hit the damage, possibly
         * while holding other locks).
         */
        private fun afterCorruptSetAside(ctx: Context) {
            damaged = true
            instance = null
            RoomTripStore.forget()
            runCatching { ctx.startService(Intent(ctx, TripService::class.java).setAction(TripService.ACTION_STOP)) }
            restartApp(ctx, "damaged database")
        }

        const val DAMAGED_MESSAGE =
            "The database was damaged. It was set aside; restore from a backup in Settings \u2192 Backups."
        const val DAMAGED_NOT_MOVED_MESSAGE =
            "The database was damaged and could not be moved aside. It was left in place (not deleted). " +
                "Restore from a backup in Settings \u2192 Backups."

        /**
         * Opens the database, first finishing or undoing a restore swap that a previous process left (see
         * [SafetyCopies]): a swap that died with the live file moved aside puts the safety copy back; a restored
         * file is opened once to confirm it, and if it will not open it is set aside and the safety copy returns.
         * Each recovery leaves a one-time message under [Prefs.KEY_RESTORE_RECOVERY]. No I/O when no swap is pending.
         * Before all that, a damaged file an earlier process could not move aside is moved now; if it still cannot
         * be moved this throws and the database stays refused for the process (see [handleDamagedInPlace]).
         */
        fun open(context: Context): FitDatabase {
            val ctx = context.applicationContext
            handleDamagedInPlace(ctx)
            val copies = safetyCopies(ctx)
            // A pending "database damaged" message means the live file was set aside on purpose (not a lost restore).
            val damagedPending = Prefs.app(ctx).getString(Prefs.KEY_DB_DAMAGED, null) != null
            when (copies.beforeOpen(damagedPending)) {
                SafetyCopies.BeforeOpen.Normal -> return build(ctx)
                SafetyCopies.BeforeOpen.ClearMarker -> {
                    copies.clearMarker()
                    return build(ctx)
                }
                SafetyCopies.BeforeOpen.PutSafetyBack -> {
                    Log.w(TAG, "restore swap was interrupted; putting the safety copy back")
                    copies.recover(setAside = false, putBack = true)
                    copies.clearMarker()
                    recoveryMessage(ctx, "The last restore was interrupted, so your data from before it was put back.")
                    return build(ctx)
                }
                SafetyCopies.BeforeOpen.VerifyOpen -> Unit
            }
            val db = build(ctx)
            val opened = try {
                db.openHelper.writableDatabase
                true
            } catch (e: Exception) {
                Log.e(TAG, "restored database does not open", e)
                false
            }
            return when (SafetyCopies.afterOpen(opened, copies.safety.exists())) {
                SafetyCopies.AfterOpen.Confirmed -> {
                    copies.clearMarker()
                    db
                }
                SafetyCopies.AfterOpen.SetAsideAndPutSafetyBack, SafetyCopies.AfterOpen.SetAside -> {
                    runCatching { db.close() }
                    val putBack = copies.safety.exists()
                    copies.recover(setAside = true, putBack = putBack)
                    copies.clearMarker()
                    recoveryMessage(
                        ctx,
                        if (putBack) "The restored backup could not be opened, so your data from before the restore was put back."
                        else "The restored backup could not be opened. It was set aside; the backup file itself is unchanged.",
                    )
                    build(ctx)
                }
            }
        }

        private fun recoveryMessage(ctx: Context, text: String) {
            Prefs.app(ctx).edit().putString(Prefs.KEY_RESTORE_RECOVERY, text).commit()
        }

        /**
         * The process-wide database (opening is lazy in Room, so this does no I/O itself). Refused during a restore
         * swap and after a damaged database was set aside.
         */
        fun get(context: Context): FitDatabase {
            checkUsable()
            return instance ?: synchronized(this) {
                checkUsable()
                instance ?: open(context).also { instance = it }
            }
        }

        /**
         * For a restore: checkpoints the WAL into the main file, closes the database and forgets it, and blocks
         * [get] until [endSwap]. Blocking; not on the main thread.
         */
        internal fun closeForSwap() = synchronized(this) {
            swapping = true
            instance?.let { db ->
                runCatching {
                    db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
                }
                db.close()
            }
            instance = null
            RoomTripStore.forget()
        }

        /** Re-allows [get] after a swap that was rolled back (the next [get] opens the file afresh). */
        internal fun endSwap() = synchronized(this) { swapping = false }
    }
}
