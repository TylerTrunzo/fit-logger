package com.fitlogger.app.data

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.PollStat
import com.fitlogger.obd.record.RecordSink
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummarizer
import java.time.Instant
import java.time.ZoneId

/**
 * [RecordSink] that writes to a [TripStore]. Samples are buffered and written in batches: a batch goes out once its
 * oldest sample has waited [flushEveryMs] (checked on every call and by [flushIfDue], which the owner should call on a
 * timer so a quiet link never holds samples longer), on [tripEnded] and on [close].
 *
 * Between trips only the most recent `ADAPTER` sample is kept; it is stored in the next trip at its own time (so the
 * summary's voltage before start works). Every other sample arriving with no trip open, GPS included, is dropped.
 *
 * Thread-safe: the recorder and the GPS callback may call from different threads. Calls block on database I/O.
 */
class RoomRecordSink(
    private val store: TripStore,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
    private val appVersion: String,
    private val flushEveryMs: Long = 2000,
    /** Called with the trip id and end time once the trip is closed. A failure is logged by the caller's hook, never thrown. */
    private val onTripClosed: (tripId: Long, endMs: Long) -> Unit = { _, _ -> },
) : RecordSink, AutoCloseable {
    private var tripId: Long? = null
    private var tripStartMs: Long? = null
    private val buffer = ArrayList<Sample>()
    private var oldestBufferedAt: Long? = null
    private var pendingAdapter: Sample? = null

    @Synchronized override fun openTripStartMs(): Long? = tripStartMs

    /** Id of the trip currently open in this sink, or null. */
    @Synchronized fun openTripId(): Long? = tripId

    @Synchronized override fun tripStarted(tMs: Long, report: DiscoveryReport) {
        flush()
        val z = zone()
        val offsetMin = z.rules.getOffset(Instant.ofEpochMilli(tMs)).totalSeconds / 60
        val id = store.openTrip(tMs, offsetMin, z.id, report, appVersion)
        tripId = id
        tripStartMs = tMs
        pendingAdapter?.let { store.insertSamples(id, listOf(it)) }
        pendingAdapter = null
    }

    @Synchronized override fun samples(batch: List<Sample>) {
        if (tripId == null) {
            batch.lastOrNull { it.source == ADAPTER }?.let { pendingAdapter = it }
        } else {
            buffer(batch)
        }
        flushIfDue()
    }

    /** GPS fixes; dropped while no trip is open. */
    fun gpsSamples(batch: List<Sample>) = openTripOnly(batch)

    /** Readings of the phone's own sensors (source PHONE); dropped while no trip is open. */
    fun phoneSamples(batch: List<Sample>) = openTripOnly(batch)

    @Synchronized private fun openTripOnly(batch: List<Sample>) {
        if (tripId != null) buffer(batch)
        flushIfDue()
    }

    private fun buffer(batch: List<Sample>) {
        if (batch.isEmpty()) return
        if (buffer.isEmpty()) oldestBufferedAt = clock()
        buffer += batch
    }

    /** Writes the buffer if its oldest sample has waited [flushEveryMs]. */
    @Synchronized fun flushIfDue() {
        val since = oldestBufferedAt ?: return
        if (clock() - since >= flushEveryMs) flush()
    }

    private fun flush() {
        val id = tripId
        if (id != null && buffer.isNotEmpty()) store.insertSamples(id, buffer.toList())
        buffer.clear()
        oldestBufferedAt = null
    }

    @Synchronized override fun event(e: TripEvent) {
        store.insertEvent(tripId, e)
        flushIfDue()
    }

    /** Writes [e] on the open trip and returns true; with no trip open nothing is written and it returns false. */
    @Synchronized fun eventOnOpenTrip(e: TripEvent): Boolean {
        if (tripId == null) return false
        event(e)
        return true
    }

    /** Dropped when no trip is open (the recorder only reads these inside a trip). */
    @Synchronized override fun oncePerTrip(r: OncePerTripRecord) {
        tripId?.let { store.insertOnce(it, r) }
    }

    @Synchronized override fun tripEnded(tMs: Long, reason: String, stats: List<PollStat>) {
        flush()
        val id = tripId ?: return
        val startMs = checkNotNull(tripStartMs)
        // The recorder may only know the time of a later connect (e.g. a reconnect whose engine never came back):
        // then the trip really ended at its last sample.
        val last = store.lastSampleMs(id)
        val endMs = if (last != null && tMs - last > MAX_TAIL_MS) last.coerceAtLeast(startMs) else tMs
        val summary = TripSummarizer.summarize(startMs, endMs, store.samples(id), store.once(id), store.events(id), reason)
        store.closeTrip(id, endMs, reason, summary, stats, isShortTrip(summary))
        tripId = null
        tripStartMs = null
        // Warnings are derived data: a failure here must never undo or hide the closed trip.
        try {
            onTripClosed(id, endMs)
        } catch (e: Exception) {
            // The trip is already closed; the hook reports its own failures.
        }
    }

    @Synchronized override fun close() = flush()

    private companion object {
        const val ADAPTER = "ADAPTER"
        const val MAX_TAIL_MS = 30_000L
    }
}
