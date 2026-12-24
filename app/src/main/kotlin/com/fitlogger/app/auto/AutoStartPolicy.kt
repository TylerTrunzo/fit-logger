package com.fitlogger.app.auto

/** Something that may start or stop looking for the adapter (or that tells the policy what the service is doing). */
sealed interface Trigger {
    data object InVehicleEnter : Trigger
    data object InVehicleExit : Trigger
    data object CarBtConnected : Trigger
    data object CarBtDisconnected : Trigger
    /** The 15 min WorkManager fallback. */
    data object Periodic : Trigger
    data object Boot : Trigger
    data object Pause : Trigger
    data object Resume : Trigger
    /** TripService has a link to the adapter. */
    data object AdapterConnected : Trigger
    /**
     * TripService ended its session: neither probing nor connected. [connected] says the session had a link to the
     * adapter, [hadTrip] that it recorded a trip (a watch after a trip counts); both false when nothing is known.
     * [linkLost]: the link dropped mid-trip and the reconnect window passed without the adapter coming back.
     */
    data class RecorderIdle(
        val connected: Boolean = false,
        val hadTrip: Boolean = false,
        val linkLost: Boolean = false,
    ) : Trigger
    /** The phone started charging (the one-time charging job fired); [onWifi] is true at home. */
    data class ChargingStarted(val onWifi: Boolean) : Trigger
    /** The phone was seen not charging: the next [ChargingStarted] counts as a new plug-in. */
    data object NotCharging : Trigger
    /** A scan owns the adapter: no trip start may be asked for. */
    data object ScanStarted : Trigger
    /**
     * The scan let go of the adapter. It clears the quiet hour and the back-off (the scan's own stop of TripService
     * must not cost either); [probe] asks for a normal probe so a running engine is logged.
     */
    data class ScanEnded(val probe: Boolean = false) : Trigger
}

/** What to tell TripService. [Probe] → `ACTION_PROBE`; [SingleAttempt] → `ACTION_PROBE` with windowMs 0. */
sealed interface Decision {
    data class Probe(val windowMs: Long, val intervalMs: Long) : Decision
    data object SingleAttempt : Decision
    /** `ACTION_STOP` with `onlyIfProbing` true: never ends a trip. */
    data object StopProbe : Decision
    /** `ACTION_STOP` with `EXTRA_ONLY_IF_WAITING` true: ends the post-trip watch, never an open trip. */
    data object EndWatch : Decision
    data object Ignore : Decision
}

/**
 * The policy's whole memory, persisted by the caller (see [AutoStartState]) between short-lived receivers.
 * Times are epoch ms (wall clock, so they survive a reboot). [lastAttemptMs] is the start of the last probe or single
 * attempt the policy asked for, or null.
 */
data class AutoState(
    val probing: Boolean = false,
    val connected: Boolean = false,
    val lastAttemptMs: Long? = null,
    val paused: Boolean = false,
    val pausedAtMs: Long? = null,
    /** [Trigger.Periodic] is ignored until this epoch ms (quiet hour or back-off), or null. */
    val periodicNotBeforeMs: Long? = null,
    /** Index into [AutoStartPolicy.BACKOFF_MS] for the next connected session that records no trip. */
    val backoffStep: Int = 0,
    /** This plug-in already produced its probe (or was ignored); cleared by [Trigger.NotCharging]. */
    val chargingHandled: Boolean = false,
    /** A scan is running, so every external trigger is ignored. */
    val scanning: Boolean = false,
)

/**
 * Decides when to look for the adapter without the owner touching the phone. Pure: [on] maps the current [state] and
 * a trigger to a decision and the next [state]; the caller loads and saves the state.
 *
 * - Entering a vehicle or the car's Bluetooth connecting → [Decision.Probe] for 15 min at 20 s.
 * - Leaving the vehicle / the car's Bluetooth disconnecting while probing and not connected → [Decision.StopProbe].
 * - [Trigger.Periodic] → [Decision.SingleAttempt], unless probing, connected, an attempt started < 10 min ago, or
 *   inside the quiet hour after a trip ([QUIET_MS]) / the back-off after a connected session without a trip
 *   ([BACKOFF_MS]: 1 h, 2 h, 4 h, then 4 h). A trip resets the back-off. Entering a vehicle, the car's Bluetooth and
 *   a fresh plug-in are not blocked by either.
 * - Leaving the vehicle / the car's Bluetooth disconnecting while connected → [Decision.EndWatch].
 * - [Trigger.ChargingStarted] off Wi-Fi → [Decision.Probe] for 3 min, once per plug-in (until [Trigger.NotCharging]); on Wi-Fi,
 *   paused or scanning → ignored.
 * - [Trigger.ScanStarted] ignores every external trigger until [Trigger.ScanEnded] or [Trigger.Boot]. ScanEnded
 *   clears the quiet hour and the back-off; with `probe` (and not paused) → [Decision.Probe].
 * - [Trigger.Pause] pauses: every trigger is ignored until [Trigger.Resume], leaving the vehicle, the car's Bluetooth
 *   disconnecting, or 4 h passing (a pause lasts "until the next trip"). The trigger that ends a pause by leaving is
 *   itself ignored; a trigger arriving after the 4 h is handled normally.
 * - [Trigger.RecorderIdle] with `linkLost` (the adapter dropped mid-trip and did not come back) → [Decision.Probe] for
 *   15 min at 20 s, without a quiet hour or back-off; paused or scanning → ignored.
 * - [Trigger.Boot] forgets probing / connected (nothing survives a reboot); the caller re-registers the triggers.
 */
class AutoStartPolicy(private val clock: () -> Long, initial: AutoState = AutoState()) {
    var state: AutoState = initial
        private set

    fun on(t: Trigger): Decision {
        val now = clock()
        var s = state
        // Connection bookkeeping always applies, also while paused.
        when (t) {
            Trigger.AdapterConnected -> s = s.copy(connected = true, probing = false)
            is Trigger.RecorderIdle -> s = idle(s.copy(connected = false, probing = false), t, now)
            Trigger.Boot -> s = s.copy(connected = false, probing = false, scanning = false)
            Trigger.ScanStarted -> s = s.copy(scanning = true, probing = false)
            is Trigger.ScanEnded -> s = s.copy(scanning = false, periodicNotBeforeMs = null, backoffStep = 0)
            Trigger.NotCharging -> s = s.copy(chargingHandled = false)
            else -> Unit
        }
        if (s.paused && now - (s.pausedAtMs ?: now) >= PAUSE_MAX_MS) s = s.copy(paused = false, pausedAtMs = null)
        val (next, decision) = decide(s, t, now)
        state = next
        return decision
    }

    /** Quiet hour after a trip; back-off after a connected session that recorded none; nothing when never connected. */
    private fun idle(s: AutoState, t: Trigger.RecorderIdle, now: Long): AutoState = when {
        !t.connected -> s
        t.linkLost -> s // no quiet hour or back-off: decide() asks for another probe at once
        t.hadTrip -> s.copy(backoffStep = 0, periodicNotBeforeMs = now + QUIET_MS)
        else -> s.copy(
            periodicNotBeforeMs = now + BACKOFF_MS[s.backoffStep],
            backoffStep = minOf(s.backoffStep + 1, BACKOFF_MS.lastIndex),
        )
    }

    private fun decide(s: AutoState, t: Trigger, now: Long): Pair<AutoState, Decision> {
        if (t == Trigger.Pause) return s.copy(paused = true, pausedAtMs = now, probing = false) to Decision.Ignore
        if (t == Trigger.Resume) return s.copy(paused = false, pausedAtMs = null) to Decision.Ignore
        if (s.paused) {
            val ends = t == Trigger.InVehicleExit || t == Trigger.CarBtDisconnected
            return (if (ends) s.copy(paused = false, pausedAtMs = null) else s) to Decision.Ignore
        }
        val internal = t is Trigger.RecorderIdle || t == Trigger.AdapterConnected || t == Trigger.Boot ||
            t == Trigger.NotCharging || t == Trigger.ScanStarted || t is Trigger.ScanEnded
        if (s.scanning && !internal) return s to Decision.Ignore
        return when (t) {
            Trigger.InVehicleEnter, Trigger.CarBtConnected ->
                s.copy(probing = true, lastAttemptMs = now) to Decision.Probe(PROBE_WINDOW_MS, PROBE_INTERVAL_MS)
            Trigger.InVehicleExit, Trigger.CarBtDisconnected ->
                when {
                    s.probing && !s.connected -> s.copy(probing = false) to Decision.StopProbe
                    s.connected -> s to Decision.EndWatch
                    else -> s to Decision.Ignore
                }
            Trigger.Periodic -> {
                val recent = s.lastAttemptMs?.let { now - it in 0 until PERIODIC_MIN_GAP_MS } ?: false
                val quiet = s.periodicNotBeforeMs?.let { now < it } ?: false
                if (s.probing || s.connected || recent || quiet) {
                    s to Decision.Ignore
                } else {
                    s.copy(probing = true, lastAttemptMs = now) to Decision.SingleAttempt
                }
            }
            is Trigger.ChargingStarted ->
                if (s.chargingHandled) {
                    s to Decision.Ignore
                } else if (t.onWifi) {
                    s to Decision.Ignore // home: not a plug-in in the car, so a later off-Wi-Fi firing may still probe
                } else {
                    s.copy(chargingHandled = true, probing = true, lastAttemptMs = now) to
                        Decision.Probe(CHARGING_PROBE_WINDOW_MS, PROBE_INTERVAL_MS)
                }
            // The adapter dropped mid-trip and did not come back: keep looking (a scan or a pause already returned above).
            is Trigger.RecorderIdle ->
                if (t.linkLost && !s.scanning) {
                    s.copy(probing = true, lastAttemptMs = now) to Decision.Probe(PROBE_WINDOW_MS, PROBE_INTERVAL_MS)
                } else {
                    s to Decision.Ignore
                }
            is Trigger.ScanEnded ->
                if (t.probe) {
                    s.copy(probing = true, lastAttemptMs = now) to Decision.Probe(PROBE_WINDOW_MS, PROBE_INTERVAL_MS)
                } else {
                    s to Decision.Ignore
                }
            else -> s to Decision.Ignore
        }
    }

    companion object {
        const val PROBE_WINDOW_MS = 15 * 60_000L
        /** A plug-in away from Wi-Fi is a weaker signal than driving: look for 3 min only (1 s retries). */
        const val CHARGING_PROBE_WINDOW_MS = 180_000L
        const val PROBE_INTERVAL_MS = 20_000L
        const val PERIODIC_MIN_GAP_MS = 10 * 60_000L
        const val PAUSE_MAX_MS = 4 * 60 * 60_000L
        /** No periodic attempt for this long after a session that recorded a trip. */
        const val QUIET_MS = 60 * 60_000L
        /** Wait after a connected session without a trip: 1 h, then 2 h, then 4 h (stays). */
        val BACKOFF_MS = listOf(1, 2, 4).map { it * 60 * 60_000L }
    }
}

/**
 * The detail of the `auto_start` event for trigger [t] and the decision [d] it led to, or null when nothing is written.
 * [after] is the policy state the trigger left. Written for the triggers that can start a search (in a vehicle, the
 * car's Bluetooth, a plug-in), also when they were ignored and why, and for leaving when it ended something. The
 * timed check is not written (it runs every 15 min; a search that finds the adapter writes `adapter_found`).
 */
internal fun autoStartLogDetail(t: Trigger, d: Decision, after: AutoState): String? {
    val name = when (t) {
        Trigger.InVehicleEnter -> "in vehicle"
        Trigger.CarBtConnected -> "car Bluetooth"
        is Trigger.ChargingStarted -> "plugged in"
        Trigger.InVehicleExit -> "left the vehicle"
        Trigger.CarBtDisconnected -> "car Bluetooth off"
        else -> return null
    }
    val outcome = when (d) {
        // TripService leaves a connected session alone, so the search the policy asks for does not happen.
        is Decision.Probe -> if (after.connected) "already connected" else "search ${d.windowMs / 1000} s"
        Decision.SingleAttempt -> "one attempt"
        Decision.StopProbe -> "search stopped"
        Decision.EndWatch -> "asked to end the watch"
        Decision.Ignore -> {
            // Leaving with nothing to end is not news (ending a pause writes `resumed`).
            if (t == Trigger.InVehicleExit || t == Trigger.CarBtDisconnected) return null
            val why = when {
                after.paused -> "paused"
                after.scanning -> "scan running"
                t is Trigger.ChargingStarted && after.chargingHandled -> "this plug-in already counted"
                t is Trigger.ChargingStarted && t.onWifi -> "on Wi-Fi"
                else -> "no reason recorded"
            }
            "ignored ($why)"
        }
    }
    return "$name: $outcome"
}

/**
 * Whether the `auto_start` line [detail] is written: always, except an "ignored" line equal to the last one written
 * ([prevDetail] at [prevMs]) less than an hour ago. A standing refusal (charging on Wi-Fi at home is looked at every
 * 15 min) must not add an event each time.
 */
internal fun shouldLogAutoStart(detail: String, prevDetail: String?, prevMs: Long?, nowMs: Long): Boolean =
    !(": ignored" in detail && detail == prevDetail && prevMs != null && nowMs - prevMs in 0 until BLOCK_NOTE_EVERY_MS)

/** One IN_VEHICLE activity transition: when it happened (elapsed-realtime ns) and whether it was an enter. */
internal data class VehicleTransition(val elapsedNanos: Long, val enter: Boolean)

/**
 * The one trigger a batch of IN_VEHICLE transitions stands for: the newest event no older than [maxAgeMs] at
 * [nowNanos], or null. Acting on every event of a batch would let an enter after its exit leave a probe running.
 */
internal fun newestVehicleTrigger(batch: List<VehicleTransition>, nowNanos: Long, maxAgeMs: Long): Trigger? =
    batch.filter { (nowNanos - it.elapsedNanos) / 1_000_000 <= maxAgeMs }
        .maxByOrNull { it.elapsedNanos }
        ?.let { if (it.enter) Trigger.InVehicleEnter else Trigger.InVehicleExit }

/** How often the same refused-start reason is written as a `note` event at most. */
internal const val BLOCK_NOTE_EVERY_MS = 60 * 60_000L

/** Whether a refused background start gets a `note` event: when its reason changed, or an hour after the last note. */
internal fun shouldNoteBlock(prevReason: String?, prevNoteMs: Long?, reason: String, nowMs: Long): Boolean =
    prevReason != reason || prevNoteMs == null || nowMs - prevNoteMs >= BLOCK_NOTE_EVERY_MS
