package com.fitlogger.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** One trip. Times are epoch ms UTC; [utcOffsetMin] and [zoneId] are the phone's zone at the start. */
@Entity(tableName = "trip")
data class TripEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startMs: Long,
    val endMs: Long?,
    val utcOffsetMin: Int,
    val zoneId: String,
    val closeReason: String?,
    val vin: String?,
    val protocol: String?,
    /** `STDI` reply. */
    val adapterId: String?,
    /** `ATI` reply. */
    val adapterFirmware: String?,
    /** Mode 01 PIDs per ECU, e.g. `"18DAF10E:01,03,04"`; ECUs separated by `"; "`. */
    val supportedPids: String,
    val discoveryJson: String,
    val appVersion: String,
    val shortTrip: Boolean,
)

/** Channel dictionary: samples store this small id instead of the source and key strings. */
@Entity(tableName = "channel", indices = [Index(value = ["source", "key"], unique = true)])
data class ChannelEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val source: String,
    val key: String,
    val unit: String,
)

/** One reading. [raw] (hex) is set only when the value could not be decoded. */
@Entity(tableName = "sample", indices = [Index(value = ["tripId", "tMs"])])
data class SampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tripId: Long,
    val tMs: Long,
    val channelId: Int,
    val value: Double?,
    val raw: String?,
)

/** [tripId] is null for events between trips. */
@Entity(tableName = "event", indices = [Index(value = ["tripId"])])
data class EventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tripId: Long?,
    val tMs: Long,
    val type: String,
    val detail: String,
)

@Entity(tableName = "once_per_trip", indices = [Index(value = ["tripId"])])
data class OncePerTripEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tripId: Long,
    val tMs: Long,
    val kind: String,
    val code: String,
    val value: String,
)

@Entity(tableName = "poll_stat", primaryKeys = ["tripId", "source", "pid"])
data class PollStatEntity(
    val tripId: Long,
    val source: String,
    val pid: Int,
    val requests: Int,
    val answered: Int,
)

/** The trip summary's numbers and texts as JSON (see [SummaryJson]), so new summary columns need no migration. */
@Entity(tableName = "trip_summary")
data class SummaryEntity(
    @PrimaryKey val tripId: Long,
    val json: String,
)

/** An odometer reading the owner entered. [km] is always kilometres; [enteredUnit] is `"km"` or `"mi"`. */
@Entity(tableName = "odometer")
data class OdometerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tMs: Long,
    val utcOffsetMin: Int,
    val km: Double,
    val enteredUnit: String,
)

/** A warning rule that fired during a trip, live or found afterwards. Never stored as a sample. */
@Entity(tableName = "warning", indices = [Index(value = ["tripId"])])
data class WarningEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tripId: Long,
    val rule: String,
    val live: Boolean,
    val tMs: Long,
    val value: Double?,
    val threshold: Double?,
    val detail: String,
)

/** Weather at the start or end of a trip. [which] is `"start"` or `"end"`; [status] is `"ok"`, `"no_location"` or `"error"`. */
@Entity(tableName = "trip_weather", indices = [Index(value = ["tripId", "which"], unique = true)])
data class WeatherEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tripId: Long,
    val which: String,
    val provider: String,
    val api: String,
    val lat: Double?,
    val lon: Double?,
    val hourUtcMs: Long?,
    val temperatureC: Double?,
    val humidityPct: Double?,
    val precipitationMm: Double?,
    val weatherCode: Int?,
    val fetchedMs: Long,
    val status: String,
)

@Entity(tableName = "trip_tag", primaryKeys = ["tripId", "tag"])
data class TagEntity(
    val tripId: Long,
    val tag: String,
)

@Entity(tableName = "trip_note")
data class NoteEntity(
    @PrimaryKey val tripId: Long,
    val text: String,
    val updatedMs: Long,
)

/**
 * One scan of the car. [status] is `"running"`, `"paused"`, `"stopped"` or `"done"`. [kind] is the
 * [com.fitlogger.obd.scan.ScanKind.dbName] (`"standard"` or `"cluster_full"`); null for a run from before v0.4.0,
 * which was the standard scan (read it with [com.fitlogger.obd.scan.ScanKind.of]).
 */
@Entity(tableName = "scan_run")
data class ScanRunEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startedMs: Long,
    val finishedMs: Long?,
    val appVersion: String,
    val adapterId: String?,
    val vin: String?,
    val status: String,
    val pauseReason: String?,
    val kind: String? = null,
)

/**
 * One request/response of a scan. [module] is the target address in hex (e.g. `"0E"`) or `"func"`; [outcome] is
 * `positive`, `negative`, `no_reply`, `adapter_error` or `refused`; [nrc] is set for a negative reply.
 */
@Entity(tableName = "scan_reply", indices = [Index(value = ["runId", "module", "service"])])
data class ScanReplyEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val runId: Long,
    val module: String,
    val service: Int,
    val ident: String,
    val tMs: Long,
    val request: String,
    val response: String,
    val outcome: String,
    val nrc: Int?,
)

/** A fill-up. [odometerSource] is `car`, `typed` or `none`; money is in the owner's own currency (no conversion). */
@Entity(tableName = "fuel_up")
data class FuelUpEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tMs: Long,
    val utcOffsetMin: Int,
    val litres: Double,
    val totalPrice: Double?,
    val full: Boolean,
    val odometerKm: Double?,
    val odometerSource: String,
    val note: String?,
)
