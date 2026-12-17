package com.fitlogger.app.data

import com.fitlogger.app.export.ExportSource
import com.fitlogger.app.export.TripInfo
import com.fitlogger.app.export.tripContextOf
import com.fitlogger.app.ui.normalizeNote
import com.fitlogger.app.ui.requireKnownTags
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.export.OdometerReading
import com.fitlogger.obd.fuel.FillUp
import com.fitlogger.obd.honda.HondaDecoder
import com.fitlogger.obd.honda.withDecoded
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.PollStat
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummary
import com.fitlogger.obd.warn.PastTrip
import com.fitlogger.obd.warn.Warning

/**
 * [TripStore] and [ExportSource] on Room. Thin by design: the logic lives in [RoomRecordSink], [TripCloser], [TripRow]
 * and the export's ExportManager.
 */
class RoomTripStore(private val db: FitDatabase, private val pageSize: Int = 5_000) : TripStore, ExportSource {
    companion object {
        @Volatile private var instance: RoomTripStore? = null

        /** The process-wide store over [FitDatabase.get] (one channel-id cache per process). No I/O here. */
        fun get(context: android.content.Context): RoomTripStore {
            FitDatabase.checkUsable()
            return instance ?: synchronized(this) { instance ?: RoomTripStore(FitDatabase.get(context)).also { instance = it } }
        }

        /**
         * Drops the process-wide store and with it its channel-id cache (its database was closed for a restore, or set
         * aside as damaged). Lock-free: it may run inside SQLite's corruption callback.
         */
        internal fun forget() {
            instance = null
        }
    }

    private val channels = ChannelCache({ db.channels().all() }, { db.channels().insert(it) }, { s, k -> db.channels().id(s, k) })

    /** Deletes every row and forgets the cached channel ids (they would point at deleted rows). Not on the main thread. */
    @Synchronized
    fun clearAll() {
        db.clearAllTables()
        channels.clear()
    }

    override fun openTrip(startMs: Long, utcOffsetMin: Int, zoneId: String, report: DiscoveryReport, appVersion: String) =
        db.trips().insert(TripRow.from(startMs, utcOffsetMin, zoneId, report, appVersion))

    override fun openTripIds() = db.trips().openTripIds()
    override fun tripStartMs(tripId: Long) = db.trips().startMs(tripId)

    override fun insertSamples(tripId: Long, samples: List<Sample>) {
        if (samples.isEmpty()) return
        // Channel ids are resolved (and new channels committed) before the transaction, so a rolled-back sample
        // insert can never leave the cache holding an id that is not in the table; the guard forgets the cache anyway.
        channels.guard {
            val rows = samples.map { SampleEntity(0, tripId, it.tMs, channels.id(it.source, it.key), it.value, it.raw) }
            db.runInTransaction { db.samples().insert(rows) }
        }
    }

    override fun insertEvent(tripId: Long?, e: TripEvent) =
        db.events().insert(EventEntity(0, tripId, e.tMs, e.type, e.detail))

    override fun insertOnce(tripId: Long, r: OncePerTripRecord) =
        db.events().insertOnce(OncePerTripEntity(0, tripId, r.tMs, r.kind, r.code, r.value))

    override fun samples(tripId: Long): Sequence<Sample> = withDecoded(rawSamples(tripId))

    private fun rawSamples(tripId: Long): Sequence<Sample> = sequence {
        var afterT = Long.MIN_VALUE
        var afterId = Long.MIN_VALUE
        while (true) {
            val page = db.samples().page(tripId, afterT, afterId, pageSize)
            for (s in page) {
                val c = channels.channel(s.channelId)
                yield(Sample(s.tMs, c.source, c.key, s.value, s.raw))
            }
            if (page.size < pageSize) break
            afterT = page.last().tMs
            afterId = page.last().id
        }
    }

    override fun once(tripId: Long) = db.events().onceForTrip(tripId).map { OncePerTripRecord(it.tMs, it.kind, it.code, it.value) }
    override fun events(tripId: Long) = db.events().forTrip(tripId).map { TripEvent(it.tMs, it.type, it.detail) }
    override fun lastSampleMs(tripId: Long) = db.samples().lastMs(tripId)

    override fun closeTrip(tripId: Long, endMs: Long, reason: String, summary: TripSummary, stats: List<PollStat>, shortTrip: Boolean) {
        db.runInTransaction {
            db.trips().close(tripId, endMs, reason, shortTrip)
            db.trips().insertPollStats(stats.map { PollStatEntity(tripId, it.source, it.pid, it.requests, it.answered) })
            db.trips().insertSummary(SummaryEntity(tripId, SummaryJson.encode(summary)))
        }
    }

    override fun insertWarnings(tripId: Long, w: List<Warning>) {
        if (w.isEmpty()) return
        db.runInTransaction {
            for (x in w) db.warnings().insert(WarningEntity(0, tripId, x.rule, x.live, x.tMs, x.value, x.threshold, x.detail))
        }
    }

    override fun warnings(tripId: Long) =
        db.warnings().forTrip(tripId).map { Warning(it.rule, it.live, it.tMs, it.value, it.threshold, it.detail) }

    override fun history(beforeTripId: Long, limit: Int) = db.trips().closedBefore(beforeTripId, limit).mapNotNull { r ->
        // A summary that cannot be read is skipped: it must not stop the rules working on the rest.
        val summary = r.summaryJson?.let { runCatching { SummaryJson.decode(it) }.getOrNull() } ?: return@mapNotNull null
        PastTrip(summary, once(r.id))
    }

    override fun lastMilOn(): Boolean? = db.samples().lastMilOn()?.let { it == 1.0 }

    override fun lastDistanceSinceClearKm() = db.samples().lastDistanceSinceClear()

    override fun closeReason(tripId: Long) = db.trips().closeReason(tripId)

    override fun tripsNeedingSummary(version: Int) = db.trips().summaryRefs()
        .filter { it.json == null || SummaryJson.version(it.json) < version }.map { it.id }

    override fun replaceSummary(tripId: Long, summary: TripSummary) {
        db.runInTransaction { db.trips().insertSummary(SummaryEntity(tripId, SummaryJson.encode(summary))) }
    }

    override fun tripEndMs(tripId: Long) = db.trips().endMs(tripId)

    override fun tripsNeedingWeather(limit: Int, retryErrorsBefore: Long) = db.trips().needingWeather(limit, retryErrorsBefore)

    override fun firstLastFix(tripId: Long): Pair<Pair<Double, Double>, Pair<Double, Double>>? {
        // A fix is a lat and a lon stamped with the same time; an edge reading with no partner has no fix.
        fun fix(newest: Boolean): Pair<Double, Double>? {
            val lat = db.samples().gpsEdge(tripId, "gps_lat", newest) ?: return null
            val lon = db.samples().gpsValueAt(tripId, "gps_lon", lat.tMs) ?: return null
            return lat.value to lon
        }
        val first = fix(false) ?: return null
        return first to (fix(true) ?: return null)
    }

    override fun insertWeather(rows: List<WeatherEntity>) {
        db.runInTransaction { for (r in rows) db.context().upsertWeather(r) }
    }

    override fun weather(tripId: Long) = db.context().weatherForTrip(tripId)

    override fun setTags(tripId: Long, tags: Set<String>) {
        requireKnownTags(tags)
        db.runInTransaction {
            db.context().deleteTags(tripId)
            for (t in tags) db.context().insertTag(TagEntity(tripId, t))
        }
    }

    override fun tags(tripId: Long) = db.context().tagsForTrip(tripId).map { it.tag }.toSet()

    override fun setNote(tripId: Long, text: String, nowMs: Long) {
        val note = normalizeNote(text)
        if (note == null) db.context().deleteNote(tripId) else db.context().upsertNote(NoteEntity(tripId, note, nowMs))
    }

    override fun note(tripId: Long) = db.context().noteForTrip(tripId)?.text

    /** Closed trips newest first, with their stored summaries. Not on the main thread. */
    fun closedTrips(): List<ClosedTripRow> = db.trips().closedTrips()

    /** End time of the most recently ended trip, or null when no trip has ended. Not on the main thread. */
    fun lastTripEndMs(): Long? = db.trips().lastEndMs()

    override fun addOdometer(tMs: Long, utcOffsetMin: Int, km: Double, unit: String) {
        require(unit == "km" || unit == "mi") { "unit must be km or mi: $unit" }
        db.trips().insertOdometer(OdometerEntity(0, tMs, utcOffsetMin, km, unit))
    }

    override fun trips(fromMs: Long, toMs: Long) = db.trips().closedTripsStarting(fromMs, toMs)
        .map { TripInfo(it.id, it.startMs, it.endMs, it.utcOffsetMin, it.closeReason ?: "") }

    override fun events(fromMs: Long, toMs: Long) =
        db.events().inRange(fromMs, toMs).map { it.tripId to TripEvent(it.tMs, it.type, it.detail) }

    override fun summary(tripId: Long) = db.trips().summaryJson(tripId)?.let { SummaryJson.decode(it) }

    override fun context(tripId: Long) = tripContextOf(weather(tripId), tags(tripId), note(tripId), warnings(tripId))

    override fun odometer() = db.trips().odometer().map { OdometerReading(it.tMs, it.utcOffsetMin, it.km, it.enteredUnit) }

    override fun fillUps(): List<FillUp> = db.fuel().all().map { FillUp(it.id, it.tMs, it.utcOffsetMin, it.litres, it.totalPrice, it.full, it.odometerKm, it.odometerSource, it.note) }

    fun addFillUp(f: FillUp): Long = db.fuel().insert(entityOf(f.copy(id = 0)))

    fun updateFillUp(f: FillUp) = db.fuel().update(entityOf(f))

    fun deleteFillUp(id: Long) = db.fuel().delete(id)

    private fun entityOf(f: FillUp) =
        FuelUpEntity(f.id, f.tMs, f.utcOffsetMin, f.litres, f.totalPrice, f.full, f.odometerKm, f.odometerSource, f.note)

    /**
     * The newest stored dashboard odometer sample at or before [atOrBeforeMs] and not older than [maxAgeMs]: time and km.
     * Only trips whose time span overlaps the window are searched, so the (tripId, tMs) index is used.
     */
    fun latestCarOdometer(atOrBeforeMs: Long, maxAgeMs: Long): Pair<Long, Double>? {
        val raw = db.samples().latestRaw("18DAF160", "did_7022", atOrBeforeMs, atOrBeforeMs - maxAgeMs) ?: return null
        val km = carOdometerKm(raw.raw ?: return null) ?: return null
        return raw.tMs to km
    }
}

/** Kilometres from a stored `did_7022` hex payload; null when the hex is malformed or too short. */
internal fun carOdometerKm(raw: String): Double? {
    if (raw.length % 2 != 0) return null
    val bytes = ByteArray(raw.length / 2)
    for (i in bytes.indices) bytes[i] = (raw.substring(2 * i, 2 * i + 2).toIntOrNull(16) ?: return null).toByte()
    return HondaDecoder.decode("60", 0x7022, bytes).firstOrNull { it.first == "odometer_car" }?.second
}
