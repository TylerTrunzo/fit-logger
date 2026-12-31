package com.fitlogger.app.export

import java.time.LocalDate
import java.time.ZoneId

/** Which trips an export holds: those whose start time is in [fromMs, toMs). A trip is never cut: it belongs to its start. */
data class ExportRange(val fromMs: Long, val toMs: Long) {
    fun holds(tripStartMs: Long): Boolean = tripStartMs in fromMs until toMs
}

/** What an export of a range would hold: closed trips, their total length, and the first and last trip start. */
data class ExportPreview(val trips: Int, val seconds: Long, val firstStartMs: Long?, val lastStartMs: Long?) {
    /** One line for the export screen; a row of per-second readings is about one second of a trip. */
    fun text(): String {
        if (trips == 0) return "No trips in this range."
        val length = when {
            seconds < 60 -> "$seconds s"
            seconds < 3_600 -> "${seconds / 60} min"
            else -> "${seconds / 3_600} h ${"%02d".format(seconds % 3_600 / 60)} min"
        }
        return "$trips ${if (trips == 1) "trip" else "trips"} · $length · about ${"%,d".format(seconds)} rows"
    }
}

object ExportRanges {
    val ALL = ExportRange(0L, Long.MAX_VALUE)

    /** Trips that started on [from] through [to], both days in full by the clock of [zone]; reversed days are swapped. */
    fun days(from: LocalDate, to: LocalDate, zone: ZoneId): ExportRange {
        val first = minOf(from, to)
        val last = maxOf(from, to)
        return ExportRange(
            first.atStartOfDay(zone).toInstant().toEpochMilli(),
            last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
        )
    }

    /** The last [n] days, [today] included. */
    fun lastDays(n: Int, today: LocalDate, zone: ZoneId): ExportRange = days(today.minusDays(n - 1L), today, zone)

    /** Trips that started after the newest trip of the last export ([lastTripStartMs]). */
    fun since(lastTripStartMs: Long): ExportRange = ExportRange(lastTripStartMs + 1, Long.MAX_VALUE)

    /**
     * The start of the newest trip up to which everything was exported, to remember after an export whose newest
     * trip started at [exported] (null when it held no trip). It only moves forward, so exporting old trips again
     * does not reset it. [skipped] is the number of closed trips between [stored] and the export's first moment:
     * when the export left trips out before it, [stored] stays, so "Since last export" still offers them. The
     * first export ever sets the starting point whatever it held.
     */
    fun newestExported(stored: Long?, exported: Long?, skipped: Int): Long? = when {
        stored == null -> exported
        exported == null || skipped > 0 -> stored
        else -> maxOf(stored, exported)
    }
}

/**
 * What the export screen has selected: the [range] that is exported and the two days shown for it, always set
 * together so the screen never shows other trips than it exports. [sinceMs] is set for "Since last export", whose
 * range starts at that moment, not at midnight.
 */
data class ExportChoice(val range: ExportRange, val fromDay: LocalDate, val toDay: LocalDate, val sinceMs: Long? = null) {
    companion object {
        /** Every trip; [firstTripDay] is the day of the oldest one (null when there is none). */
        fun all(firstTripDay: LocalDate?, today: LocalDate) = ExportChoice(ExportRanges.ALL, firstTripDay ?: today, today)

        fun lastDays(n: Int, today: LocalDate, zone: ZoneId) =
            ExportChoice(ExportRanges.lastDays(n, today, zone), today.minusDays(n - 1L), today)

        fun days(from: LocalDate, to: LocalDate, zone: ZoneId) =
            ExportChoice(ExportRanges.days(from, to, zone), minOf(from, to), maxOf(from, to))

        fun since(lastTripStartMs: Long, today: LocalDate, zone: ZoneId) = ExportChoice(
            ExportRanges.since(lastTripStartMs),
            java.time.Instant.ofEpochMilli(lastTripStartMs).atZone(zone).toLocalDate(), today, lastTripStartMs,
        )

        /** What the screen opens on: the trips not exported yet when there are any ([newTrips]), else everything. */
        fun initial(lastExportedMs: Long?, newTrips: Int, firstTripDay: LocalDate?, today: LocalDate, zone: ZoneId) =
            if (lastExportedMs != null && newTrips > 0) since(lastExportedMs, today, zone) else all(firstTripDay, today)
    }
}
