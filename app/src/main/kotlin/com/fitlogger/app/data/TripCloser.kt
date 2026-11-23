package com.fitlogger.app.data

import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.record.TripSummary

/** A trip is flagged short when the engine ran under a minute (or never reported running). */
internal fun isShortTrip(summary: TripSummary): Boolean = (summary.numbers["engine_on_s"] ?: 0.0) < 60.0

/** Closes trips the app left open (killed mid-trip). Run once at startup, before a new recording starts. */
object TripCloser {
    const val REASON = "interrupted"

    /** Flag added to a trip whose summary could not be computed (it is closed with an all-empty summary instead). */
    const val SUMMARY_FAILED = "summary failed"

    /**
     * Closes every open trip: end = its last sample (or its start if none), with a summary. Returns how many were
     * closed. Never throws for one bad trip: a summary that cannot be computed (e.g. a damaged channel dictionary)
     * becomes an empty one flagged [SUMMARY_FAILED], and a trip that cannot be closed at all is skipped (it is retried
     * at the next startup) so the others close and logging goes on. [onError] hears about each such failure.
     */
    fun closeInterrupted(store: TripStore, onError: (tripId: Long, e: Exception) -> Unit = { _, _ -> }): Int {
        var closed = 0
        for (id in store.openTripIds()) {
            try {
                val startMs = checkNotNull(store.tripStartMs(id)) { "open trip $id has no start" }
                val endMs = store.lastSampleMs(id)?.coerceAtLeast(startMs) ?: startMs
                store.insertEvent(id, TripEvent(endMs, "app_restart", "trip left open; closed at its last sample"))
                val summary = try {
                    TripSummarizer.summarize(startMs, endMs, store.samples(id), store.once(id), store.events(id), REASON)
                } catch (e: Exception) {
                    onError(id, e)
                    null
                }
                if (summary != null) {
                    store.closeTrip(id, endMs, REASON, summary, emptyList(), isShortTrip(summary))
                } else {
                    // Nothing is claimed about a trip we could not read, not even "short".
                    store.closeTrip(id, endMs, REASON, failedSummary(startMs, endMs), emptyList(), shortTrip = false)
                }
                closed++
                // After-trip warnings for the interrupted trip (no notification). Never stops the closing.
                try {
                    com.fitlogger.app.warn.WarningService(store).afterTrip(id, endMs)
                } catch (e: Exception) {
                    onError(id, e)
                }
            } catch (e: Exception) {
                onError(id, e)
            }
        }
        return closed
    }

    /** Every summary column empty except the duration (from the stored start and end), flagged [SUMMARY_FAILED]. */
    internal fun failedSummary(startMs: Long, endMs: Long): TripSummary {
        val numbers = LinkedHashMap<String, Double?>()
        val texts = LinkedHashMap<String, String?>()
        for (key in TripSummarizer.columnDocs.keys) {
            if (key in TEXT_COLUMNS) texts[key] = null else numbers[key] = null
        }
        numbers["duration_s"] = (endMs - startMs) / 1000.0
        texts["flags"] = "$REASON; $SUMMARY_FAILED"
        return TripSummary(numbers, texts)
    }

    private val TEXT_COLUMNS = setOf("dtc_codes", "dtc_scan_status", "readiness", "flags")
}
