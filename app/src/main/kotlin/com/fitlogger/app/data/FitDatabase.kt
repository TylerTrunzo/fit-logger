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
    version = 1,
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
        @Volatile private var instance: FitDatabase? = null

        fun open(context: Context): FitDatabase =
            Room.databaseBuilder(context.applicationContext, FitDatabase::class.java, "fitlogger.db").build()

        /** The process-wide database (opening is lazy in Room, so this does no I/O itself). */
        fun get(context: Context): FitDatabase =
            instance ?: synchronized(this) { instance ?: open(context).also { instance = it } }
    }
}
