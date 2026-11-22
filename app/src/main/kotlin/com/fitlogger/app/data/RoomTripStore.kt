package com.fitlogger.app.data

import com.fitlogger.app.export.ExportSource
import com.fitlogger.app.export.TripInfo
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.export.OdometerReading
import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.PollStat
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummary

/**
 * [TripStore] and [ExportSource] on Room. Thin by design: the logic lives in [RoomRecordSink], [TripCloser], [TripRow]
 * and the export's ExportManager.
 */
class RoomTripStore(private val db: FitDatabase, private val pageSize: Int = 5_000) : TripStore, ExportSource {
    companion object {
        @Volatile private var instance: RoomTripStore? = null

        /** The process-wide store over [FitDatabase.get] (one channel-id cache per process). No I/O here. */
        fun get(context: android.content.Context): RoomTripStore {
            check(!FitDatabase.isSwapping()) { "database is being restored" }
            return instance ?: synchronized(this) { instance ?: RoomTripStore(FitDatabase.get(context)).also { instance = it } }
        }

        /** Drops the process-wide store (its database was closed for a restore). */
        internal fun forget() = synchronized(this) { instance = null }
    }

    private val channelIds = HashMap<Pair<String, String>, Int>()
    private val channelsById = HashMap<Int, ChannelEntity>()

    /** Deletes every row and forgets the cached channel ids (they would point at deleted rows). Not on the main thread. */
    @Synchronized
    fun clearAll() {
        db.clearAllTables()
        channelIds.clear()
        channelsById.clear()
    }

    private fun loadChannels() {
        if (channelsById.isNotEmpty()) return
        db.channels().all().forEach { remember(it) }
    }

    private fun remember(c: ChannelEntity) {
        channelIds[c.source to c.key] = c.id
        channelsById[c.id] = c
    }

    /** Dictionary id for (source, key); any key is accepted, unit `raw` when the catalog does not know it. */
    @Synchronized
    private fun channelId(source: String, key: String): Int {
        loadChannels()
        channelIds[source to key]?.let { return it }
        val unit = PidCatalog.channel(key)?.unit ?: "raw"
        db.channels().insert(ChannelEntity(source = source, key = key, unit = unit))
        val id = checkNotNull(db.channels().id(source, key))
        remember(ChannelEntity(id, source, key, unit))
        return id
    }

    @Synchronized
    private fun channel(id: Int): ChannelEntity {
        loadChannels()
        return channelsById[id] ?: db.channels().all().onEach { remember(it) }.first { it.id == id }
    }

    override fun openTrip(startMs: Long, utcOffsetMin: Int, zoneId: String, report: DiscoveryReport, appVersion: String) =
        db.trips().insert(TripRow.from(startMs, utcOffsetMin, zoneId, report, appVersion))

    override fun openTripIds() = db.trips().openTripIds()
    override fun tripStartMs(tripId: Long) = db.trips().startMs(tripId)

    override fun insertSamples(tripId: Long, samples: List<Sample>) {
        if (samples.isEmpty()) return
        db.runInTransaction {
            db.samples().insert(samples.map { SampleEntity(0, tripId, it.tMs, channelId(it.source, it.key), it.value, it.raw) })
        }
    }

    override fun insertEvent(tripId: Long?, e: TripEvent) =
        db.events().insert(EventEntity(0, tripId, e.tMs, e.type, e.detail))

    override fun insertOnce(tripId: Long, r: OncePerTripRecord) =
        db.events().insertOnce(OncePerTripEntity(0, tripId, r.tMs, r.kind, r.code, r.value))

    override fun samples(tripId: Long): Sequence<Sample> = sequence {
        var afterT = Long.MIN_VALUE
        var afterId = Long.MIN_VALUE
        while (true) {
            val page = db.samples().page(tripId, afterT, afterId, pageSize)
            for (s in page) {
                val c = channel(s.channelId)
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

    override fun lastDistanceSinceClearKm() = db.samples().lastDistanceSinceClear()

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

    override fun odometer() = db.trips().odometer().map { OdometerReading(it.tMs, it.utcOffsetMin, it.km, it.enteredUnit) }
}
