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
