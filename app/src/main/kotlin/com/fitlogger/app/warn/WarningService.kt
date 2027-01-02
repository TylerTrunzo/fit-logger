package com.fitlogger.app.warn

import com.fitlogger.app.data.TripStore
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.warn.LiveAlerts
import com.fitlogger.obd.warn.Warning
import com.fitlogger.obd.warn.WarningRules

/** Evaluates the after-trip rules for a closed trip and stores the result. Blocking: not on the main thread. */
class WarningService(private val store: TripStore) {
    /**
     * Runs the rules over the trip's stored summary and once-per-trip reads with the 30 trips before it, stores the
     * warnings (`live = false`) and returns every warning of the trip, live ones included. An after-trip warning of a
     * rule already alerted live is still stored: the two answer different questions (during the drive / over the trip).
     * A trip without a stored summary gets no after-trip warnings.
     */
    fun afterTrip(tripId: Long, endMs: Long): List<Warning> {
        val summary = store.summary(tripId) ?: return store.warnings(tripId)
        val found = WarningRules.evaluate(endMs, summary, store.once(tripId), store.history(tripId, HISTORY))
        store.insertWarnings(tripId, found)
        return store.warnings(tripId)
    }

    private companion object {
        /** More than the rules use at once: the coolant rule skips trips that were short or never got up to speed. */
        const val HISTORY = 100
    }
}

/**
 * Live alerts of the trip being recorded: one [LiveAlerts] per trip (a new one when the trip changes), each raised
 * alert stored as a live warning and as a `warning` event at the moment it fired. Blocking: not on the main thread.
 */
class LiveWarnings(private val store: TripStore) {
    private var currentTripId: Long? = null
    private var alerts: LiveAlerts? = null
    private val raised = ArrayList<Warning>()

    /** Alerts raised so far on the current trip. */
    val active: List<Warning> get() = raised.toList()

    /**
     * Returns the alerts newly raised by this reading of trip [tripId]. The same trip id (e.g. after a reconnect) keeps
     * its alerts and what they already raised; a different trip id starts fresh, seeded from the last closed trip.
     */
    fun onRecording(tripId: Long, latest: Map<String, Pair<Double, Long>>, nowMs: Long): List<Warning> {
        if (tripId != currentTripId || alerts == null) {
            currentTripId = tripId
            raised.clear()
            alerts = LiveAlerts(store.lastMilOn())
        }
        val fresh = alerts!!.update(latest, nowMs)
        if (fresh.isNotEmpty()) {
            store.insertWarnings(tripId, fresh)
            for (w in fresh) store.insertEvent(tripId, TripEvent(w.tMs, "warning", w.detail))
            raised += fresh
        }
        return fresh
    }
}
