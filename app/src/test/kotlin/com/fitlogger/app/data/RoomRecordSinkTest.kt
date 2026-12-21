package com.fitlogger.app.data

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.EcuInfo
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.PollStat
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

class RoomRecordSinkTest {
    private val ecu = "18DAF10E"
    private val report = DiscoveryReport(
        adapterInfo = mapOf("ATI" to "ELM327 v1.5", "STDI" to "OBDLink MX+"),
        ecus = listOf(EcuInfo(0x18DAF10E, setOf(0x0C, 0x0D), emptySet(), emptySet())),
        vin = "JHMGK5H70KX000000",
        multiPidSupported = true,
        meanResponseMs = 40.0,
    )

    // 2026-11-21T12:00:00Z
    private val t0 = Instant.parse("2026-11-21T12:00:00Z").toEpochMilli()
    private var now = t0
    private val store = FakeTripStore()
    private val sink = RoomRecordSink(store, { now }, { ZoneId.of("Europe/Belgrade") }, "1.2.3")

    private fun s(tMs: Long, key: String, v: Double?, source: String = ecu) = Sample(tMs, source, key, v, null)
    private fun trip() = store.trips.values.single()

    @Test fun eventOnOpenTripRefusedWithoutTrip() {
        assertFalse(sink.eventOnOpenTrip(TripEvent(now, "learning_marker", "baseline:start")))
        assertTrue(store.looseEvents.isEmpty(), "a refused marker is not written between trips")
        sink.tripStarted(now, report)
        assertTrue(sink.eventOnOpenTrip(TripEvent(now, "learning_marker", "baseline:start")))
        assertEquals(listOf("baseline:start"), trip().events.filter { it.type == "learning_marker" }.map { it.detail })
        sink.tripEnded(now + 1000, "engine_off", emptyList())
        assertFalse(sink.eventOnOpenTrip(TripEvent(now, "learning_marker", "baseline:end")))
        assertEquals(1, trip().events.count { it.type == "learning_marker" })
    }

    @Test fun flushesWithin2s() {
        sink.tripStarted(now, report)
        sink.samples(listOf(s(now, "rpm", 800.0)))
        now += 1000
        sink.samples(listOf(s(now, "rpm", 810.0)))
        assertEquals(0, trip().samples.size, "buffered under 2 s")
        now += 1000
        sink.flushIfDue()
        assertEquals(2, trip().samples.size, "flushed once the oldest buffered sample is 2 s old")
        assertEquals(1, store.insertCalls, "one batch")
    }

    @Test fun flushesOnSampleArrivalAfter2s() {
        sink.tripStarted(now, report)
        sink.samples(listOf(s(now, "rpm", 800.0)))
        now += 2000
        sink.samples(listOf(s(now, "rpm", 810.0)))
        assertEquals(2, trip().samples.size)
    }

    @Test fun flushesOnTripEnd() {
        sink.tripStarted(now, report)
        sink.samples(listOf(s(now, "rpm", 800.0), s(now, "speed", 0.0)))
        now += 500
        sink.tripEnded(now, "engine_off", emptyList())
        assertEquals(2, trip().samples.size)
        assertEquals(now, trip().endMs)
        assertEquals("engine_off", trip().reason)
    }

    @Test fun flushesOnClose() {
        sink.tripStarted(now, report)
        sink.samples(listOf(s(now, "rpm", 800.0)))
        sink.close()
        assertEquals(1, trip().samples.size)
    }

    @Test fun summaryWrittenOnTripEnd() {
        sink.tripStarted(now, report)
        // 100 s at 36 km/h = 1 km
        for (i in 0..200) {
            now = t0 + i * 500L
            sink.samples(listOf(s(now, "speed", 36.0), s(now, "rpm", 1500.0)))
        }
        val stats = listOf(PollStat(ecu, 0x0D, 201, 201))
        sink.tripEnded(now, "engine_off", stats)
        val t = trip()
        val summary = t.summary!!
        assertEquals(1.0, summary.numbers["distance_km"]!!, 0.01)
        assertEquals(100.0, summary.numbers["duration_s"]!!, 0.001)
        assertEquals(stats, t.stats)
        assertFalse(t.shortTrip, "engine on for 100 s")
        assertNull(sink.openTripStartMs())
    }

    @Test fun shortTripFlagged() {
        sink.tripStarted(now, report)
        for (i in 0..20) {
            now = t0 + i * 1000L
            sink.samples(listOf(s(now, "rpm", 800.0)))
        }
        sink.tripEnded(now, "engine_off", emptyList())
        assertTrue(trip().shortTrip)
    }

    @Test fun tripStoresOffsetAndZone() {
        sink.tripStarted(now, report)
        val t = trip()
        assertEquals(60, t.utcOffsetMin, "CET in November")
        assertEquals("Europe/Belgrade", t.zoneId)
        assertEquals(t0, t.startMs)
        assertEquals("1.2.3", t.appVersion)
        assertEquals(t0, sink.openTripStartMs())
    }

    @Test fun gpsDroppedWithoutOpenTrip() {
        sink.gpsSamples(listOf(s(now, "gps_lat", 44.8, "GPS")))
        sink.tripStarted(now, report)
        sink.tripEnded(now + 100, "engine_off", emptyList())
        assertTrue(trip().samples.none { it.source == "GPS" })
    }

    @Test fun gpsStoredDuringTrip() {
        sink.tripStarted(now, report)
        sink.gpsSamples(listOf(s(now, "gps_lat", 44.8, "GPS")))
        sink.close()
        assertEquals(listOf("gps_lat"), trip().samples.map { it.key })
    }

    @Test fun phoneSamplesOnlyDuringTrip() {
        sink.phoneSamples(listOf(s(now, "phone_pressure", 101.3, "PHONE")))
        sink.tripStarted(now, report)
        sink.phoneSamples(listOf(s(now + 1000, "phone_accel_x", 0.1, "PHONE")))
        sink.close()
        assertEquals(listOf("phone_accel_x"), trip().samples.map { it.key })
    }

    @Test fun latestAdapterSampleBeforeStartKeptOthersDropped() {
        sink.samples(listOf(s(now - 30_000, "adapter_voltage", 12.4, "ADAPTER"), s(now - 30_000, "rpm", 0.0)))
        sink.samples(listOf(s(now - 15_000, "adapter_voltage", 12.5, "ADAPTER")))
        sink.tripStarted(now, report)
        sink.samples(listOf(s(now + 1000, "rpm", 800.0)))
        sink.tripEnded(now + 1500, "engine_off", emptyList())
        val t = trip()
        assertEquals(listOf(Triple(now - 15_000, "adapter_voltage", 12.5), Triple(now + 1000, "rpm", 800.0)),
            t.samples.sortedBy { it.tMs }.map { Triple(it.tMs, it.key, it.value) })
        assertEquals(12.5, t.summary!!.numbers["adapter_voltage_before_start"])
    }

    @Test fun pendingAdapterSampleUsedOnlyOnce() {
        sink.samples(listOf(s(now - 1000, "adapter_voltage", 12.5, "ADAPTER")))
        sink.tripStarted(now, report)
        sink.tripEnded(now + 1000, "engine_off", emptyList())
        now += 10_000
        sink.tripStarted(now, report)
        sink.close()
        assertEquals(0, store.trips.getValue(2).samples.size)
    }

    @Test fun endTimeIsLastSampleWhenTripEndsLongAfterIt() {
        // Ruling H: after a reconnect whose engine never came back, the recorder closes at the connect time.
        sink.tripStarted(now, report)
        sink.samples(listOf(s(now + 5000, "rpm", 800.0)))
        sink.tripEnded(now + 5000 + 30_001, "engine_off", emptyList())
        assertEquals(now + 5000, trip().endMs)
    }

    @Test fun endTimeKeptWhenWithin30sOfLastSample() {
        sink.tripStarted(now, report)
        sink.samples(listOf(s(now + 5000, "rpm", 0.0)))
        sink.tripEnded(now + 5000 + 30_000, "engine_off", emptyList())
        assertEquals(now + 35_000, trip().endMs)
    }

    @Test fun eventsAndOncePerTripGoToTheOpenTrip() {
        sink.event(TripEvent(now - 10, "connected", ""))
        sink.tripStarted(now, report)
        sink.event(TripEvent(now, "trip_start", ""))
        sink.oncePerTrip(OncePerTripRecord(now, "dtc_stored", "P0301", "trip_start"))
        sink.tripEnded(now + 100, "engine_off", emptyList())
        sink.event(TripEvent(now + 200, "idle_disconnect", ""))
        assertEquals(listOf("connected", "idle_disconnect"), store.looseEvents.map { it.type })
        assertEquals(listOf("trip_start"), trip().events.map { it.type })
        assertEquals(listOf("P0301"), trip().once.map { it.code })
    }
}
