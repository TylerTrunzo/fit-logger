package com.fitlogger.app

import com.fitlogger.obd.record.RecorderStatus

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
)

/**
 * Connection attempt schedule: attempts start every [intervalMs] (or right away when an attempt took longer) while the
 * attempt time is within [windowMs] of the start; `windowMs` 0 means a single attempt. Times are monotonic ms.
 *
 * Once [nextDelay] has said the window is over the schedule is closed, and [extend] returns false, so a caller can
 * tell a start command that arrived too late to join this window from one that extended it. Thread-safe.
 */
internal class ProbeWindow(startMs: Long, windowMs: Long, intervalMs: Long) {
    private var deadline = startMs + windowMs.coerceAtLeast(0)
    private var interval = intervalMs.coerceAtLeast(MIN_INTERVAL_MS)
    private var closed = false

    /** Moves the deadline to at least `now + windowMs` and adopts [intervalMs]; false when the window already closed. */
    @Synchronized
    fun extend(nowMs: Long, windowMs: Long, intervalMs: Long): Boolean {
        if (closed) return false
        deadline = maxOf(deadline, nowMs + windowMs.coerceAtLeast(0))
        interval = intervalMs.coerceAtLeast(MIN_INTERVAL_MS)
        return true
    }

    /** Wait before the next attempt, given the last one started at [lastStartMs]; null (and closed) when it is over. */
    @Synchronized
    fun nextDelay(nowMs: Long, lastStartMs: Long): Long? {
        if (closed) return null
        val next = maxOf(lastStartMs + interval, nowMs)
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

/** Notification text and whether the adapter is connected (then the action is "Pause logging", else "Start logging now"). */
internal data class NotificationContent(val text: String, val connected: Boolean)

internal fun notificationContent(state: ServiceState, nowMs: Long): NotificationContent =
    when (val r = state.recorder) {
        is RecorderStatus.Recording -> {
            val min = ((nowMs - r.startedMs).coerceAtLeast(0) / 60_000)
            NotificationContent("Recording — $min min, ${Math.round(r.valuesPerSec)} values/s", connected = true)
        }
        is RecorderStatus.Waiting, RecorderStatus.Connecting -> NotificationContent("Waiting for engine", connected = true)
        else -> when {
            state.probing -> NotificationContent("Looking for adapter", connected = false)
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

/** `ACTION_STOP` with `EXTRA_ONLY_IF_WAITING`: ends the post-trip watch only, never a recording or an open trip. */
internal fun shouldStopForWatchEnd(recorder: RecorderStatus?, openTrip: Boolean): Boolean =
    recorder is RecorderStatus.Waiting && !openTrip
