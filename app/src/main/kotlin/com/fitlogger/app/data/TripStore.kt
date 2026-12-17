package com.fitlogger.app.data

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.PollStat
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummary
import com.fitlogger.obd.warn.PastTrip
import com.fitlogger.obd.warn.Warning

/**
 * Trip storage. Every method blocks (database I/O): call it from a background dispatcher, never the main thread.
 * [RoomTripStore] is the real one; the logic around it ([RoomRecordSink], [TripCloser]) is tested against a fake.
 */
interface TripStore {
    /** Creates a trip with no end; returns its id. */
    fun openTrip(startMs: Long, utcOffsetMin: Int, zoneId: String, report: DiscoveryReport, appVersion: String): Long

    /** Trips with no end time (e.g. left open when the app was killed), oldest first. */
    fun openTripIds(): List<Long>

    /** Start time of a trip, or null when there is no such trip. */
    fun tripStartMs(tripId: Long): Long?

    fun insertSamples(tripId: Long, samples: List<Sample>)
    fun insertEvent(tripId: Long?, e: TripEvent)
    fun insertOnce(tripId: Long, r: OncePerTripRecord)

    /** The trip's samples in time order, read page by page so a long trip is never loaded at once. */
    fun samples(tripId: Long): Sequence<Sample>
    fun once(tripId: Long): List<OncePerTripRecord>
    fun events(tripId: Long): List<TripEvent>
    fun lastSampleMs(tripId: Long): Long?

    fun closeTrip(tripId: Long, endMs: Long, reason: String, summary: TripSummary, stats: List<PollStat>, shortTrip: Boolean)

    /** The stored summary of a trip, or null when there is none. */
    fun summary(tripId: Long): TripSummary?

    fun insertWarnings(tripId: Long, w: List<Warning>)

    /** The trip's warnings in time order. */
    fun warnings(tripId: Long): List<Warning>

    /** Up to [limit] closed trips with a summary and an id below [beforeTripId], newest first. */
    fun history(beforeTripId: Long, limit: Int): List<PastTrip>

    /** Latest `mil_on` reading of the most recently closed trip, or null when it has none. */
    fun lastMilOn(): Boolean?

    /** Latest stored `distance_since_clear` reading across all trips, or null. */
    fun lastDistanceSinceClearKm(): Double?

    /** [unit] is the unit the owner entered: `"km"` or `"mi"`; [km] is always kilometres. */
    fun addOdometer(tMs: Long, utcOffsetMin: Int, km: Double, unit: String)

    /** End time of a closed trip, or null when the trip is open or missing. */
    fun tripEndMs(tripId: Long): Long?

    /**
     * Up to [limit] closed trips that need weather, newest first: those with no weather row, and those whose rows are
     * all `error` fetched before [retryErrorsBefore]. `ok` and `no_location` rows are final.
     */
    fun tripsNeedingWeather(limit: Int, retryErrorsBefore: Long): List<Long>

    /** ((lat, lon) of the first GPS fix, (lat, lon) of the last), or null when the trip has no complete fix. */
    fun firstLastFix(tripId: Long): Pair<Pair<Double, Double>, Pair<Double, Double>>?

    /** Stores weather rows; a row for the same trip and `which` replaces the old one. */
    fun insertWeather(rows: List<WeatherEntity>)

    /** The trip's weather rows (start and end), whichever were stored. */
    fun weather(tripId: Long): List<WeatherEntity>

    /** Replaces the trip's tags with [tags]; throws [IllegalArgumentException] (changing nothing) for a tag not in the fixed list. */
    fun setTags(tripId: Long, tags: Set<String>)

    fun tags(tripId: Long): Set<String>

    /** Sets the trip's one note; a blank [text] deletes it. [nowMs] is stored as the last-edited time. */
    fun setNote(tripId: Long, text: String, nowMs: Long)

    fun note(tripId: Long): String?

    /** Why a trip was closed, or null when it is open or missing. */
    fun closeReason(tripId: Long): String?

    /**
     * Closed trips whose stored summary version is below [version], or that have no summary, oldest first.
     * A summary with no version field counts as version 1.
     */
    fun tripsNeedingSummary(version: Int): List<Long>

    /** Replaces the trip's summary row and nothing else (no end time, flags, tags, notes or weather). */
    fun replaceSummary(tripId: Long, summary: TripSummary)
}
