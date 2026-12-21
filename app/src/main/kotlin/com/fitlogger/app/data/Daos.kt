package com.fitlogger.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

/** One closed trip for the Trips list. */
data class ClosedTripRow(
    val id: Long,
    val startMs: Long,
    val endMs: Long,
    val utcOffsetMin: Int,
    val closeReason: String?,
    val shortTrip: Boolean,
    val summaryJson: String?,
)

/** A closed trip's id and its summary JSON (null when it has none). */
data class SummaryRef(val id: Long, val json: String?)

/** One closed trip for an export. */
data class ExportTripRow(val id: Long, val startMs: Long, val endMs: Long, val utcOffsetMin: Int, val closeReason: String?)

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

    /** Closed trips, newest first, each with its summary JSON (null when none was stored). */
    @Query(
        "SELECT t.id AS id, t.startMs AS startMs, t.endMs AS endMs, t.utcOffsetMin AS utcOffsetMin, " +
            "t.closeReason AS closeReason, t.shortTrip AS shortTrip, s.json AS summaryJson " +
            "FROM trip t LEFT JOIN trip_summary s ON s.tripId = t.id WHERE t.endMs IS NOT NULL " +
            "ORDER BY t.startMs DESC, t.id DESC",
    )
    fun closedTrips(): List<ClosedTripRow>

    /** Closed trips starting in [fromMs, toMs), oldest first. */
    @Query(
        "SELECT id, startMs, endMs, utcOffsetMin, closeReason FROM trip " +
            "WHERE endMs IS NOT NULL AND startMs >= :fromMs AND startMs < :toMs ORDER BY startMs, id",
    )
    fun closedTripsStarting(fromMs: Long, toMs: Long): List<ExportTripRow>

    /** Closed trips with a stored summary and id below [beforeId], newest first. */
    @Query(
        "SELECT t.id AS id, t.startMs AS startMs, t.endMs AS endMs, t.utcOffsetMin AS utcOffsetMin, " +
            "t.closeReason AS closeReason, t.shortTrip AS shortTrip, s.json AS summaryJson " +
            "FROM trip t JOIN trip_summary s ON s.tripId = t.id WHERE t.endMs IS NOT NULL AND t.id < :beforeId " +
            "ORDER BY t.id DESC LIMIT :limit",
    )
    fun closedBefore(beforeId: Long, limit: Int): List<ClosedTripRow>

    @Query("SELECT closeReason FROM trip WHERE id = :tripId")
    fun closeReason(tripId: Long): String?

    /** Closed trips, oldest first, each with its summary JSON (null when none), for the version check. */
    @Query(
        "SELECT t.id AS id, s.json AS json FROM trip t LEFT JOIN trip_summary s ON s.tripId = t.id " +
            "WHERE t.endMs IS NOT NULL ORDER BY t.startMs, t.id",
    )
    fun summaryRefs(): List<SummaryRef>

    @Query("SELECT endMs FROM trip WHERE id = :tripId")
    fun endMs(tripId: Long): Long?

    /** Closed trips with no `trip_weather` row, or only `error` rows fetched before [cutoffMs], newest first. */
    @Query(
        "SELECT id FROM trip WHERE endMs IS NOT NULL AND id NOT IN " +
            "(SELECT tripId FROM trip_weather WHERE status != 'error' OR fetchedMs >= :cutoffMs) " +
            "ORDER BY id DESC LIMIT :limit",
    )
    fun needingWeather(limit: Int, cutoffMs: Long): List<Long>

    @Query("SELECT MAX(endMs) FROM trip WHERE endMs IS NOT NULL")
    fun lastEndMs(): Long?

    @Query("SELECT json FROM trip_summary WHERE tripId = :tripId")
    fun summaryJson(tripId: Long): String?

    @Query("SELECT * FROM odometer ORDER BY tMs, id")
    fun odometer(): List<OdometerEntity>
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

    /** The newest raw sample of ([source], [key]) with a hex payload in [[minMs], [maxMs]]; only trips overlapping that window are searched (index use). */
    @Query(
        "SELECT * FROM sample WHERE raw IS NOT NULL AND tMs <= :maxMs AND tMs >= :minMs AND tripId IN " +
            "(SELECT id FROM trip WHERE startMs <= :maxMs AND (endMs IS NULL OR endMs >= :minMs)) AND channelId IN " +
            "(SELECT id FROM channel WHERE source = :source AND `key` = :key) ORDER BY tMs DESC, id DESC LIMIT 1",
    )
    fun latestRaw(source: String, key: String, maxMs: Long, minMs: Long): SampleEntity?

    /** The first (or, with [newest], the last) GPS reading of [key] that has a value: its time and value. */
    @Query(
        "SELECT tMs, value FROM sample WHERE tripId = :tripId AND value IS NOT NULL AND channelId IN " +
            "(SELECT id FROM channel WHERE source = 'GPS' AND `key` = :key) " +
            "ORDER BY CASE WHEN :newest THEN -tMs ELSE tMs END, id LIMIT 1",
    )
    fun gpsEdge(tripId: Long, key: String, newest: Boolean): GpsReading?

    @Query(
        "SELECT value FROM sample WHERE tripId = :tripId AND tMs = :tMs AND value IS NOT NULL AND channelId IN " +
            "(SELECT id FROM channel WHERE source = 'GPS' AND `key` = :key) ORDER BY id LIMIT 1",
    )
    fun gpsValueAt(tripId: Long, key: String, tMs: Long): Double?

    @Query("SELECT MAX(tMs) FROM sample WHERE tripId = :tripId")
    fun lastMs(tripId: Long): Long?

    /**
     * Newest trip first, newest sample first. A sub-select (not a join) on the channel keeps the plan on the
     * (tripId, tMs) index walked backwards, so SQLite stops at the first match instead of sorting every sample.
     */
    @Query(
        "SELECT value FROM sample WHERE channelId IN (SELECT id FROM channel WHERE `key` = 'distance_since_clear') " +
            "AND value IS NOT NULL ORDER BY tripId DESC, tMs DESC LIMIT 1",
    )
    fun lastDistanceSinceClear(): Double?

    /** Latest `mil_on` reading of the most recently closed trip, or null when it has none. */
    @Query(
        "SELECT value FROM sample WHERE tripId = (SELECT id FROM trip WHERE endMs IS NOT NULL ORDER BY id DESC LIMIT 1) " +
            "AND channelId IN (SELECT id FROM channel WHERE `key` = 'mil_on') AND value IS NOT NULL ORDER BY tMs DESC LIMIT 1",
    )
    fun lastMilOn(): Double?
}

@Dao
interface EventDao {
    @Insert fun insert(e: EventEntity)

    @Query("SELECT * FROM event WHERE tripId = :tripId ORDER BY tMs, id")
    fun forTrip(tripId: Long): List<EventEntity>

    /** Events in [fromMs, toMs), trip events and events between trips alike. */
    @Query("SELECT * FROM event WHERE tMs >= :fromMs AND tMs < :toMs ORDER BY tMs, id")
    fun inRange(fromMs: Long, toMs: Long): List<EventEntity>

    @Insert fun insertOnce(r: OncePerTripEntity)

    @Query("SELECT * FROM once_per_trip WHERE tripId = :tripId ORDER BY tMs, id")
    fun onceForTrip(tripId: Long): List<OncePerTripEntity>
}

@Dao
interface WarningDao {
    @Insert fun insert(w: WarningEntity): Long

    @Query("SELECT * FROM warning WHERE tripId = :tripId ORDER BY tMs, id")
    fun forTrip(tripId: Long): List<WarningEntity>
}

/** Weather, tags and the note of a trip. */
@Dao
interface ContextDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsertWeather(w: WeatherEntity)

    @Query("SELECT * FROM trip_weather WHERE tripId = :tripId ORDER BY which DESC")
    fun weatherForTrip(tripId: Long): List<WeatherEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertTag(t: TagEntity)

    @Query("DELETE FROM trip_tag WHERE tripId = :tripId AND tag = :tag")
    fun deleteTag(tripId: Long, tag: String)

    @Query("DELETE FROM trip_tag WHERE tripId = :tripId")
    fun deleteTags(tripId: Long)

    @Query("DELETE FROM trip_note WHERE tripId = :tripId")
    fun deleteNote(tripId: Long)

    @Query("SELECT * FROM trip_tag WHERE tripId = :tripId ORDER BY tag")
    fun tagsForTrip(tripId: Long): List<TagEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE) fun upsertNote(n: NoteEntity)

    @Query("SELECT * FROM trip_note WHERE tripId = :tripId")
    fun noteForTrip(tripId: Long): NoteEntity?
}

@Dao
interface ScanDao {
    @Insert fun insertRun(r: ScanRunEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE) fun updateRun(r: ScanRunEntity)

    @Query("SELECT * FROM scan_run WHERE id = :runId")
    fun run(runId: Long): ScanRunEntity?

    /**
     * Every run, newest first (a handful of rows). Which run of a kind is shown or resumed is chosen from these by
     * [com.fitlogger.app.scan.ScanServiceLogic.latestOfKind] and [com.fitlogger.app.scan.ScanServiceLogic.runToResume],
     * so a null `kind` (a run from before v0.4.0) reads as the standard scan in one place.
     */
    @Query("SELECT * FROM scan_run ORDER BY startedMs DESC, id DESC")
    fun runs(): List<ScanRunEntity>

    @Insert fun insertReplies(replies: List<ScanReplyEntity>)

    @Query("SELECT * FROM scan_reply WHERE runId = :runId ORDER BY tMs, id")
    fun repliesForRun(runId: Long): List<ScanReplyEntity>

    /** One page of [runId]'s replies after [afterId], in insertion order, so an export streams them. */
    @Query("SELECT * FROM scan_reply WHERE runId = :runId AND id > :afterId ORDER BY id LIMIT :limit")
    fun repliesAfter(runId: Long, afterId: Long, limit: Int): List<ScanReplyEntity>

    /** Fills the VIN decoded from the stored engine reply. */
    @Query("UPDATE scan_run SET vin = :vin WHERE id = :runId")
    fun setVin(runId: Long, vin: String)

    /** Changes a run's status in place (unlike [updateRun], which replaces the row). */
    @Query("UPDATE scan_run SET status = :status, pauseReason = :pauseReason, finishedMs = :finishedMs WHERE id = :runId")
    fun setRunStatus(runId: Long, status: String, pauseReason: String?, finishedMs: Long?)

    /** (module, request) of every stored reply of [runId]: where a resumed run continues. */
    @Query("SELECT module, request FROM scan_reply WHERE runId = :runId")
    fun doneRequests(runId: Long): List<ScanDone>

    /** Raw replies of [runId] to [request] (e.g. discovery's `22F190`). */
    @Query("SELECT response FROM scan_reply WHERE runId = :runId AND request = :request")
    fun responsesTo(runId: Long, request: String): List<String>

    /** (module, request, response) of [runId]'s replies to any of [requests] (the discovery probes). */
    @Query("SELECT module, request, response FROM scan_reply WHERE runId = :runId AND request IN (:requests)")
    fun repliesTo(runId: Long, requests: List<String>): List<ScanProbeReply>

    /** Identifiers of [module]'s [outcome] replies to [service]. */
    @Query("SELECT ident FROM scan_reply WHERE runId = :runId AND module = :module AND service = :service AND outcome = :outcome")
    fun idents(runId: Long, module: String, service: Int, outcome: String): List<String>

    /** Raw positive replies of [module] to the given services. */
    @Query(
        "SELECT response FROM scan_reply WHERE runId = :runId AND module = :module AND service IN (:services) " +
            "AND outcome = 'positive'",
    )
    fun positiveResponses(runId: Long, module: String, services: List<Int>): List<String>

    @Query("SELECT COUNT(*) FROM scan_reply WHERE runId = :runId")
    fun replyCount(runId: Long): Int
}

/** One stored (module, request) pair of a scan. */
data class ScanDone(val module: String, val request: String)

/** One stored reply to a discovery probe: its [module], [request] and raw [response]. */
data class ScanProbeReply(val module: String, val request: String, val response: String)

/** One GPS reading: [tMs] and its non-null [value]. */
data class GpsReading(val tMs: Long, val value: Double)

@Dao
interface FuelDao {
    @Insert fun insert(f: FuelUpEntity): Long

    @Update fun update(f: FuelUpEntity)

    @Query("DELETE FROM fuel_up WHERE id = :id") fun delete(id: Long)

    @Query("SELECT * FROM fuel_up ORDER BY tMs, id") fun all(): List<FuelUpEntity>
}
