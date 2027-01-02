package com.fitlogger.obd.record

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.honda.BlockClass
import com.fitlogger.obd.honda.BlockId

/**
 * One logged reading. [source] is the ECU response header (`18DAF10E`), `GPS`, `ADAPTER` or [PHONE_SOURCE] (the phone's
 * own sensors: motion, barometer, battery, thermal status). [raw] is hex and is set
 * only when the data could not be decoded (then [value] is null). A Honda data block is always raw: key `did_2610`
 * (lower-case identifier), [raw] = the data bytes after `62 DD DD`, source = the module's header (`18DAF128` = VSA).
 */
data class Sample(val tMs: Long, val source: String, val key: String, val value: Double?, val raw: String?)

/** [Sample.source] of readings from the phone's own sensors (keys `phone_*`). They are phone readings, never car readings. */
const val PHONE_SOURCE = "PHONE"

/**
 * Types: `connected`, `disconnected`, `trip_start`, `trip_end`, `ecu_timeout`, `multi_pid_fallback`, `unlogged_driving`,
 * `link_lost`, `reconnect`, `idle_disconnect`, `paused`, `resumed`, `app_restart`, `note`, `gps_error`, `phone_sensor_error`,
 * `honda_learning` (detail `on` / `off`, right after `trip_start`: whether this trip reads Honda blocks),
 * `learning_marker` (the guided parked test: detail `<step>:start`, `<step>:end`, rev steps `<step>:end rpm=<average>`,
 * `<step>:skipped`, or `aborted:moving` when the car moved),
 * `crank_voltage` (after `trip_start` or `reconnect`: `rest 12.5 V, min 10.2 V` when the start was watched, or
 * `not seen: <why>`: engine already running, watch too short, no adapter voltage reading, watch ended after N s),
 * and three written by the app around a trip, never on one: `auto_start` (a trigger that can start a search and what
 * it led to, e.g. `plugged in: search 180 s`, `in vehicle: ignored (paused)`, `left the vehicle: asked to end the watch`),
 * `adapter_found` (`attempt 2 after 21 s; search of 900 s`) and `session_ended` (`adapter lost; trip recorded`).
 */
data class TripEvent(val tMs: Long, val type: String, val detail: String)

/**
 * [kind]: `dtc_stored`, `dtc_pending`, `dtc_permanent`, `readiness`, `mode06`, `mode09`, `honda_id` (code
 * `<module>:<DID>` such as `0E:F110`, value = the identification block's data hex; only on learning trips).
 */
data class OncePerTripRecord(val tMs: Long, val kind: String, val code: String, val value: String)

/**
 * Request counts for one Mode 01 PID, or one Honda block (`pid = 0x220000 or did`), of one ECU ([source] is its
 * response header name). A refused or unanswered block read is a request without an answer.
 */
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
    /** Between RPM checks while waiting for the engine, when [crankWatch] is off. */
    val waitPollMs: Long = 2_000,
    /**
     * While waiting for the engine, read the adapter voltage (ATRV) back-to-back instead of sleeping, to catch the
     * battery dip while the engine cranks (`crank_voltage` / `rest_voltage` samples and a `crank_voltage` event).
     */
    val crankWatch: Boolean = true,
    /** With [crankWatch]: how often RPM is checked between the back-to-back voltage reads. */
    val crankRpmEveryMs: Long = 1_000,
    /** With [crankWatch]: the back-to-back voltage reads stop after this long in one wait; the plain wait takes over. */
    val crankWatchMaxMs: Long = 600_000,
    val adapterVoltageEveryMs: Long = 15_000,
    val maxPidsPerRequest: Int = 6,
    val multiRetryAfterMs: Long = 60_000,
    /** Honda learning: read the catalog's raw data blocks during trips (never while waiting for the engine). */
    val learning: Boolean = false,
    /**
     * Quick replies: once a Mode 01 or Mode 22 request's reply came whole, later sends of that request end with the
     * number of lines it had, so the adapter answers as soon as it has them instead of waiting (about 30 of 52 ms on
     * the owner's car) for replies that do not come. Nothing else about the request changes. See [QuickReplies].
     */
    val quickReplies: Boolean = false,
    /**
     * Asked every round: true while a Learning test runs. The instrument cluster's blocks are then read every few
     * seconds instead of every one or two minutes ([com.fitlogger.obd.honda.ClusterSchedule.BOOST_EVERY_MS]), so the
     * test's switch steps show up in them. Only with Honda learning on.
     */
    val clusterBoost: () -> Boolean = { false },
)

/** Remembers each Honda block's [BlockClass] across trips; a scheduling hint only, never data. */
interface BlockClassStore {
    fun load(): Map<BlockId, BlockClass>
    fun save(classes: Map<BlockId, BlockClass>)
}

sealed interface RecorderStatus {
    data object Connecting : RecorderStatus

    data class Waiting(val sinceMs: Long) : RecorderStatus

    /**
     * [latest]: channel key → (value, tMs). [learning]: this trip really reads Honda blocks (the switch was on when the
     * connection started and discovery allowed it), the same decision as the trip's `honda_learning` event.
     */
    data class Recording(
        val startedMs: Long,
        val valuesPerSec: Double,
        val latest: Map<String, Pair<Double, Long>>,
        val dtcs: List<String>,
        val learning: Boolean = false,
        val live: LiveTotals? = null,
    ) : RecorderStatus

    /** [stats]: the poll counts collected so far for the current trip (so the caller can close it after a link loss). */
    data class Ended(
        val reason: String,
        val stats: List<PollStat> = emptyList(),
        /** Trips recorded (started or continued) on this connection. */
        val tripsThisConnection: Int = 0,
    ) : RecorderStatus
}

/**
 * Distance, fuel and economy of the running trip, computed like the trip summary's. A value that cannot be computed is
 * null; [complete] is false when the totals only cover samples since the app last (re)connected to a trip already open.
 */
data class LiveTotals(val distanceKm: Double?, val fuelUsedL: Double?, val economyLPer100km: Double?, val complete: Boolean)
