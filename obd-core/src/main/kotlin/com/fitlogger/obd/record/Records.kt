package com.fitlogger.obd.record

import com.fitlogger.obd.DiscoveryReport

/**
 * One logged reading. [source] is the ECU response header (`18DAF10E`), `GPS` or `ADAPTER`. [raw] is hex and is set
 * only when the data could not be decoded (then [value] is null).
 */
data class Sample(val tMs: Long, val source: String, val key: String, val value: Double?, val raw: String?)

/**
 * Types: `connected`, `disconnected`, `trip_start`, `trip_end`, `ecu_timeout`, `multi_pid_fallback`, `unlogged_driving`,
 * `link_lost`, `reconnect`, `idle_disconnect`, `paused`, `resumed`, `app_restart`, `note`, `gps_error`.
 */
data class TripEvent(val tMs: Long, val type: String, val detail: String)

/** [kind]: `dtc_stored`, `dtc_pending`, `dtc_permanent`, `readiness`, `mode06`, `mode09`. */
data class OncePerTripRecord(val tMs: Long, val kind: String, val code: String, val value: String)

/** Mode 01 request counts for one PID of one ECU ([source] is its response header name). */
data class PollStat(val source: String, val pid: Int, val requests: Int, val answered: Int)

/** Where the recorder's output goes. Events between trips (no open trip) are allowed. */
interface RecordSink {
    /** Start time of a trip left open (e.g. by a link loss), or null. */
    fun openTripStartMs(): Long?
    fun tripStarted(tMs: Long, report: DiscoveryReport)
    fun samples(batch: List<Sample>)
    fun event(e: TripEvent)
    fun oncePerTrip(r: OncePerTripRecord)
    fun tripEnded(tMs: Long, reason: String, stats: List<PollStat>)
}

data class RecorderConfig(
    val engineOffEndMs: Long = 30_000,
    val noResponseEndMs: Long = 30_000,
    val idleDisconnectMs: Long = 180_000,
    /** How long to stay connected after a trip ended, to catch an engine restart (e.g. a stop-and-go errand). */
    val afterTripWatchMs: Long = 20 * 60_000L,
    val waitPollMs: Long = 2_000,
    val adapterVoltageEveryMs: Long = 15_000,
    val maxPidsPerRequest: Int = 6,
    val multiRetryAfterMs: Long = 60_000,
)

sealed interface RecorderStatus {
    data object Connecting : RecorderStatus

    data class Waiting(val sinceMs: Long) : RecorderStatus

    /** [latest]: channel key → (value, tMs). */
    data class Recording(
        val startedMs: Long,
        val valuesPerSec: Double,
        val latest: Map<String, Pair<Double, Long>>,
        val dtcs: List<String>,
    ) : RecorderStatus

    /** [stats]: the poll counts collected so far for the current trip (so the caller can close it after a link loss). */
    data class Ended(
        val reason: String,
        val stats: List<PollStat> = emptyList(),
        /** Trips recorded (started or continued) on this connection. */
        val tripsThisConnection: Int = 0,
    ) : RecorderStatus
}
