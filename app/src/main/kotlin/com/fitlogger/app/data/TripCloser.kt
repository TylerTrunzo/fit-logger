package com.fitlogger.app.data

import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.record.TripSummary

/** A trip is flagged short when the engine ran under a minute (or never reported running). */
internal fun isShortTrip(summary: TripSummary): Boolean = (summary.numbers["engine_on_s"] ?: 0.0) < 60.0

/** Closes trips the app left open (killed mid-trip). Run once at startup, before a new recording starts. */
object TripCloser {
    const val REASON = "interrupted"

    /** Closes every open trip: end = its last sample (or its start if none), with a summary. Returns how many. */
    fun closeInterrupted(store: TripStore): Int {
        val ids = store.openTripIds()
        for (id in ids) {
            val startMs = checkNotNull(store.tripStartMs(id)) { "open trip $id has no start" }
            val endMs = store.lastSampleMs(id)?.coerceAtLeast(startMs) ?: startMs
            store.insertEvent(id, TripEvent(endMs, "app_restart", "trip left open; closed at its last sample"))
            val summary = TripSummarizer.summarize(startMs, endMs, store.samples(id), store.once(id), store.events(id), REASON)
            store.closeTrip(id, endMs, REASON, summary, emptyList(), isShortTrip(summary))
        }
        return ids.size
    }
}
