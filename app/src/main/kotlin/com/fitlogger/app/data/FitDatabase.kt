package com.fitlogger.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import android.util.Log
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
    ],
    version = FitDatabase.SCHEMA_VERSION,
    exportSchema = true,
)
abstract class FitDatabase : RoomDatabase() {
    abstract fun trips(): TripDao
    abstract fun channels(): ChannelDao
    abstract fun samples(): SampleDao
    abstract fun events(): EventDao

    /**
     * Writes a consistent copy of the open database to [file] with `VACUUM INTO` (an existing [file] is replaced).
     * Blocking; not on the main thread.
     */
    fun snapshotTo(file: File) {
        if (file.exists() && !file.delete()) throw IOException("could not replace $file")
        val path = file.absolutePath.replace("'", "''")
        openHelper.writableDatabase.execSQL("VACUUM INTO '$path'")
    }

    companion object {
        private const val TAG = "FitDatabase"

        /** Room schema version; also what a backup's manifest records and what a restore compares against. */
        const val SCHEMA_VERSION = 1
        const val NAME = "fitlogger.db"

        @Volatile private var instance: FitDatabase? = null
        /** Set while a restore swaps the database file: nothing in this process may open or use the database. */
        @Volatile private var swapping = false

        private fun build(context: Context): FitDatabase {
            val ctx = context.applicationContext
            return Room.databaseBuilder(ctx, FitDatabase::class.java, NAME)
                // Android's default corruption handler deletes the file; ours sets it aside and tells the owner.
                .openHelperFactory(SetAsideOnCorruptionFactory { file -> setAsideCorrupt(ctx, file) })
                .build()
        }

        private fun setAsideCorrupt(ctx: Context, file: File) {
            val copies = safetyCopies(ctx)
            val moved = SafetyCopies(file, copies.marker, ::fsyncDirectory).setAsideCorrupt(System.currentTimeMillis())
            Log.e(TAG, "damaged database set aside as ${moved.name}")
            Prefs.app(ctx).edit().putString(Prefs.KEY_DB_DAMAGED, DAMAGED_MESSAGE).commit()
        }

        const val DAMAGED_MESSAGE =
            "The database was damaged. It was set aside; restore from a backup in Settings \u2192 Backups."

        /**
         * Opens the database, first finishing or undoing a restore swap that a previous process left (see
         * [SafetyCopies]): a swap that died with the live file moved aside puts the safety copy back; a restored
         * file is opened once to confirm it, and if it will not open it is set aside and the safety copy returns.
         * Each recovery leaves a one-time message under [Prefs.KEY_RESTORE_RECOVERY]. No I/O when no swap is pending.
         */
        fun open(context: Context): FitDatabase {
            val ctx = context.applicationContext
            val copies = safetyCopies(ctx)
            when (copies.beforeOpen()) {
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

        /** The process-wide database (opening is lazy in Room, so this does no I/O itself). Refused during a restore swap. */
        fun get(context: Context): FitDatabase {
            check(!swapping) { "database is being restored" }
            return instance ?: synchronized(this) {
                check(!swapping) { "database is being restored" }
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

        internal fun isSwapping() = swapping
    }
}
