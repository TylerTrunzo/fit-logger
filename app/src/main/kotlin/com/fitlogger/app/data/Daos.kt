package com.fitlogger.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** Blocking DAOs: [TripStore] is called from a background dispatcher. */
@Dao
interface TripDao {
    @Insert fun insert(trip: TripEntity): Long

    @Query("SELECT id FROM trip WHERE endMs IS NULL ORDER BY startMs, id")
    fun openTripIds(): List<Long>

    @Query("SELECT startMs FROM trip WHERE id = :tripId")
    fun startMs(tripId: Long): Long?

    @Query("UPDATE trip SET endMs = :endMs, closeReason = :reason, shortTrip = :shortTrip WHERE id = :tripId")
    fun close(tripId: Long, endMs: Long, reason: String, shortTrip: Boolean)

    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertSummary(s: SummaryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertPollStats(s: List<PollStatEntity>)

    @Insert fun insertOdometer(o: OdometerEntity)
}

@Dao
interface ChannelDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insert(c: ChannelEntity): Long

    @Query("SELECT * FROM channel") fun all(): List<ChannelEntity>

    @Query("SELECT id FROM channel WHERE source = :source AND `key` = :key")
    fun id(source: String, key: String): Int?
}

@Dao
interface SampleDao {
    @Insert fun insert(samples: List<SampleEntity>)

    /** Keyset page: samples after (afterT, afterId) in (tMs, id) order. */
    @Query(
        "SELECT * FROM sample WHERE tripId = :tripId AND (tMs > :afterT OR (tMs = :afterT AND id > :afterId)) " +
            "ORDER BY tMs, id LIMIT :limit",
    )
    fun page(tripId: Long, afterT: Long, afterId: Long, limit: Int): List<SampleEntity>

    @Query("SELECT MAX(tMs) FROM sample WHERE tripId = :tripId")
    fun lastMs(tripId: Long): Long?

    /** Newest trip first, newest sample first, so the (tripId, tMs) index lets SQLite stop at the first match. */
    @Query(
        "SELECT s.value FROM sample s JOIN channel c ON c.id = s.channelId " +
            "WHERE c.`key` = 'distance_since_clear' AND s.value IS NOT NULL ORDER BY s.tripId DESC, s.tMs DESC LIMIT 1",
    )
    fun lastDistanceSinceClear(): Double?
}

@Dao
interface EventDao {
    @Insert fun insert(e: EventEntity)

    @Query("SELECT * FROM event WHERE tripId = :tripId ORDER BY tMs, id")
    fun forTrip(tripId: Long): List<EventEntity>

    @Insert fun insertOnce(r: OncePerTripEntity)

    @Query("SELECT * FROM once_per_trip WHERE tripId = :tripId ORDER BY tMs, id")
    fun onceForTrip(tripId: Long): List<OncePerTripEntity>
}
