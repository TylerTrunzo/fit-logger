package com.fitlogger.app.warn

import com.fitlogger.app.data.FakeTripStore
import com.fitlogger.app.data.TripCloser
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripSummary
import com.fitlogger.obd.warn.Warning
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarningServiceTest {
    private val report = DiscoveryReport(emptyMap(), emptyList(), null, false, null)
    private val store = FakeTripStore()

    private fun summary(vararg n: Pair<String, Double?>) = TripSummary(linkedMapOf(*n), linkedMapOf())

    private fun closedTrip(start: Long, summary: TripSummary, once: List<OncePerTripRecord> = emptyList()): Long {
        val id = store.openTrip(start, 0, "UTC", report, "t")
        once.forEach { store.insertOnce(id, it) }
        store.closeTrip(id, start + 1000, "engine_off", summary, emptyList(), false)
        return id
    }

    @Test fun afterTripStoresAndReturns() {
        val id = closedTrip(0, summary("warm_ltft_avg" to 15.0, "warm_s" to 300.0))
        val live = Warning("coolant", true, 500, 114.0, 113.0, "Coolant 114 °C (limit 113 °C)")
        store.insertWarnings(id, listOf(live))

        val all = WarningService(store).afterTrip(id, 1000)

        assertEquals(listOf("coolant", "ltft"), all.map { it.rule })
        assertTrue(all.first().live)
        assertFalse(all.last().live)
        assertEquals(all, store.warnings(id))
    }

    @Test fun afterTripKeepsLiveCopyAndAddsAfterTripOfSameRule() {
        val id = closedTrip(0, summary("coolant_max_c" to 120.0))
        store.insertWarnings(id, listOf(Warning("coolant", true, 500, 114.0, 113.0, "live")))
        val all = WarningService(store).afterTrip(id, 1000)
        assertEquals(listOf(true, false), all.filter { it.rule == "coolant" }.map { it.live })
    }

    @Test fun cleanTripHasNoWarnings() {
        val id = closedTrip(0, summary("warm_ltft_avg" to 1.0, "warm_s" to 300.0))
        assertTrue(WarningService(store).afterTrip(id, 1000).isEmpty())
    }

    @Test fun interruptedTripGetsWarnings() {
        closedTrip(0, summary(), listOf(OncePerTripRecord(10, "dtc_stored", "P0100", "")))
        val id = store.openTrip(100_000, 0, "UTC", report, "t")
        store.insertSamples(id, listOf(Sample(100_000, "E", "speed", 0.0, null)))
        store.insertOnce(id, OncePerTripRecord(100_100, "dtc_stored", "P0300", ""))

        TripCloser.closeInterrupted(store)

        assertEquals(listOf("dtc"), store.warnings(id).map { it.rule })
    }

    @Test fun failingEvaluationStillClosesInterruptedTrip() {
        val id = store.openTrip(0, 0, "UTC", report, "t")
        val failing = object : com.fitlogger.app.data.TripStore by store {
            override fun history(beforeTripId: Long, limit: Int): List<com.fitlogger.obd.warn.PastTrip> = error("boom")
        }
        val errors = mutableListOf<Long>()
        assertEquals(1, TripCloser.closeInterrupted(failing) { tid, _ -> errors += tid })
        assertEquals("interrupted", store.trips.getValue(id).reason)
        assertEquals(listOf(id), errors)
    }

    @Test fun historyExcludesCurrentTrip() {
        val a = closedTrip(0, summary())
        val b = closedTrip(10_000, summary())
        val c = closedTrip(20_000, summary())
        assertEquals(2, store.history(c, 30).size)
        assertEquals(listOf(b, a), store.trips.values.filter { it.id < c }.sortedByDescending { it.id }.map { it.id })
        assertEquals(1, store.history(c, 1).size)
        assertTrue(store.history(a, 30).isEmpty())
    }

    @Test fun liveWarningsOncePerTripWithStoredEvent() {
        val id = closedTrip(0, summary()) // previous trip: MIL off
        store.insertSamples(id, listOf(Sample(5, "E", "mil_on", 0.0, null)))
        val cur = store.openTrip(50_000, 0, "UTC", report, "t")
        val live = LiveWarnings(store)
        val hot = mapOf("coolant_1" to (115.0 to 60_000L))
        assertTrue(live.onRecording(cur, hot, 60_000).isEmpty())
        val fired = live.onRecording(cur, hot + ("coolant_1" to (115.0 to 80_000L)), 80_000)
        assertEquals(listOf("coolant"), fired.map { it.rule })
        assertEquals(fired, store.warnings(cur))
        assertEquals(listOf("warning"), store.trips.getValue(cur).events.map { it.type })
        assertTrue(live.onRecording(cur, hot + ("coolant_1" to (115.0 to 90_000L)), 90_000).isEmpty())
    }

    @Test fun sameTripAfterReconnectDoesNotAlertAgainNewTripDoes() {
        val first = store.openTrip(0, 0, "UTC", report, "t")
        val live = LiveWarnings(store)
        fun hot(t: Long) = mapOf("coolant_1" to (115.0 to t))
        live.onRecording(first, hot(1_000), 1_000)
        assertEquals(1, live.onRecording(first, hot(25_000), 25_000).size)
        // Reconnect: the same trip continues, with the same holder.
        assertTrue(live.onRecording(first, hot(40_000), 40_000).isEmpty())
        assertEquals(1, live.active.size, "line kept across the reconnect")
        assertEquals(1, store.warnings(first).size)
        // A new trip starts fresh.
        val second = store.openTrip(100_000, 0, "UTC", report, "t")
        assertTrue(live.active.isNotEmpty())
        live.onRecording(second, hot(101_000), 101_000)
        assertTrue(live.active.isEmpty())
        assertEquals(1, live.onRecording(second, hot(125_000), 125_000).size)
        assertEquals(1, store.warnings(second).size)
    }

    @Test fun milAlertUsesPreviousTripLastReading() {
        val prev = closedTrip(0, summary())
        store.insertSamples(prev, listOf(Sample(5, "E", "mil_on", 0.0, null)))
        val cur = store.openTrip(50_000, 0, "UTC", report, "t")
        val fired = LiveWarnings(store).onRecording(cur, mapOf("mil_on" to (1.0 to 51_000L)), 51_000)
        assertEquals(listOf("dtc"), fired.map { it.rule })
    }

    @Test fun texts() {
        val coolant = Warning("coolant", true, 0, 114.0, 113.0, "Coolant 114 °C (limit 113 °C)")
        assertEquals("Coolant 114 °C (limit 113 °C) — pull over when safe", liveAlertText(coolant))
        val mil = Warning("dtc", true, 0, 1.0, null, "Check-engine light came on")
        assertEquals("Check-engine light came on", liveAlertText(mil))
        assertEquals("No warnings", afterTripText(emptyList()))
        assertEquals("a\nb", afterTripText(listOf(coolant.copy(detail = "a"), mil.copy(detail = "b"))))
    }
}
