package com.fitlogger.app.data

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.record.TripSummary
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SummaryRefresherTest {
    private val report = DiscoveryReport(emptyMap(), emptyList(), null, false, null)
    private val store = FakeTripStore()
    private val events = mutableListOf<Pair<Long, String>>()
    private val refresher = SummaryRefresher(store, onEvent = { id, d -> events += id to d })

    private fun closedTrip(startMs: Long, version: Int = TripSummarizer.VERSION, reason: String = "engine_off"): Long {
        val id = store.openTrip(startMs, 0, "UTC", report, "1.0.0")
        store.insertSamples(id, (0..20).map { Sample(startMs + it * 500L, "18DAF10E", "speed", 36.0, null) })
        val old = TripSummary(linkedMapOf("distance_km" to 999.0), linkedMapOf("flags" to "old"))
        store.closeTrip(id, startMs + 10_000, reason, old, emptyList(), false)
        store.trips.getValue(id).summaryVersion = version
        return id
    }

    @Test fun refreshesOnlyOldVersions() = runBlocking {
        val old = closedTrip(0, version = 1)
        val cur = closedTrip(100_000)
        refresher.run()
        assertEquals(0.1, store.trips.getValue(old).summary!!.numbers["distance_km"]!!, 0.01)
        assertEquals(999.0, store.trips.getValue(cur).summary!!.numbers["distance_km"])
        assertEquals(TripSummarizer.VERSION, store.trips.getValue(old).summaryVersion)
        assertTrue(store.tripsNeedingSummary(TripSummarizer.VERSION).isEmpty())
        assertNull(refresher.progress.value)
    }

    @Test fun usesStoredCloseReason() = runBlocking {
        val id = closedTrip(0, version = 1, reason = "interrupted")
        refresher.run()
        assertTrue(store.trips.getValue(id).summary!!.texts["flags"]!!.contains("interrupted"))
    }

    @Test fun failureKeepsOldSummaryAndRecordsEvent() = runBlocking {
        val bad = closedTrip(0, version = 1)
        val good = closedTrip(100_000, version = 1)
        store.replaceFailures[bad] = IllegalStateException("boom")
        refresher.run()
        assertEquals(999.0, store.trips.getValue(bad).summary!!.numbers["distance_km"])
        assertEquals(listOf(bad to "summary_refresh_failed: boom"), events)
        assertEquals(0.1, store.trips.getValue(good).summary!!.numbers["distance_km"]!!, 0.01)
    }

    @Test fun secondRunAfterInterruptionFinishesTheRest() = runBlocking {
        val a = closedTrip(0, version = 1)
        val b = closedTrip(100_000, version = 1)
        lateinit var job: kotlinx.coroutines.Job
        store.afterReplace = { job.cancel() }
        job = launch(kotlinx.coroutines.Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) { refresher.run() }
        job.start()
        job.join()
        assertEquals(listOf(b), store.tripsNeedingSummary(TripSummarizer.VERSION))
        store.afterReplace = null
        refresher.run()
        assertTrue(store.tripsNeedingSummary(TripSummarizer.VERSION).isEmpty())
        assertEquals(TripSummarizer.VERSION, store.trips.getValue(a).summaryVersion)
        assertNull(refresher.progress.value)
    }

    @Test fun failureEventIsStoredOnTheTrip() {
        val id = closedTrip(0)
        SummaryRefresher.recordFailure(store, id, "summary_refresh_failed: boom", 5L)
        assertEquals(listOf(TripEvent(5L, "summary_refresh_failed", "summary_refresh_failed: boom")), store.trips.getValue(id).events)
    }

    @Test fun openTripNotTouched() = runBlocking {
        val id = store.openTrip(0, 0, "UTC", report, "1.0.0")
        refresher.run()
        assertNull(store.trips.getValue(id).summary)
        assertTrue(store.writes.isEmpty())
    }

    @Test fun refreshDoesNotTouchTagsNotesWeather() = runBlocking {
        val id = closedTrip(0, version = 1)
        refresher.run()
        assertEquals(listOf("replaceSummary:$id"), store.writes)
        assertEquals(emptyList<TripEvent>(), store.trips.getValue(id).events)
    }

    @Test fun tripWithNoSummaryGetsOne() = runBlocking {
        val id = closedTrip(0)
        store.trips.getValue(id).summary = null
        refresher.run()
        assertTrue(store.trips.getValue(id).summary != null)
    }

    /** The store's samples() is `withDecoded(paged raw rows)`; this checks that composition on a did_4004 block. */
    @Test fun samplesIncludeDecoded() {
        val raw = Sample(2, "18DAF128", "did_4004", null, ("00".repeat(8) + "32323232").padEnd(94, '0'))
        val out = com.fitlogger.obd.honda.withDecoded(sequenceOf(raw)).toList()
        assertEquals(raw, out[0])
        assertEquals("decoded", out[1].source)
        assertTrue(out.drop(1).any { it.key == "wheel_speed_avg" })
    }
}
