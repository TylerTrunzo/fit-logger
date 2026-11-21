package com.fitlogger.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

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

    companion object {
        fun open(context: Context): FitDatabase =
            Room.databaseBuilder(context.applicationContext, FitDatabase::class.java, "fitlogger.db").build()
    }
}
