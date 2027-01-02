package com.fitlogger.app.export

import com.fitlogger.app.data.WeatherEntity
import com.fitlogger.app.ui.TRIP_TAGS
import com.fitlogger.obd.export.ChannelStats
import com.fitlogger.obd.export.Csv
import com.fitlogger.obd.export.ExcelDateTime
import com.fitlogger.obd.export.OdometerReading
import com.fitlogger.obd.export.Readme
import com.fitlogger.obd.pids.DtcMeanings
import com.fitlogger.obd.export.SecondBinner
import com.fitlogger.obd.export.TripContext
import com.fitlogger.obd.export.TripMeta
import com.fitlogger.obd.export.WorkbookSheets
import com.fitlogger.obd.export.XlsxWriter
import com.fitlogger.obd.export.driveId
import com.fitlogger.obd.fuel.FillUp
import com.fitlogger.obd.fuel.TankEconomy
import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummary
import com.fitlogger.obd.warn.Warning
import com.fitlogger.obd.weather.WeatherHour
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext

/** One closed trip as the export sees it. Times are epoch ms UTC; [utcOffsetMin] is the trip's stored offset. */
data class TripInfo(val tripId: Long, val startMs: Long, val endMs: Long, val utcOffsetMin: Int, val closeReason: String)

/** What an export reads. Every method blocks (database I/O): call it off the main thread. Ranges are [fromMs, toMs). */
interface ExportSource {
    /** Closed trips starting in the range, oldest first. */
    fun trips(fromMs: Long, toMs: Long): List<TripInfo>

    /** The trip's samples in time order, paged so a long trip is never in memory at once. */
    fun samples(tripId: Long): Sequence<Sample>
    fun once(tripId: Long): List<OncePerTripRecord>

    /** Events in the range in time order, each with its trip id (null for events between trips). */
    fun events(fromMs: Long, toMs: Long): List<Pair<Long?, TripEvent>>
    fun summary(tripId: Long): TripSummary?

    /** Every odometer reading the owner entered, oldest first. */
    fun odometer(): List<OdometerReading>

    /** Every fill-up the owner entered, oldest first. */
    fun fillUps(): List<FillUp>

    /** The trip's weather, tags, note and warnings; empty parts where there is nothing stored. */
    fun context(tripId: Long): TripContext
}

/** Builds a trip's [TripContext] from what is stored: weather rows (`start`/`end`), tags (shown in the fixed tag order) and note. */
fun tripContextOf(weather: List<WeatherEntity>, tags: Set<String>, note: String?, warnings: List<Warning>): TripContext {
    fun hour(which: String): WeatherHour? {
        val r = weather.firstOrNull { it.which == which && it.status == "ok" } ?: return null
        val h = r.hourUtcMs ?: return null
        return WeatherHour(h, r.temperatureC, r.humidityPct, r.precipitationMm, r.weatherCode)
    }
    val provider = weather.firstOrNull { it.status == "ok" }?.provider
    return TripContext(hour("start"), hour("end"), provider, TRIP_TAGS.filter { it in tags }, note, warnings)
}

/** "trip [trip] of [of]" within [stage]. */
data class ExportProgress(val stage: String, val trip: Int, val of: Int)

/**
 * Builds the one-button exports: the Excel workbook and the full zip. Both stream: a trip's samples are read page by
 * page (at most twice for the workbook) and never held in memory. Cancellable between trips and every few thousand
 * rows. Neither function closes [OutputStream]s it is given.
 */
class ExportManager(private val store: ExportSource, private val appVersion: String, private val clock: () -> Long) {
    private class Plan(
        val trips: List<TripMeta>,
        val summaries: Map<Long, TripSummary?>,
        val contexts: Map<Long, TripContext>,
        val events: List<Pair<Long?, TripEvent>>,
        val odometer: List<OdometerReading>,
        val fillUps: List<FillUp>,
        val economies: Map<Long, Double?>,
        val rangeText: String,
        val exportedAtUtc: String,
    )

    /**
     * What one export holds: the trips starting in [fromMs, toMs). [tripEventsToMs] is how far to look for events
     * that carry one of those trips' ids; a part of a split export passes the whole export's end, so an event
     * written long after its trip (a failed summary refresh, for example) stays with that trip's part.
     */
    private fun plan(fromMs: Long, toMs: Long, tripEventsToMs: Long = toMs): Plan {
        val infos = store.trips(fromMs, toMs).sortedWith(compareBy({ it.startMs }, { it.tripId }))
        val allOdo = store.odometer()
        val metas = infos.map { t ->
            val (startKm, endKm) = WorkbookSheets.odometerFor(t.startMs, t.endMs, allOdo)
            TripMeta(t.tripId, t.startMs, t.endMs, t.utcOffsetMin, t.closeReason, startKm, endKm, tripCsvName(t.tripId, t.startMs, t.utcOffsetMin))
        }
        val ids = metas.map { it.tripId }.toHashSet()
        val lastEnd = metas.maxOfOrNull { it.endMs }
        // A trip starting in range may end after it: its events are kept, other trips' events are not.
        val eventsTo = if (lastEnd == null) toMs else maxOf(toMs, lastEnd + 1)
        val events = store.events(fromMs, maxOf(eventsTo, tripEventsToMs))
            .filter { (id, e) -> if (id == null) e.tMs < eventsTo else id in ids }
        val odoFrom = if (fromMs > Long.MIN_VALUE + ODO_WINDOW_MS) fromMs - ODO_WINDOW_MS else Long.MIN_VALUE
        val odometer = allOdo.filter { r -> r.tMs >= odoFrom && (r.tMs < toMs || (lastEnd != null && r.tMs <= lastEnd + ODO_WINDOW_MS)) }
        val rangeText = if (metas.isEmpty()) {
            "No trips"
        } else {
            val a = metas.first()
            val b = metas.last()
            "${metas.size} trip(s), ${local(a.startMs, a.utcOffsetMin, DAY)} to ${local(b.startMs, b.utcOffsetMin, DAY)}"
        }
        val fills = store.fillUps().sortedWith(compareBy({ it.tMs }, { it.id }))
        return Plan(
            metas, metas.associate { it.tripId to store.summary(it.tripId) }, metas.associate { it.tripId to store.context(it.tripId) },
            events, odometer, fills, TankEconomy.economies(fills), rangeText, utcIso(clock()),
        )
    }

    /** Rows the All Readings sheet will have, about one per second of driving. */
    fun estimateRows(fromMs: Long, toMs: Long): Long = preview(fromMs, toMs).seconds

    /** What an export of [fromMs, toMs) would hold, for the screen to show before anything is written. */
    fun preview(fromMs: Long, toMs: Long): ExportPreview {
        val trips = store.trips(fromMs, toMs)
        return ExportPreview(
            trips.size, trips.sumOf { maxOf(0L, (it.endMs - it.startMs) / 1000) },
            trips.minOfOrNull { it.startMs }, trips.maxOfOrNull { it.startMs },
        )
    }

    /** [fromMs, toMs) cut at the start of each local calendar month in [zone]. */
    fun monthRanges(fromMs: Long, toMs: Long, zone: ZoneId): List<Pair<Long, Long>> {
        val r = ArrayList<Pair<Long, Long>>()
        var start = fromMs
        var month = Instant.ofEpochMilli(fromMs).atZone(zone).toLocalDate().withDayOfMonth(1)
        while (start < toMs) {
            month = month.plusMonths(1)
            val end = minOf(toMs, month.atStartOfDay(zone).toInstant().toEpochMilli())
            r += start to end
            start = end
        }
        return r
    }

    /** The [monthRanges] of [fromMs, toMs) that contain at least one trip start. */
    fun monthsWithTrips(fromMs: Long, toMs: Long, zone: ZoneId): List<Pair<Long, Long>> {
        val starts = store.trips(fromMs, toMs).map { it.startMs }
        if (starts.isEmpty()) return emptyList()
        return monthRanges(starts.min(), starts.max() + 1, zone).filter { (a, b) -> starts.any { it in a until b } }
    }

    /**
     * [fromMs, toMs) as the ranges of several smaller workbooks ([splitRanges]): each holds whole trips and about
     * [maxRows] All Readings rows at most, so a file stays small enough to upload. Empty when the range has no trip.
     */
    fun smallFileRanges(fromMs: Long, toMs: Long, maxRows: Long = SMALL_FILE_ROWS): List<Pair<Long, Long>> =
        splitRanges(store.trips(fromMs, toMs), fromMs, toMs, maxRows)

    /**
     * Writes the workbook of [fromMs, toMs); for [tripEventsToMs] see [plan] (a part of a split export sets it).
     * [binMs] is how long one All Readings row covers: a second, or [DETAILED_BIN_MS] for the detailed export.
     */
    suspend fun writeWorkbook(
        out: OutputStream,
        fromMs: Long,
        toMs: Long,
        tripEventsToMs: Long = toMs,
        binMs: Long = 1000L,
        onProgress: (ExportProgress) -> Unit = {},
    ) {
        val ctx = currentCoroutineContext()
        val plan = plan(fromMs, toMs, tripEventsToMs)
        workbook(NonClosingStream(out), plan, ctx, onProgress, binMs)
        out.flush()
    }

    suspend fun writeZip(out: OutputStream, fromMs: Long, toMs: Long, includeDb: File?, onProgress: (ExportProgress) -> Unit = {}) {
        val ctx = currentCoroutineContext()
        val plan = plan(fromMs, toMs)
        val zip = ZipOutputStream(NonClosingStream(out))
        val entryStream = NonClosingStream(zip)
        fun entry(name: String, body: (OutputStream) -> Unit) {
            zip.putNextEntry(ZipEntry(name))
            body(entryStream)
            zip.closeEntry()
        }
        fun csv(name: String, header: List<String>, rows: Sequence<List<Any?>>) = entry(name) { os ->
            val w = BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8), 64 * 1024)
            w.write(Csv.line(header))
            w.write(Csv.EOL)
            var n = 0
            for (row in rows) {
                if (++n % CHECK_EVERY == 0) ctx.ensureActive()
                w.write(Csv.line(row))
                w.write(Csv.EOL)
            }
            w.flush()
        }

        entry(WORKBOOK_NAME) { workbook(it, plan, ctx, onProgress) }
        csv("trips_summary.csv", WorkbookSheets.summaryHeader(), plan.trips.asSequence().map { WorkbookSheets.summaryRow(it, summaryOf(plan, it), contextOf(plan, it)) })
        plan.trips.forEachIndexed { i, m ->
            ctx.ensureActive()
            onProgress(ExportProgress("Trip files", i + 1, plan.trips.size))
            csv(m.sourceFile, TRIP_CSV_HEADER, store.samples(m.tripId).map { s -> sampleRow(s, m.utcOffsetMin) })
        }
        csv("codes_and_tests.csv", listOf("trip_id", "drive_id", "time_utc", "time_local", "kind", "code", "value", "meaning"), sequence {
            for (m in plan.trips) for (r in store.once(m.tripId)) {
                yield(listOf(m.tripId, driveId(m.startMs, m.utcOffsetMin), utcIso(r.tMs), local(r.tMs, m.utcOffsetMin, MILLIS), r.kind, r.code, r.value, meaningOf(r.code)))
            }
        })
        csv("warnings.csv", WorkbookSheets.warningsHeader, sequence {
            for (m in plan.trips) for (x in contextOf(plan, m).warnings) yield(WorkbookSheets.warningRow(m, x, local(x.tMs, m.utcOffsetMin, MILLIS)))
        })
        csv("trip_context.csv", WorkbookSheets.tripContextHeader, plan.trips.asSequence().map { WorkbookSheets.tripContextRow(it, contextOf(plan, it)) })
        csv("events.csv", listOf("trip_id", "drive_id", "time_utc", "time_local", "utc_offset_min", "type", "detail"), plan.eventRows().map { e ->
            listOf(e.tripId, e.driveId, utcIso(e.event.tMs), local(e.event.tMs, e.offsetMin, MILLIS), e.offsetMin, e.event.type, e.event.detail)
        })
        csv("odometer.csv", listOf("time_utc", "time_local", "utc_offset_min", "odometer_km", "entered_unit"), plan.odometer.asSequence().map { r ->
            listOf(utcIso(r.tMs), local(r.tMs, r.utcOffsetMin, MILLIS), r.utcOffsetMin, r.km, r.enteredUnit)
        })
        csv("fuel_ups.csv", WorkbookSheets.fuelUpsHeader, plan.fillUps.asSequence().map { f ->
            WorkbookSheets.fuelUpRow(f, plan.economies[f.id], local(f.tMs, f.utcOffsetMin, MILLIS))
        })
        entry("README.md") { os ->
            val md = Readme.markdown(appVersion, plan.exportedAtUtc, plan.rangeText) + ZIP_README_FILES
            os.write(md.toByteArray(Charsets.UTF_8))
        }
        if (includeDb != null) entry("fit.db") { os -> includeDb.inputStream().use { it.copyTo(os, 64 * 1024) } }
        zip.finish()
        out.flush()
    }

    private fun summaryOf(plan: Plan, m: TripMeta): TripSummary =
        plan.summaries[m.tripId] ?: TripSummary(LinkedHashMap(), LinkedHashMap())

    private fun contextOf(plan: Plan, m: TripMeta): TripContext = plan.contexts[m.tripId] ?: TripContext.EMPTY

    private fun workbook(out: OutputStream, plan: Plan, ctx: CoroutineContext, onProgress: (ExportProgress) -> Unit, binMs: Long = 1000L) {
        val trips = plan.trips
        val detailed = binMs < 1000L
        XlsxWriter(out).use { w ->
            w.sheet("README", listOf("Section", "Item", "Detail"), Readme.sheetRows(appVersion, plan.exportedAtUtc, plan.rangeText, binMs).asSequence())
            w.sheet("Trip Summary", WorkbookSheets.summaryHeader(), trips.asSequence().map { WorkbookSheets.summaryRow(it, summaryOf(plan, it), contextOf(plan, it)) })
            w.sheet("OBD Vehicle Health", WorkbookSheets.healthHeader, trips.asSequence().map { WorkbookSheets.healthRow(it, summaryOf(plan, it), contextOf(plan, it)) })
            w.sheet("Drive Context", WorkbookSheets.driveContextHeader, trips.asSequence().map { WorkbookSheets.driveContextRow(it, summaryOf(plan, it), contextOf(plan, it), appVersion) })
            // First pass over each trip's samples: per-channel stats, which also tell which channels exist.
            val keys = HashSet<String>()
            w.sheet("OBD Metrics", WorkbookSheets.metricsHeader, sequence {
                trips.forEachIndexed { i, m ->
                    ctx.ensureActive()
                    onProgress(ExportProgress("Channel statistics", i + 1, trips.size))
                    val stats = ChannelStats.compute(store.samples(m.tripId), m.startMs, m.endMs)
                    stats.forEach { keys += it.key }
                    yieldAll(WorkbookSheets.metricsRows(m, stats))
                }
            })
            // Second pass: per-second readings.
            val columns = orderedKeys(keys)
            val header = listOf("trip_id", "drive_id", "time_local") + columns.map { k -> PidCatalog.channel(k)?.let { "$k (${it.unit})" } ?: k }
            w.sheet("All Readings", header, sequence {
                var n = 0
                trips.forEachIndexed { i, m ->
                    ctx.ensureActive()
                    onProgress(ExportProgress(if (detailed) "Detailed readings" else "Per-second readings", i + 1, trips.size))
                    val drive = driveId(m.startMs, m.utcOffsetMin)
                    for ((sec, values) in SecondBinner.bins(store.samples(m.tripId), columns, binMs)) {
                        if (++n % CHECK_EVERY == 0) ctx.ensureActive()
                        yield(listOf<Any?>(m.tripId, drive, ExcelDateTime(sec, m.utcOffsetMin, millis = detailed)) + columns.map { values[it] })
                    }
                }
            })
            w.sheet("Codes & Tests", listOf("trip_id", "drive_id", "time_local", "kind", "code", "value", "meaning"), sequence {
                for (m in trips) for (r in store.once(m.tripId)) {
                    yield(listOf(m.tripId, driveId(m.startMs, m.utcOffsetMin), ExcelDateTime(r.tMs, m.utcOffsetMin), r.kind, r.code, r.value, meaningOf(r.code)))
                }
            })
            w.sheet("Warnings", WorkbookSheets.warningsHeader, sequence {
                for (m in trips) for (x in contextOf(plan, m).warnings) yield(WorkbookSheets.warningRow(m, x, ExcelDateTime(x.tMs, m.utcOffsetMin)))
            })
            w.sheet("Events", listOf("trip_id", "drive_id", "time_local", "time_utc", "utc_offset_min", "type", "detail"), plan.eventRows().map { e ->
                listOf(e.tripId, e.driveId, ExcelDateTime(e.event.tMs, e.offsetMin), utcIso(e.event.tMs), e.offsetMin, e.event.type, e.event.detail)
            })
            w.sheet("Odometer", listOf("time_local", "odometer_km", "entered_unit"), plan.odometer.asSequence().map { r ->
                listOf(ExcelDateTime(r.tMs, r.utcOffsetMin), r.km, r.enteredUnit)
            })
            w.sheet("Fuel-ups", WorkbookSheets.fuelUpsHeader, plan.fillUps.asSequence().map { f ->
                WorkbookSheets.fuelUpRow(f, plan.economies[f.id], ExcelDateTime(f.tMs, f.utcOffsetMin))
            })
        }
    }

    private class EventRow(val tripId: Long?, val driveId: String?, val offsetMin: Int, val event: TripEvent)

    /** Trip events use their trip's offset; events between trips use the latest trip started before them (else the first). */
    private fun Plan.eventRows(): Sequence<EventRow> {
        val byId = trips.associateBy { it.tripId }
        return events.asSequence().map { (id, e) ->
            val m = id?.let { byId[it] } ?: trips.lastOrNull { it.startMs <= e.tMs } ?: trips.firstOrNull()
            val offset = m?.utcOffsetMin ?: 0
            EventRow(id, id?.let { m?.let { t -> driveId(t.startMs, t.utcOffsetMin) } }, offset, e)
        }
    }

    private fun sampleRow(s: Sample, offsetMin: Int): List<Any?> {
        val ch = PidCatalog.channel(s.key)
        return listOf(utcIso(s.tMs), local(s.tMs, offsetMin, MILLIS), s.source, s.key, ch?.label ?: "", s.value, ch?.unit ?: "", s.raw)
    }

    /** Wraps a stream whose owner closes it (a zip, the caller's file): close only flushes. */
    private class NonClosingStream(private val inner: OutputStream) : OutputStream() {
        override fun write(b: Int) = inner.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = inner.write(b, off, len)
        override fun flush() = inner.flush()
        override fun close() = inner.flush()
    }

    companion object {
        const val WORKBOOK_NAME = "fit-logger.xlsx"

        /**
         * All Readings rows per small workbook. The sheet is nearly the whole file; it took about 280 bytes per row
         * (compressed) before the phone sensors were added, so this stays well under a 30 MB upload limit even if the
         * new columns double that.
         */
        const val SMALL_FILE_ROWS = 40_000L

        /** The detailed export: one All Readings row per fifth of a second. */
        const val DETAILED_BIN_MS = 200L

        /**
         * Seconds of driving per small workbook of the detailed export. A detailed row holds far fewer cells than a
         * per-second row, so a second of driving is estimated at about twice the bytes, three times with quick
         * replies on; a third of [SMALL_FILE_ROWS] allows for that. An estimate: no detailed export of a real trip
         * has been measured yet.
         */
        const val DETAILED_SMALL_FILE_SECONDS = SMALL_FILE_ROWS / 3

        /**
         * Cuts [fromMs, toMs) at trip starts so that the trips starting in each range have at most [maxRows]
         * estimated All Readings rows (one per second of trip). A trip is never split: one longer than [maxRows] gets
         * a range of its own. The ranges touch, the first starts at [fromMs] and the last ends at [toMs], so together
         * they export exactly what the whole range would. Empty when [trips] is.
         */
        fun splitRanges(trips: List<TripInfo>, fromMs: Long, toMs: Long, maxRows: Long): List<Pair<Long, Long>> {
            if (trips.isEmpty()) return emptyList()
            // Trips starting in the same millisecond cannot be told apart by a time range: they count as one.
            val groups = trips.groupBy { it.startMs }.toSortedMap()
                .map { (startMs, ts) -> startMs to ts.sumOf { maxOf(0L, (it.endMs - it.startMs) / 1000) } }
            val out = ArrayList<Pair<Long, Long>>()
            var start = fromMs
            var rows = 0L
            groups.forEachIndexed { i, (startMs, r) ->
                // Never before the first group: that range would hold no trip.
                if (i > 0 && rows + r > maxRows) {
                    out += start to startMs
                    start = startMs
                    rows = 0L
                }
                rows += r
            }
            out += start to toMs
            return out
        }
        val TRIP_CSV_HEADER = listOf("time_utc", "time_local", "source", "key", "label", "value", "unit", "raw")
        private const val CHECK_EVERY = 4_096
        private const val ODO_WINDOW_MS = 15 * 60_000L
        private val UTC_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
        private val MILLIS: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

        private val catalogOrder: List<String> = (PidCatalog.all.flatMap { p -> p.channels.map { it.key } } +
            PidCatalog.nonPidKeys)
            .distinct()

        /** Catalog order, then keys the catalog does not know, alphabetically. */
        fun orderedKeys(keys: Set<String>): List<String> = catalogOrder.filter { it in keys } + keys.filter { it !in catalogOrder }.sorted()

        /** Built-in meaning for a trouble code row (`P0420`, or `<header>:P0420`); null for every other row. */
        private fun meaningOf(code: String) = DtcMeanings.meaning(code.substringAfterLast(':'))

        /** The per-trip CSV inside the zip, also the workbook's Canonical source: `trips/<drive_id>_<trip_id>.csv`. */
        fun tripCsvName(tripId: Long, startMs: Long, utcOffsetMin: Int) = "trips/${driveId(startMs, utcOffsetMin)}_$tripId.csv"

        fun utcIso(ms: Long): String = UTC_FMT.format(Instant.ofEpochMilli(ms))

        /** Local time at the trip's stored offset, never the phone's zone. */
        private fun local(ms: Long, offsetMin: Int, f: DateTimeFormatter): String =
            f.format(Instant.ofEpochMilli(ms).atOffset(ZoneOffset.ofTotalSeconds(offsetMin * 60)))

        private val ZIP_README_FILES = """

## Files

- **fit-logger.xlsx**: The workbook (sheets listed above).
- **trips_summary.csv**: The Trip Summary sheet as CSV.
- **trips/<drive_id>_<trip_id>.csv**: Every reading of one trip at full rate, not averaged: time_utc, time_local (trip's offset), source (ECU header, GPS or ADAPTER), key, label, value, unit, raw (hex, only when the value could not be decoded).
- **codes_and_tests.csv**: The Codes & Tests sheet as CSV.
- **warnings.csv**: The Warnings sheet as CSV.
- **trip_context.csv**: Per trip: weather at start and end (external model data from Open-Meteo, not measured by the car), the owner's tags and note, and the warning count.
- **events.csv**: The Events sheet as CSV.
- **odometer.csv**: The owner's odometer readings.
- **fuel_ups.csv**: The Fuel-ups sheet as CSV: every fill-up (all of them, whatever trips were exported) with its full-to-full economy.
- **fit.db**: Only when chosen: a copy of the app's SQLite database.
- **CSV format**: UTF-8, CRLF line ends, header row first, RFC 4180 quoting; text starting with = + - @ is prefixed with an apostrophe.
"""
    }
}
