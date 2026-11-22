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
    /** TripService ended its session: neither probing nor connected. */
    data object RecorderIdle : Trigger
}

/** What to tell TripService. [Probe] → `ACTION_PROBE`; [SingleAttempt] → `ACTION_PROBE` with windowMs 0. */
sealed interface Decision {
    data class Probe(val windowMs: Long, val intervalMs: Long) : Decision
    data object SingleAttempt : Decision
    /** `ACTION_STOP` with `onlyIfProbing` true: never ends a trip. */
    data object StopProbe : Decision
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
)

/**
 * Decides when to look for the adapter without the owner touching the phone. Pure: [on] maps the current [state] and
 * a trigger to a decision and the next [state]; the caller loads and saves the state.
 *
 * - Entering a vehicle or the car's Bluetooth connecting → [Decision.Probe] for 15 min at 20 s.
 * - Leaving the vehicle / the car's Bluetooth disconnecting while probing and not connected → [Decision.StopProbe].
 * - [Trigger.Periodic] → [Decision.SingleAttempt], unless probing, connected, or an attempt started < 10 min ago.
 * - [Trigger.Pause] pauses: every trigger is ignored until [Trigger.Resume], leaving the vehicle, the car's Bluetooth
 *   disconnecting, or 4 h passing (a pause lasts "until the next trip"). The trigger that ends a pause by leaving is
 *   itself ignored; a trigger arriving after the 4 h is handled normally.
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
            Trigger.RecorderIdle -> s = s.copy(connected = false, probing = false)
            Trigger.Boot -> s = s.copy(connected = false, probing = false)
            else -> Unit
        }
        if (s.paused && now - (s.pausedAtMs ?: now) >= PAUSE_MAX_MS) s = s.copy(paused = false, pausedAtMs = null)
        val (next, decision) = decide(s, t, now)
        state = next
        return decision
    }

    private fun decide(s: AutoState, t: Trigger, now: Long): Pair<AutoState, Decision> {
        if (t == Trigger.Pause) return s.copy(paused = true, pausedAtMs = now, probing = false) to Decision.Ignore
        if (t == Trigger.Resume) return s.copy(paused = false, pausedAtMs = null) to Decision.Ignore
        if (s.paused) {
            val ends = t == Trigger.InVehicleExit || t == Trigger.CarBtDisconnected
            return (if (ends) s.copy(paused = false, pausedAtMs = null) else s) to Decision.Ignore
        }
        return when (t) {
            Trigger.InVehicleEnter, Trigger.CarBtConnected ->
                s.copy(probing = true, lastAttemptMs = now) to Decision.Probe(PROBE_WINDOW_MS, PROBE_INTERVAL_MS)
            Trigger.InVehicleExit, Trigger.CarBtDisconnected ->
                if (s.probing && !s.connected) s.copy(probing = false) to Decision.StopProbe else s to Decision.Ignore
            Trigger.Periodic -> {
                val recent = s.lastAttemptMs?.let { now - it in 0 until PERIODIC_MIN_GAP_MS } ?: false
                if (s.probing || s.connected || recent) {
                    s to Decision.Ignore
                } else {
                    s.copy(probing = true, lastAttemptMs = now) to Decision.SingleAttempt
                }
            }
            else -> s to Decision.Ignore
        }
    }

    companion object {
        const val PROBE_WINDOW_MS = 15 * 60_000L
        const val PROBE_INTERVAL_MS = 20_000L
        const val PERIODIC_MIN_GAP_MS = 10 * 60_000L
        const val PAUSE_MAX_MS = 4 * 60 * 60_000L
    }
}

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
