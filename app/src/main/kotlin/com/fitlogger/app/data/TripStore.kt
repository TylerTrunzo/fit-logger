package com.fitlogger.app.data

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.PollStat
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummary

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

    /** Latest stored `distance_since_clear` reading across all trips, or null. */
    fun lastDistanceSinceClearKm(): Double?

    /** [unit] is the unit the owner entered: `"km"` or `"mi"`; [km] is always kilometres. */
    fun addOdometer(tMs: Long, utcOffsetMin: Int, km: Double, unit: String)
}
