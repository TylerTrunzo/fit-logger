package com.fitlogger.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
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
        /** Room schema version; also what a backup's manifest records and what a restore compares against. */
        const val SCHEMA_VERSION = 1
        const val NAME = "fitlogger.db"

        @Volatile private var instance: FitDatabase? = null
        /** Set while a restore swaps the database file: nothing in this process may open or use the database. */
        @Volatile private var swapping = false

        fun open(context: Context): FitDatabase =
            Room.databaseBuilder(context.applicationContext, FitDatabase::class.java, NAME).build()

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
