package com.fitlogger.app

import com.fitlogger.app.backup.StorageLevel
import com.fitlogger.app.backup.StorageSpace
import com.fitlogger.app.ui.Units
import com.fitlogger.obd.record.RecorderStatus
import com.fitlogger.obd.record.TripEvent
import java.util.Locale

/** [ServiceState.lastError] while the search that follows a lost link runs; cleared when the adapter connects. */
internal const val ADAPTER_LOST_NOTE = "adapter lost – looking again"

/** How soon after a lost link the follow-up search has to start for [ADAPTER_LOST_NOTE] to apply. */
internal const val ADAPTER_LOST_NOTE_MS = 30_000L

/**
 * The low-storage check made once at a trip start: when free space is LOW or CRITICAL, [notify]s the owner and
 * [record]s a `low_storage` event. [read] gives (free bytes, database bytes). Every failure is swallowed, each step on
 * its own: a full phone that refuses the event must not lose the notification, and nothing may reach the recording.
 */
internal fun warnIfStorageLow(
    tMs: Long,
    read: () -> Pair<Long, Long>,
    notify: (StorageLevel, String) -> Unit,
    record: (TripEvent) -> Unit,
) {
    val (free, db) = runCatching(read).getOrNull() ?: return
    val level = StorageSpace.level(free, db)
    val message = StorageSpace.message(level, free) ?: return
    runCatching { notify(level, message) }
    runCatching { record(TripEvent(tMs, "low_storage", "${StorageSpace.freeText(free)} free")) }
}

/**
 * What [TripService] is doing. [recorder] is the latest recorder status of the current (or last) connection;
 * [probing] is true while looking for the adapter (including the 30 s reconnect window after a link loss);
 * [paused] mirrors the persisted pause flag; [lastError] is why the last start could not run, or null.
 */
data class ServiceState(
    val recorder: RecorderStatus? = null,
    val probing: Boolean = false,
    val paused: Boolean = false,
    val lastError: String? = null,
    /** Text of the live alerts raised on the current trip (shown at the top of the Live screen), or null. */
    val liveAlert: String? = null,
    /** Connection attempts started in the current probe (or reconnect) window; 0 before the first one. */
    val attempt: Int = 0,
    /** Short plain reason the last attempt of this window failed (e.g. "adapter not answering"), or null. */
    val attemptError: String? = null,
    /** `ACTION_MARK` requests refused because no trip was open (counts up; the guided test stops when it rises). */
    val markRefusals: Int = 0,
)

/** Length of the fast phase at the start of a probe window (and again after a manual Start). */
internal const val FAST_PHASE_MS = 180_000L

/** Gap between the end of one attempt and the start of the next during the fast phase. */
internal const val FAST_INTERVAL_MS = 1_000L

/**
 * Connection attempt schedule. The next attempt starts a gap after the previous one **ended** (Bluetooth attempts can
 * take seconds, and never overlap): [FAST_INTERVAL_MS] while the last attempt ended within [fastPhaseMs] of the start
 * (the fast phase), [intervalMs] after it. Attempts start while within [windowMs] of the start; `windowMs` 0 means a
 * single attempt. Times are monotonic ms.
 *
 * Once [nextDelay] has said the window is over the schedule is closed, and [extend] returns false, so a caller can
 * tell a start command that arrived too late to join this window from one that extended it. Thread-safe.
 */
internal class ProbeWindow(startMs: Long, windowMs: Long, intervalMs: Long, fastPhaseMs: Long = FAST_PHASE_MS) {
    private var deadline = startMs + windowMs.coerceAtLeast(0)
    private var interval = intervalMs.coerceAtLeast(MIN_INTERVAL_MS)
    private val fastPhaseMs = fastPhaseMs.coerceAtLeast(0)
    private var fastUntil = startMs + this.fastPhaseMs
    private var closed = false

    /**
     * Moves the deadline to at least `now + windowMs` and adopts [intervalMs]; with [restartFastPhase] (a manual
     * Start) a fresh fast phase begins at [nowMs]. False when the window already closed.
     */
    @Synchronized
    fun extend(nowMs: Long, windowMs: Long, intervalMs: Long, restartFastPhase: Boolean = false): Boolean {
        if (closed) return false
        deadline = maxOf(deadline, nowMs + windowMs.coerceAtLeast(0))
        interval = intervalMs.coerceAtLeast(MIN_INTERVAL_MS)
        if (restartFastPhase) fastUntil = maxOf(fastUntil, nowMs + fastPhaseMs)
        return true
    }

    /** Wait before the next attempt, given the last one ended at [lastEndMs]; null (and closed) when it is over. */
    @Synchronized
    fun nextDelay(nowMs: Long, lastEndMs: Long): Long? {
        if (closed) return null
        val gap = if (lastEndMs < fastUntil) FAST_INTERVAL_MS else interval
        val next = maxOf(lastEndMs + gap, nowMs)
        if (next > deadline) {
            closed = true
            return null
        }
        return next - nowMs
    }

    private companion object {
        const val MIN_INTERVAL_MS = 1_000L
    }
}

/**
 * Short plain reason a connection attempt failed, for the Live screen ("Connecting… try N — reason"). Android's
 * RFCOMM messages ("read failed, socket might closed or timeout…") mostly mean the adapter did not answer: asleep,
 * out of range or unpowered.
 */
internal fun attemptFailureReason(e: Throwable): String = when {
    e is SecurityException -> "Bluetooth permission missing"
    e.message?.contains("refused", ignoreCase = true) == true -> "connection refused"
    else -> "adapter not answering"
}

/** Notification text and whether the adapter is connected (then the action is "Pause logging", else "Start logging now"). */
internal data class NotificationContent(val text: String, val connected: Boolean, val searching: Boolean = false) {
    /** The one action button: Pause while connected, Stop searching while looking for the adapter, else Start. */
    val action: NotificationAction
        get() = when {
            connected -> NotificationAction.PAUSE
            searching -> NotificationAction.STOP_SEARCHING
            else -> NotificationAction.START_NOW
        }
}

internal enum class NotificationAction { PAUSE, STOP_SEARCHING, START_NOW }

internal fun notificationContent(state: ServiceState, nowMs: Long): NotificationContent =
    when (val r = state.recorder) {
        is RecorderStatus.Recording -> {
            val min = ((nowMs - r.startedMs).coerceAtLeast(0) / 60_000)
            NotificationContent("Recording — $min min, ${Math.round(r.valuesPerSec)} values/s", connected = true)
        }
        is RecorderStatus.Waiting, RecorderStatus.Connecting -> NotificationContent("Waiting for engine", connected = true)
        else -> when {
            state.probing -> NotificationContent(
                if (state.lastError == ADAPTER_LOST_NOTE) "Adapter lost – looking again" else "Looking for adapter",
                connected = false,
                searching = true,
            )
            state.paused -> NotificationContent("Paused", connected = false)
            else -> NotificationContent("Looking for adapter", connected = false)
        }
    }

/**
 * Foreground type masks to try, in order. Not yet in the foreground: [bt] plus [location] when fine location is
 * granted, then [bt] alone. Already in the foreground with [current]: only [current] again, so a later start command
 * never narrows a running service (e.g. dropping location mid-trip); if that fails the caller keeps its state.
 */
internal fun foregroundMasksToTry(current: Int?, fineLocationGranted: Boolean, bt: Int, location: Int): List<Int> = when {
    current != null -> listOf(current)
    fineLocationGranted -> listOf(bt or location, bt)
    else -> listOf(bt)
}

/**
 * Detail of the `adapter_found` event: which attempt of the session's search connected, how long after the search was
 * asked for, and what kind of search it was (the `auto_start` event just before it names the trigger).
 */
internal fun adapterFoundDetail(attempt: Int, elapsedMs: Long, windowMs: Long, manual: Boolean): String {
    val search = when {
        manual -> "manual start"
        windowMs <= 0 -> "single attempt (timed check)"
        else -> "search of ${windowMs / 1000} s"
    }
    return "attempt $attempt after ${elapsedMs / 1000} s; $search"
}

/**
 * Detail of the `session_ended` event, written when a session that had a link to the adapter ends: why it ended and
 * whether it recorded a trip. [endReason] is the session's own (pause, stop, error), [watchEnded] a stop that ended
 * the post-trip watch, [recorderReason] how the last connection's recorder ended.
 */
internal fun sessionEndDetail(endReason: String?, watchEnded: Boolean, recorderReason: String?, hadTrip: Boolean): String {
    val why = when {
        watchEnded -> "watch ended (left the vehicle or car Bluetooth off)"
        endReason != null -> endReason
        recorderReason == "link_lost" -> "adapter lost"
        recorderReason == "idle_disconnect" -> "engine off too long"
        recorderReason == "no_ecu" -> "no answer from the car"
        recorderReason != null -> recorderReason
        else -> "ended"
    }
    return "$why; ${if (hadTrip) "trip recorded" else "no trip"}"
}

/** `ACTION_STOP` with `EXTRA_ONLY_IF_WAITING`: ends the post-trip watch only, never a recording or an open trip. */
internal fun shouldStopForWatchEnd(recorder: RecorderStatus?, openTrip: Boolean): Boolean =
    recorder is RecorderStatus.Waiting && !openTrip

/**
 * Makes the post-trip-watch stop (main thread) and a trip start (the recorder, on IO) mutually exclusive within one
 * session, whichever comes first wins. After [tryEndWatch] returned true the session is ending: [tryStartTrip] is
 * false from then on and the sink refuses to open the trip. After [tryStartTrip] returned true, [tryEndWatch] is false
 * until [tripEnded], so the trip records; the watch that follows a trip can be ended again. One gate per session.
 */
internal class WatchEndGate {
    private var watchEnded = false
    private var tripStarted = false

    /** True when the watch-end stop may cancel the session (no trip started since the last one ended). */
    @Synchronized
    fun tryEndWatch(): Boolean {
        if (tripStarted) return false
        watchEnded = true
        return true
    }

    /** True when a trip may open (the watch was not ended first). */
    @Synchronized
    fun tryStartTrip(): Boolean {
        if (watchEnded) return false
        tripStarted = true
        return true
    }

    /** The trip closed: the watch that follows may be ended again. */
    @Synchronized
    fun tripEnded() {
        tripStarted = false
    }
}

/** What the Live screen shows: which of the two separate controls appear, and the big status line. */
data class LiveControls(
    val showStart: Boolean,
    val showPause: Boolean,
    val status: String,
    /** Searching for the adapter (probing, not connected, not recording): "Stop searching" ends only the search. */
    val showStop: Boolean = false,
)

/**
 * Live screen controls for [state]. Start shows while not connected and not recording (also while probing: tapping it
 * again only kicks an attempt); Pause shows only while connected or recording, so one tap can never turn into the other
 * in the same spot. While probing the status counts attempts and, after a failure, says why.
 */
fun liveControls(state: ServiceState, nowMs: Long = System.currentTimeMillis()): LiveControls {
    val r = state.recorder
    val recording = r is RecorderStatus.Recording
    val connected = r is RecorderStatus.Waiting || r is RecorderStatus.Connecting
    val status = when {
        state.paused -> "Paused"
        r is RecorderStatus.Recording ->
            "Recording ${Units.duration(((nowMs - r.startedMs) / 1000.0).coerceAtLeast(0.0))}, " +
                String.format(Locale.US, "%.1f values/s", r.valuesPerSec)
        r is RecorderStatus.Waiting -> "Waiting for engine"
        state.probing -> "Connecting… try ${state.attempt.coerceAtLeast(1)}" +
            (state.attemptError?.let { " — $it" } ?: "")
        r is RecorderStatus.Connecting -> "Looking for adapter"
        r is RecorderStatus.Ended -> "Ended: ${r.reason}"
        else -> "Not logging"
    }
    return LiveControls(
        showStart = !connected && !recording,
        showPause = connected || recording,
        status = status,
        showStop = state.probing && !connected && !recording,
    )
}
