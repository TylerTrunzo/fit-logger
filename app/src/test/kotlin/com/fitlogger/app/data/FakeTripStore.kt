package com.fitlogger.app.data

import com.fitlogger.app.export.ExportSource
import com.fitlogger.app.export.TripInfo
import com.fitlogger.app.export.tripContextOf
import com.fitlogger.app.ui.normalizeNote
import com.fitlogger.app.ui.requireKnownTags
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.export.OdometerReading
import com.fitlogger.obd.fuel.FillUp
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.PollStat
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummary
import com.fitlogger.obd.warn.PastTrip
import com.fitlogger.obd.warn.Warning

/** In-memory [TripStore] and [ExportSource] for JVM tests. */
class FakeTripStore : TripStore, ExportSource {
    class Trip(
        val id: Long,
        val startMs: Long,
        val utcOffsetMin: Int,
        val zoneId: String,
        val report: DiscoveryReport,
        val appVersion: String,
    ) {
        var endMs: Long? = null
        var reason: String? = null
        var summary: TripSummary? = null
        var summaryVersion: Int = com.fitlogger.obd.record.TripSummarizer.VERSION
        var stats: List<PollStat> = emptyList()
        var shortTrip: Boolean = false
        val samples = mutableListOf<Sample>()
        val events = mutableListOf<TripEvent>()
        val once = mutableListOf<OncePerTripRecord>()
        val warnings = mutableListOf<Warning>()
    }

    val trips = linkedMapOf<Long, Trip>()
    val weather = mutableListOf<WeatherEntity>()
    val looseEvents = mutableListOf<TripEvent>()
    val odometer = mutableListOf<List<Any>>()

    /** Number of insertSamples calls (one per flushed batch). */
    var insertCalls = 0

    /** When set, [samples] throws it (e.g. a damaged channel dictionary). */
    var samplesFailure: RuntimeException? = null

    override fun openTrip(startMs: Long, utcOffsetMin: Int, zoneId: String, report: DiscoveryReport, appVersion: String): Long {
        val id = trips.size + 1L
        trips[id] = Trip(id, startMs, utcOffsetMin, zoneId, report, appVersion)
        return id
    }

    override fun openTripIds() = trips.values.filter { it.endMs == null }.map { it.id }
    override fun tripStartMs(tripId: Long) = trips[tripId]?.startMs

    override fun insertSamples(tripId: Long, samples: List<Sample>) {
        insertCalls++
        trips.getValue(tripId).samples += samples
    }

    override fun insertEvent(tripId: Long?, e: TripEvent) {
        if (tripId == null) looseEvents += e else trips.getValue(tripId).events += e
    }

    override fun insertOnce(tripId: Long, r: OncePerTripRecord) {
        trips.getValue(tripId).once += r
    }

    override fun samples(tripId: Long): Sequence<Sample> {
        samplesFailure?.let { throw it }
        return trips.getValue(tripId).samples.sortedBy { it.tMs }.asSequence()
    }
    override fun once(tripId: Long) = trips.getValue(tripId).once.toList()
    override fun events(tripId: Long) = trips.getValue(tripId).events.toList()
    override fun lastSampleMs(tripId: Long) = trips.getValue(tripId).samples.maxOfOrNull { it.tMs }

    override fun closeTrip(tripId: Long, endMs: Long, reason: String, summary: TripSummary, stats: List<PollStat>, shortTrip: Boolean) {
        val t = trips.getValue(tripId)
        t.endMs = endMs
        t.reason = reason
        t.summary = summary
        t.summaryVersion = com.fitlogger.obd.record.TripSummarizer.VERSION
        t.stats = stats
        t.shortTrip = shortTrip
    }

    /** Every write method that ran, in order, so tests can prove a refresh touched only the summary. */
    val writes = mutableListOf<String>()

    /** Runs after each [replaceSummary] (tests use it to cancel mid-run). */
    @Volatile var afterReplace: ((Long) -> Unit)? = null

    /** Trip ids whose [replaceSummary] throws. */
    val replaceFailures = mutableMapOf<Long, RuntimeException>()

    override fun closeReason(tripId: Long) = trips[tripId]?.reason

    override fun tripsNeedingSummary(version: Int) = trips.values
        .filter { it.endMs != null && (it.summary == null || it.summaryVersion < version) }
        .sortedWith(compareBy({ it.startMs }, { it.id })).map { it.id }

    override fun replaceSummary(tripId: Long, summary: TripSummary) {
        replaceFailures[tripId]?.let { throw it }
        val t = trips.getValue(tripId)
        t.summary = summary
        t.summaryVersion = com.fitlogger.obd.record.TripSummarizer.VERSION
        writes += "replaceSummary:$tripId"
        afterReplace?.invoke(tripId)
    }

    override fun insertWarnings(tripId: Long, w: List<Warning>) {
        trips.getValue(tripId).warnings += w
    }

    override fun warnings(tripId: Long) = trips.getValue(tripId).warnings.sortedBy { it.tMs }

    override fun history(beforeTripId: Long, limit: Int) = trips.values
        .filter { it.id < beforeTripId && it.endMs != null && it.summary != null }
        .sortedByDescending { it.id }
        .take(limit)
        .map { PastTrip(it.summary!!, it.once.toList()) }

    override fun lastMilOn(): Boolean? =
        trips.values.filter { it.endMs != null }.maxByOrNull { it.id }
            ?.samples?.filter { it.key == "mil_on" && it.value != null }?.maxByOrNull { it.tMs }?.value?.let { it == 1.0 }

    override fun lastDistanceSinceClearKm() =
        trips.values.flatMap { it.samples }.filter { it.key == "distance_since_clear" && it.value != null }
            .maxByOrNull { it.tMs }?.value

    override fun addOdometer(tMs: Long, utcOffsetMin: Int, km: Double, unit: String) {
        odometer += listOf(tMs, utcOffsetMin, km, unit)
    }

    override fun tripEndMs(tripId: Long) = trips[tripId]?.endMs

    override fun tripsNeedingWeather(limit: Int, retryErrorsBefore: Long) = trips.values
        .filter { it.endMs != null && weather.none { w -> w.tripId == it.id && (w.status != "error" || w.fetchedMs >= retryErrorsBefore) } }
        .sortedByDescending { it.id }.take(limit).map { it.id }

    override fun firstLastFix(tripId: Long): Pair<Pair<Double, Double>, Pair<Double, Double>>? {
        val s = trips[tripId]?.samples ?: return null
        val lons = s.filter { it.key == "gps_lon" && it.value != null }.associate { it.tMs to it.value!! }
        val fixes = s.filter { it.key == "gps_lat" && it.value != null && it.tMs in lons }.sortedBy { it.tMs }
        if (fixes.isEmpty()) return null
        return (fixes.first().value!! to lons.getValue(fixes.first().tMs)) to (fixes.last().value!! to lons.getValue(fixes.last().tMs))
    }

    override fun insertWeather(rows: List<WeatherEntity>) {
        writes += "insertWeather"
        for (r in rows) {
            weather.removeAll { it.tripId == r.tripId && it.which == r.which }
            weather += r
        }
    }

    override fun weather(tripId: Long) = weather.filter { it.tripId == tripId }

    private val tagRows = mutableMapOf<Long, Set<String>>()
    private val noteRows = mutableMapOf<Long, String>()

    override fun setTags(tripId: Long, tags: Set<String>) {
        writes += "setTags"
        requireKnownTags(tags)
        tagRows[tripId] = tags
    }

    override fun tags(tripId: Long) = tagRows[tripId].orEmpty()

    override fun setNote(tripId: Long, text: String, nowMs: Long) {
        writes += "setNote"
        val note = normalizeNote(text)
        if (note == null) noteRows.remove(tripId) else noteRows[tripId] = note
    }

    override fun note(tripId: Long) = noteRows[tripId]

    // ExportSource

    val fills = mutableListOf<FillUp>()

    override fun fillUps(): List<FillUp> = fills.sortedWith(compareBy({ it.tMs }, { it.id }))

    override fun trips(fromMs: Long, toMs: Long) = trips.values
        .filter { it.endMs != null && it.startMs >= fromMs && it.startMs < toMs }
        .sortedWith(compareBy({ it.startMs }, { it.id }))
        .map { TripInfo(it.id, it.startMs, it.endMs!!, it.utcOffsetMin, it.reason ?: "") }

    override fun events(fromMs: Long, toMs: Long): List<Pair<Long?, TripEvent>> =
        (looseEvents.map { null to it } + trips.values.flatMap { t -> t.events.map { t.id to it } })
            .filter { it.second.tMs >= fromMs && it.second.tMs < toMs }
            .sortedBy { it.second.tMs }

    override fun summary(tripId: Long) = trips[tripId]?.summary

    override fun context(tripId: Long) = tripContextOf(weather(tripId), tags(tripId), note(tripId), warnings(tripId))

    override fun odometer() = odometer.map { OdometerReading(it[0] as Long, it[1] as Int, it[2] as Double, it[3] as String) }
        .sortedBy { it.tMs }
}
