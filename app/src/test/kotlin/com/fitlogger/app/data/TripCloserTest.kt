package com.fitlogger.app.data

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.record.Sample
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TripCloserTest {
    private val report = DiscoveryReport(emptyMap(), emptyList(), null, false, null)
    private val store = FakeTripStore()

    private fun openWithSpeed(startMs: Long, seconds: Int): Long {
        val id = store.openTrip(startMs, 60, "Europe/Belgrade", report, "1.0.0")
        store.insertSamples(id, (0..seconds * 2).map { Sample(startMs + it * 500L, "18DAF10E", "speed", 36.0, null) })
        return id
    }

    @Test fun openTripClosedAsInterrupted() {
        val id = openWithSpeed(10_000, 100)
        assertEquals(1, TripCloser.closeInterrupted(store))
        val t = store.trips.getValue(id)
        assertEquals("interrupted", t.reason)
        assertEquals(10_000 + 100_000L, t.endMs, "end = last sample time")
        assertEquals(201, t.samples.size, "samples kept")
        assertTrue(store.openTripIds().isEmpty())
        assertEquals(listOf("app_restart"), t.events.map { it.type })
    }

    @Test fun interruptedTripGetsSummary() {
        val id = openWithSpeed(0, 100)
        TripCloser.closeInterrupted(store)
        val summary = store.trips.getValue(id).summary!!
        assertEquals(1.0, summary.numbers["distance_km"]!!, 0.01)
        assertTrue(summary.texts["flags"]!!.split("; ").contains("interrupted"))
    }

    @Test fun tripWithoutSamplesEndsAtStart() {
        val id = store.openTrip(5_000, 0, "UTC", report, "1.0.0")
        TripCloser.closeInterrupted(store)
        assertEquals(5_000L, store.trips.getValue(id).endMs)
        assertTrue(store.trips.getValue(id).shortTrip)
    }

    @Test fun closedTripsUntouchedAndAllOpenOnesClosed() {
        val a = openWithSpeed(0, 10)
        val b = openWithSpeed(100_000, 10)
        val c = openWithSpeed(200_000, 10)
        store.trips.getValue(b).endMs = 105_000
        store.trips.getValue(b).reason = "engine_off"
        assertEquals(2, TripCloser.closeInterrupted(store))
        assertEquals("engine_off", store.trips.getValue(b).reason)
        assertEquals(listOf("interrupted", "interrupted"), listOf(a, c).map { store.trips.getValue(it).reason })
        assertEquals(0, TripCloser.closeInterrupted(store))
    }
}
