package com.fitlogger.obd.record

import com.fitlogger.obd.Dir
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.FakeAdapter
import com.fitlogger.obd.RecordingSink
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/** Keeps everything the recorder hands over. */
internal class FakeRecordSink(var open: Long? = null) : RecordSink {
    data class End(val tMs: Long, val reason: String, val stats: List<PollStat>)

    val starts = mutableListOf<Long>()
    /** For each trip start, how many sample batches had arrived before it. */
    val batchesBeforeStart = mutableListOf<Int>()
    val batches = mutableListOf<List<Sample>>()
    val samples get() = batches.flatten()
    val events = mutableListOf<TripEvent>()
    val once = mutableListOf<OncePerTripRecord>()
    val ends = mutableListOf<End>()

    override fun openTripStartMs() = open
    override fun tripStarted(tMs: Long, report: DiscoveryReport) {
        starts += tMs
        batchesBeforeStart += batches.size
        open = tMs
    }
    override fun samples(batch: List<Sample>) {
        batches += batch
    }
    override fun event(e: TripEvent) {
        events += e
    }
    override fun oncePerTrip(r: OncePerTripRecord) {
        once += r
    }
    override fun tripEnded(tMs: Long, reason: String, stats: List<PollStat>) {
        ends += End(tMs, reason, stats)
        open = null
    }
}

/**
 * The owner's 2019 Fit as seen by the adapter: 29-bit CAN only (answers on ATSP7), one engine ECU 18DAF10E,
 * Mode 01 PIDs 01 04 0B 0C 0D 0E 11 31 41 67, MID 01, Mode 09 PID 02 (VIN). Multi-PID requests are answered.
 */
private class FakeCar(
    private val now: () -> Long,
    val rpm: (Long) -> Int? = { 800 },
    val distanceKm: Int = 112,
    val dtc03: String = "4300",
    val dtc07: String = "4700",
    /** (command, 1-based occurrence) → payload hex, or "NO DATA"; null = normal reply. */
    val override: (String, Int) -> String? = { _, _ -> null },
    /** From this time on, every write fails like a dropped Bluetooth link. */
    val failAtMs: Long? = null,
    /** The adapter's battery voltage reading (ATRV) at a time; null = the adapter does not answer (a timeout). */
    val volts: (Long) -> Double? = { 12.4 },
) {
    private var protocol = "6"
    /** Every command with the virtual time it was answered. */
    val log = mutableListOf<Pair<Long, String>>()

    private fun ok(vararg lines: String) = listOf(lines.joinToString("\r") + "\r\r>")

    private fun frames(payloadHex: String): Array<String> {
        val h = "18DAF10E"
        val n = payloadHex.length / 2
        if (n <= 7) return arrayOf(h + "%02X".format(n) + payloadHex)
        val out = mutableListOf(h + "1%03X".format(n) + payloadHex.substring(0, 12))
        var i = 12
        var seq = 1
        while (i < payloadHex.length) {
            out += h + "2%X".format(seq and 0xF) + payloadHex.substring(i, minOf(i + 14, payloadHex.length))
            i += 14
            seq++
        }
        return out.toTypedArray()
    }

    private fun data(pid: Int, t: Long): String? = when (pid) {
        0x01 -> "00076500"
        0x04 -> "40"
        0x0B -> "21"
        0x0C -> rpm(t)?.let { "%04X".format(it * 4) }
        0x0D -> "20"
        0x0E -> "90"
        0x11 -> "30"
        0x31 -> "%04X".format(distanceKm)
        0x41 -> "00000000"
        0x67 -> "015A00"
        else -> null
    }

    private val bitmaps = mapOf("0100" to "4100903C8001", "0120" to "412000008001", "0140" to "414080000001", "0160" to "416002000000")
    private val vinHex = "1HGGK5H40KM000001".map { "%02X".format(it.code) }.joinToString("")

    fun reply(cmd: String, n: Int): List<String> {
        val t = now()
        if (failAtMs != null && t >= failAtMs) throw IOException("socket closed")
        log += t to cmd
        if (cmd.startsWith("ATSP")) protocol = cmd.removePrefix("ATSP")
        override(cmd, n)?.let { return if (it == "NO DATA") ok(it) else ok(*frames(it)) }
        return when {
            cmd == "ATZ" -> ok("ELM327 v1.4")
            cmd == "ATI" -> ok("ELM327 v1.4b")
            cmd == "STDI" -> ok("OBDLink MX+ r1")
            cmd == "ATRV" -> volts(t)?.let { ok(String.format(java.util.Locale.ROOT, "%.1fV", it)) } ?: emptyList()
            cmd.startsWith("AT") -> ok("OK")
            cmd in bitmaps -> if (protocol == "7") ok(*frames(bitmaps.getValue(cmd))) else ok("NO DATA")
            cmd == "0600" -> ok(*frames("460080000000"))
            cmd == "0601" -> ok(*frames("46010A000A00"))
            cmd == "0900" -> ok(*frames("490040000000"))
            cmd == "0902" -> ok(*frames("490201$vinHex"))
            cmd == "03" -> ok(*frames(dtc03))
            cmd == "07" -> ok(*frames(dtc07))
            cmd == "0A" -> ok(*frames("4A00"))
            cmd.startsWith("01") && cmd.length >= 4 -> {
                val pids = cmd.drop(2).chunked(2).map { it.toInt(16) }
                val parts = pids.mapNotNull { p -> data(p, t)?.let { "%02X".format(p) + it } }
                if (parts.isEmpty()) ok("NO DATA") else ok(*frames("41" + parts.joinToString("")))
            }
            else -> ok("?")
        }
    }

    val adapter = FakeAdapter(emptyMap(), replyDelayMs = 50, replyOverride = ::reply)

    fun sent(): List<String> = log.map { it.second }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TripRecorderTest {
    private val fastChunk = "01040B0C0D0E11"

    private fun TestScope.clock(): () -> Long = { testScheduler.currentTime }

    private fun TestScope.car(
        rpm: (Long) -> Int? = { 800 },
        dtc03: String = "4300",
        dtc07: String = "4700",
        override: (String, Int) -> String? = { _, _ -> null },
        failAtMs: Long? = null,
        volts: (Long) -> Double? = { 12.4 },
    ) = FakeCar(clock(), rpm, 112, dtc03, dtc07, override, failAtMs, volts)

    /** Runs until the flow completes, [stop] holds, or virtual time passes [untilMs] (checked at each status). */
    private suspend fun TestScope.record(
        car: FakeCar,
        sink: FakeRecordSink,
        transcript: RecordingSink = RecordingSink(),
        previousKm: Double? = null,
        untilMs: Long = Long.MAX_VALUE,
        config: RecorderConfig = RecorderConfig(),
        stop: () -> Boolean = { false },
        liveKeeper: LiveTotalsKeeper? = null,
    ): List<RecorderStatus> =
        TripRecorder.run(car.adapter, sink, transcript, clock(), previousKm, config, null, liveKeeper)
            .transformWhile { emit(it); testScheduler.currentTime < untilMs && !stop() }
            .toList()

    /** Mode 01 polls sent during the trip (after the once-per-trip reads). */
    private fun FakeCar.tripPolls(): List<Pair<Long, String>> {
        val i = log.indexOfFirst { it.second == "0A" }
        return log.drop(i + 1).filter { it.second.startsWith("01") }
    }

    @Test fun learnsLengthsThenPollsMulti() = runTest {
        val car = car()
        val transcript = RecordingSink()
        record(car, FakeRecordSink(), transcript, untilMs = 10_000)
        val sent = car.sent()
        val learning = sent.subList(sent.indexOf("010C0D") + 1, sent.indexOf("0A")).toSet()
        for (pid in listOf("0101", "0104", "010B", "010C", "010D", "010E", "0111", "0131", "0141", "0167")) {
            assertTrue(pid in learning, "learned $pid: $learning")
        }
        val polls = car.tripPolls().map { it.second }
        assertEquals(fastChunk, polls.first())
        assertTrue(polls.all { (it.length - 2) / 2 <= 6 }, "$polls")
        assertTrue(polls.count { it.length > 4 } >= 10, "$polls")
        // polling traffic is not transcribed; discovery is
        val tx = transcript.entries.filter { it.dir == Dir.TX }.map { it.text }
        assertTrue("0100" in tx && "0167" in tx)
        assertTrue(fastChunk !in tx)
    }

    @Test fun samplesDecodedWithSourceHeader() = runTest {
        val sink = FakeRecordSink()
        record(car(), sink, untilMs = 5_000)
        val rpm = sink.samples.first { it.key == "rpm" }
        assertEquals("18DAF10E", rpm.source)
        assertEquals(800.0, rpm.value)
        assertNull(rpm.raw)
        assertTrue(sink.samples.any { it.source == "ADAPTER" && it.key == "adapter_voltage" && it.value == 12.4 })
    }

    @Test fun waitsForEngineBeforeTripStart() = runTest {
        val sink = FakeRecordSink()
        record(car(rpm = { t -> if (t < 10_000) 0 else 800 }), sink, untilMs = 25_000)
        assertEquals(1, sink.starts.size)
        assertTrue(sink.starts.single() >= 10_000, "started at ${sink.starts}")
        assertEquals(1, sink.events.count { it.type == "trip_start" })
    }

    @Test fun shortStallDoesNotEndTrip() = runTest {
        val sink = FakeRecordSink()
        record(car(rpm = { t -> if (t in 15_000..35_000) 0 else 800 }), sink, untilMs = 60_000)
        assertEquals(1, sink.starts.size)
        assertEquals(listOf("stopped"), sink.ends.map { it.reason })
        assertTrue(sink.ends.single().tMs >= 60_000)
    }

    @Test fun engineOffEndsTripAfter30s() = runTest {
        val sink = FakeRecordSink()
        record(car(rpm = { t -> if (t < 15_000) 800 else 0 }), sink, untilMs = 120_000, stop = { sink.ends.isNotEmpty() })
        val end = sink.ends.single()
        assertEquals("engine_off", end.reason)
        assertTrue(end.tMs >= 45_000, "ended at ${end.tMs}")
        assertTrue(end.tMs < 50_000, "ended at ${end.tMs}")
    }

    @Test fun afterTripWaitsTwentyMinutes() = runTest {
        val sink = FakeRecordSink()
        val statuses = record(car(rpm = { t -> if (t < 10_000) 800 else 0 }), sink)
        val ended = statuses.last() as RecorderStatus.Ended
        assertEquals("idle_disconnect", ended.reason)
        assertEquals(1, ended.tripsThisConnection)
        val end = sink.ends.single()
        assertEquals("engine_off", end.reason)
        val idle = sink.events.single { it.type == "idle_disconnect" }
        val watchMs = 20 * 60_000L
        assertTrue(idle.tMs >= end.tMs + watchMs, "idle at ${idle.tMs}, end at ${end.tMs}")
        assertTrue(idle.tMs <= end.tMs + watchMs + 2 * RecorderConfig().waitPollMs, "idle at ${idle.tMs}, end at ${end.tMs}")
    }

    @Test fun restartWithinWatchStartsNewTrip() = runTest {
        val sink = FakeRecordSink()
        // Trip 1 until 10 s, off; engine back at 12 min after the first trip ended; second trip runs 60 s then off.
        val restartAt = 12 * 60_000L
        val statuses = record(
            car(rpm = { t -> if (t < 10_000 || t in restartAt..(restartAt + 60_000)) 800 else 0 }),
            sink,
        )
        assertEquals(2, sink.starts.size, "two trips: ${sink.starts}")
        assertTrue(sink.starts[1] >= restartAt)
        assertEquals(2, sink.events.count { it.type == "trip_start" })
        val ended = statuses.last() as RecorderStatus.Ended
        assertEquals("idle_disconnect", ended.reason)
        assertEquals(2, ended.tripsThisConnection)
    }

    @Test fun noTripKeepsThreeMinutes() = runTest {
        val sink = FakeRecordSink()
        val statuses = record(car(rpm = { 0 }), sink)
        val ended = statuses.last() as RecorderStatus.Ended
        assertEquals("idle_disconnect", ended.reason)
        assertEquals(0, ended.tripsThisConnection)
        assertTrue(testScheduler.currentTime >= 180_000)
        assertTrue(testScheduler.currentTime < 190_000)
    }

    @Test fun reconnectedOpenTripWithoutEngineKeepsThreeMinutes() = runTest {
        val sink = FakeRecordSink(open = 0L)
        val statuses = record(car(rpm = { 0 }), sink)
        val ended = statuses.last() as RecorderStatus.Ended
        assertEquals("idle_disconnect", ended.reason)
        assertEquals(0, ended.tripsThisConnection)
        assertEquals("engine_off", sink.ends.single().reason)
        assertTrue(testScheduler.currentTime >= 180_000)
        assertTrue(testScheduler.currentTime < 190_000)
    }

    @Test fun engineNeverStartsDisconnects() = runTest {
        val sink = FakeRecordSink()
        val statuses = record(car(rpm = { 0 }), sink)
        assertEquals(RecorderStatus.Ended("idle_disconnect"), statuses.last())
        assertTrue(testScheduler.currentTime >= 180_000)
        assertTrue(sink.starts.isEmpty() && sink.ends.isEmpty())
        assertTrue(sink.events.any { it.type == "connected" } && sink.events.any { it.type == "idle_disconnect" })
    }

    @Test fun reconnectContinuesOpenTrip() = runTest {
        val sink = FakeRecordSink(open = 0L)
        val car = car()
        val statuses = record(car, sink, untilMs = 10_000)
        assertTrue(sink.starts.isEmpty())
        assertEquals(1, sink.events.count { it.type == "reconnect" })
        assertTrue(sink.events.none { it.type == "trip_start" })
        assertTrue(sink.samples.any { it.key == "rpm" })
        assertTrue("03" !in car.sent().dropWhile { it != "010C0D" }, "no once-per-trip reads on a continued trip")
        assertEquals(0L, statuses.filterIsInstance<RecorderStatus.Recording>().last().startedMs)
    }

    @Test fun recordingStatusCarriesLiveTotals() = runTest {
        val statuses = record(car(), FakeRecordSink(), untilMs = 20_000)
        val live = statuses.filterIsInstance<RecorderStatus.Recording>().last().live
        assertTrue(live != null && live.complete && live.distanceKm!! > 0.0)
    }

    @Test fun liveTotalsContinueAcrossReconnectWithSharedKeeper() = runTest {
        val keeper = LiveTotalsKeeper()
        val sink = FakeRecordSink()
        val first = record(car(), sink, untilMs = 20_000, liveKeeper = keeper)
        val before = first.filterIsInstance<RecorderStatus.Recording>().last().live!!
        // the app keeps the trip open when the link drops
        sink.open = sink.starts.single()
        val second = record(car(), sink, untilMs = testScheduler.currentTime + 20_000, liveKeeper = keeper)
        val after = second.filterIsInstance<RecorderStatus.Recording>().last().live!!
        assertTrue(after.complete)
        assertTrue(after.distanceKm!! >= before.distanceKm!!)
    }

    @Test fun linkLossEndsFlowWithoutTripEnd() = runTest {
        val sink = FakeRecordSink()
        val statuses = record(car(failAtMs = 20_000), sink)
        val ended = statuses.last() as RecorderStatus.Ended
        assertEquals("link_lost", ended.reason)
        assertTrue(ended.stats.any { it.pid == 0x0C && it.answered > 0 })
        assertEquals(1, sink.starts.size)
        assertTrue(sink.ends.isEmpty())
        assertTrue(sink.samples.any { it.key == "rpm" && it.tMs > 15_000 }, "buffered samples handed over")
    }

    @Test fun oneMultiFailureDoesNotPinSingle() = runTest {
        val once = car(override = { cmd, n -> if (cmd == fastChunk && n == 1) "NO DATA" else null })
        val sink1 = FakeRecordSink()
        record(once, sink1, untilMs = 10_000)
        val polls = once.tripPolls().map { it.second }
        assertEquals(fastChunk, polls[0])
        assertEquals(listOf("0104", "010B", "010C", "010D", "010E", "0111"), polls.subList(1, 7))
        assertTrue(polls.drop(7).count { it == fastChunk } >= 5, "$polls")
        assertTrue(sink1.events.none { it.type == "multi_pid_fallback" })

        // Every multi request of 3+ PIDs fails on its first two occurrences: fast chunk, slow chunk, fast chunk.
        // (Discovery's two-PID probe 010C0D still succeeds.)
        val thrice = car(override = { cmd, n -> if (cmd.startsWith("01") && cmd.length > 6 && n <= 2) "NO DATA" else null })
        val sink3 = FakeRecordSink()
        record(thrice, sink3, untilMs = 90_000)
        val fallback = sink3.events.single { it.type == "multi_pid_fallback" }
        val multi = thrice.tripPolls().filter { it.second.length > 4 }
        assertEquals(3, multi.count { it.first <= fallback.tMs })
        val resumed = multi[3].first
        assertTrue(resumed >= fallback.tMs + 60_000, "multi again at $resumed, fallback at ${fallback.tMs}")
        assertTrue(resumed < fallback.tMs + 61_000, "multi again at $resumed, fallback at ${fallback.tMs}")
        assertTrue(thrice.tripPolls().count { it.second == "010C" && it.first in fallback.tMs..resumed } > 20)
    }

    /** Every Mode 01 poll goes unanswered from [fromMs] on, like a car whose ECU dropped off the bus at key-off. */
    private fun TestScope.silentFrom(fromMs: Long): (String, Int) -> String? =
        { cmd, _ -> if (cmd.startsWith("01") && cmd.length >= 4 && testScheduler.currentTime >= fromMs) "NO DATA" else null }

    @Test fun silenceRightAfterRunningRpmIsEngineOff() = runTest {
        val sink = FakeRecordSink()
        record(car(override = silentFrom(20_000)), sink, untilMs = 120_000, stop = { sink.ends.isNotEmpty() })
        assertEquals("engine_off", sink.ends.single().reason)
        assertTrue(sink.events.none { it.type == "multi_pid_fallback" }, "${sink.events}")
    }

    @Test fun silenceWithoutRecentRpmIsNoResponse() = runTest {
        val sink = FakeRecordSink()
        // RPM stops answering at 10 s while the other PIDs still do; everything goes silent at 17 s, 7 s later.
        val silent = silentFrom(17_000)
        val car = car(rpm = { t -> if (t < 10_000) 800 else null }, override = silent)
        record(car, sink, config = RecorderConfig(noResponseEndMs = 10_000), untilMs = 120_000, stop = { sink.ends.isNotEmpty() })
        assertEquals("no_response", sink.ends.single().reason)
    }

    @Test fun multiFailureWithLiveEcuStillFallsBack() = runTest {
        val car = car(override = { cmd, n -> if (cmd.startsWith("01") && cmd.length > 6 && n <= 2) "NO DATA" else null })
        val sink = FakeRecordSink()
        record(car, sink, untilMs = 20_000)
        assertEquals(1, sink.events.count { it.type == "multi_pid_fallback" })
    }

    @Test fun unloggedDrivingEvent() = runTest {
        val sink = FakeRecordSink()
        record(car(), sink, previousKm = 100.0, untilMs = 20_000)
        val e = sink.events.single { it.type == "unlogged_driving" }
        assertTrue("12" in e.detail, e.detail)

        val none = FakeRecordSink()
        record(car(), none, previousKm = 111.5, untilMs = testScheduler.currentTime + 20_000)
        assertTrue(none.samples.any { it.key == "distance_since_clear" && it.value == 112.0 })
        assertTrue(none.events.none { it.type == "unlogged_driving" })

        // Under 2 km is within the PID's 1 km resolution plus up to 15 s of staleness: no event.
        val close = FakeRecordSink()
        record(car(), close, previousKm = 110.5, untilMs = testScheduler.currentTime + 20_000)
        assertTrue(close.events.none { it.type == "unlogged_driving" })
    }

    @Test fun twoTripsOnOneConnectionCompareAgainstTheLatestReading() = runTest {
        val sink = FakeRecordSink()
        // Engine on, off long enough to end the trip (30 s), then on again: two trips without reconnecting.
        record(car(rpm = { t -> if (t < 40_000 || t >= 100_000) 800 else 0 }), sink, previousKm = 100.0, untilMs = 130_000)
        assertEquals(2, sink.starts.size, "two trips: ${sink.starts}")
        val unlogged = sink.events.filter { it.type == "unlogged_driving" }
        assertEquals(1, unlogged.size, "only the first trip: $unlogged")
        assertTrue(unlogged.single().tMs < sink.starts[1])
    }

    @Test fun dtcRecords() = runTest {
        val sink = FakeRecordSink()
        record(car(dtc03 = "43020301C100", dtc07 = "4700"), sink, untilMs = 10_000)
        val stored = sink.once.filter { it.kind == "dtc_stored" }.map { it.code }
        assertEquals(listOf("P0301", "U0100"), stored)
        assertEquals(listOf("none"), sink.once.filter { it.kind == "dtc_pending" }.map { it.code })
        val readiness = sink.once.filter { it.kind == "readiness" }.associate { it.code to it.value }
        assertEquals(mapOf("mil" to "0", "dtc_count" to "0", "raw" to "00076500"), readiness)
        assertTrue(sink.once.any { it.kind == "mode06" && it.code == "01" })
        assertTrue(sink.once.any { it.kind == "mode09" && it.value == "1HGGK5H40KM000001" })
    }

    @Test fun undecodableDtcReplyKeepsPhase() = runTest {
        val sink = FakeRecordSink()
        record(car(dtc03 = "43020301"), sink, untilMs = 10_000) // count 2, one code present
        val raw = sink.once.filter { it.kind == "dtc_stored" }
        assertTrue(raw.isNotEmpty())
        assertEquals("raw:trip_start", raw.first().code)
        assertEquals("43020301", raw.first().value)
    }

    @Test fun misalignedReplyStoredRaw() = runTest {
        val sink = FakeRecordSink()
        record(car(override = { cmd, _ -> if (cmd == fastChunk) "4104400B210C0C800D" else null }), sink, untilMs = 60_000)
        val raw = sink.samples.filter { it.key == "mode01_raw" }
        assertTrue(raw.isNotEmpty())
        assertTrue(raw.all { it.value == null && it.raw == "4104400B210C0C800D" && it.source == "18DAF10E" })
        // The chunk counts as failed: its PIDs are retried singly, so RPM keeps arriving and the trip does not end.
        assertTrue(sink.samples.any { it.key == "rpm" && it.value == 800.0 && it.tMs > 45_000 })
        assertEquals(listOf("stopped"), sink.ends.map { it.reason })
        assertEquals(1, sink.starts.size)
        assertTrue(sink.events.any { it.type == "multi_pid_fallback" })
    }

    @Test fun splitWithUnrequestedOrRepeatedPidStoredRaw() = runTest {
        // Splits cleanly with the learned lengths, but 0x31 was not requested (4095 km is not the car's value).
        val extra = "4104400B210C0C800D200E90310FFF"
        val sink = FakeRecordSink()
        record(car(override = { cmd, _ -> if (cmd == fastChunk) extra else null }), sink, untilMs = 10_000)
        assertTrue(sink.samples.any { it.key == "mode01_raw" && it.raw == extra && it.value == null })
        assertTrue(sink.samples.none { it.key == "distance_since_clear" && it.value == 4095.0 })
        assertTrue(sink.samples.any { it.key == "distance_since_clear" && it.value == 112.0 })

        // 0x0C twice: the second value (2000 rpm) must not overwrite the first silently.
        val repeated = "4104400B210C0C800C1F400D200E90"
        val sink2 = FakeRecordSink()
        record(car(override = { cmd, _ -> if (cmd == fastChunk) repeated else null }), sink2, untilMs = testScheduler.currentTime + 10_000)
        assertTrue(sink2.samples.any { it.key == "mode01_raw" && it.raw == repeated })
        assertTrue(sink2.samples.none { it.key == "rpm" && it.value == 2000.0 })
        assertTrue(sink2.samples.any { it.key == "rpm" && it.value == 800.0 })
    }

    @Test fun pollStatsReported() = runTest {
        val sink = FakeRecordSink()
        record(car(rpm = { t -> if (t < 15_000) 800 else 0 }), sink, untilMs = 120_000, stop = { sink.ends.isNotEmpty() })
        val stat = sink.ends.single().stats.single { it.pid == 0x0C }
        assertEquals("18DAF10E", stat.source)
        assertTrue(stat.requests > 50, "$stat")
        assertEquals(stat.requests, stat.answered)
    }

    /** RPM requests sent while waiting for the engine, before the first trip start (the first 010C is length learning). */
    private fun FakeCar.waitRpmChecks(beforeMs: Long): List<Long> =
        log.filter { it.second == "010C" && it.first < beforeMs }.map { it.first }.drop(1)

    @Test fun crankWatchCatchesTheVoltageDip() = runTest {
        val sink = FakeRecordSink()
        // Battery rests at 12.6 V, dips to 9.8 V while the starter turns (29-30 s), the engine runs from 30 s.
        val car = car(
            rpm = { t -> if (t < 30_000) 0 else 800 },
            volts = { t -> if (t < 29_000) 12.6 else if (t < 30_000) 9.8 else 14.1 },
        )
        record(car, sink, untilMs = 40_000)
        val start = sink.starts.single()
        assertTrue(start in 30_000..31_200, "started at $start")
        val event = sink.events.single { it.type == "crank_voltage" }
        assertEquals("rest 12.6 V, min 9.8 V", event.detail)
        assertTrue(sink.events.indexOf(event) > sink.events.indexOfFirst { it.type == "trip_start" })

        val crank = sink.samples.filter { it.key == "crank_voltage" }
        assertTrue(crank.size >= 50, "back-to-back reads: ${crank.size}")
        assertTrue(crank.all { it.source == "ADAPTER" && it.raw == null && it.tMs <= start && it.tMs >= start - 5_000 - 200 }, "$crank")
        assertEquals(crank.sortedBy { it.tMs }, crank)
        assertEquals(9.8, crank.minOf { it.value!! })
        assertTrue(crank.any { it.value == 12.6 } && crank.any { it.value == 9.8 })
        val rest = sink.samples.single { it.key == "rest_voltage" }
        assertEquals(12.6, rest.value)
        assertEquals("ADAPTER", rest.source)
        assertTrue(rest.tMs < start - 3_000)
        // Written into the trip: the batch arrives after the trip started.
        val batch = sink.batches.indexOfFirst { b -> b.any { it.key == "crank_voltage" } }
        assertTrue(batch >= sink.batchesBeforeStart.single(), "batch $batch, start after ${sink.batchesBeforeStart}")

        // The 15 s adapter_voltage sample is unchanged: the burst reads are not adapter_voltage samples.
        val adapter = sink.samples.filter { it.key == "adapter_voltage" && it.tMs < start }.map { it.tMs }
        assertTrue(adapter.isNotEmpty())
        assertTrue(adapter.zipWithNext().all { (a, b) -> b - a >= 15_000 }, "$adapter")
        // RPM is checked about once a second.
        val checks = car.waitRpmChecks(start)
        assertTrue(checks.zipWithNext().all { (a, b) -> b - a in 1_000..1_300 }, "$checks")
        // Burst traffic stays out of the transcript (gated like polling).
        assertTrue(car.log.count { it.second == "ATRV" && it.first < start } > 100)
    }

    @Test fun crankWatchEngineAlreadyRunning() = runTest {
        val sink = FakeRecordSink()
        record(car(), sink, untilMs = 10_000)
        assertEquals(1, sink.starts.size)
        assertEquals(listOf("not seen: engine already running"), sink.events.filter { it.type == "crank_voltage" }.map { it.detail })
        assertTrue(sink.samples.none { it.key == "crank_voltage" || it.key == "rest_voltage" })
    }

    @Test fun crankWatchOffKeepsTheOldWait() = runTest {
        val sink = FakeRecordSink()
        val car = car(rpm = { t -> if (t < 20_000) 0 else 800 }, volts = { t -> if (t < 19_000) 12.6 else 9.8 })
        record(car, sink, untilMs = 30_000, config = RecorderConfig(crankWatch = false))
        val start = sink.starts.single()
        assertTrue(sink.events.none { it.type == "crank_voltage" })
        assertTrue(sink.samples.none { it.key == "crank_voltage" || it.key == "rest_voltage" })
        val checks = car.waitRpmChecks(start)
        assertTrue(checks.size >= 3 && checks.zipWithNext().all { (a, b) -> b - a >= 2_000 }, "$checks")
        val atrv = car.log.filter { it.second == "ATRV" && it.first in checks.first() - 300 until start }.map { it.first }
        assertTrue(atrv.zipWithNext().all { (a, b) -> b - a >= 15_000 }, "$atrv")
    }

    @Test fun crankWatchStillEndsTheWaitAtTheIdleLimit() = runTest {
        val sink = FakeRecordSink()
        val car = car(rpm = { 0 })
        val statuses = record(car, sink)
        assertEquals(RecorderStatus.Ended("idle_disconnect"), statuses.last())
        assertTrue(testScheduler.currentTime >= 180_000)
        val idle = sink.events.single { it.type == "idle_disconnect" }
        val connected = sink.events.single { it.type == "connected" }
        assertTrue(idle.tMs - connected.tMs in 180_000..180_300, "idle at ${idle.tMs}, connected at ${connected.tMs}")
        assertTrue(sink.starts.isEmpty())
        assertTrue(sink.events.none { it.type == "crank_voltage" })
        assertTrue(sink.samples.none { it.key == "crank_voltage" || it.key == "rest_voltage" })
        // Only the 15 s adapter_voltage samples are handed over while waiting.
        val adapter = sink.samples.filter { it.key == "adapter_voltage" }
        assertTrue(adapter.size in 11..14, "${adapter.size}")
    }

    /** RPM replies by occurrence of the single `010C` request (1 = length learning, 2 = the wait's first check). */
    private fun rpmByCheck(reply: (Int) -> String?): (String, Int) -> String? = { cmd, n -> if (cmd == "010C") reply(n) else null }

    @Test fun crankWatchFirstCheckUnansweredThenRunningIsTooShort() = runTest {
        val sink = FakeRecordSink()
        // Reconnect with the engine running: the first check gets no answer, the next one (1 s later) sees 800 rpm.
        val car = car(override = rpmByCheck { n -> if (n == 2) "NO DATA" else null }, volts = { 14.1 })
        record(car, sink, untilMs = 15_000)
        assertEquals(1, sink.starts.size)
        assertEquals(listOf("not seen: watch too short"), sink.events.filter { it.type == "crank_voltage" }.map { it.detail })
        assertTrue(sink.samples.none { it.key == "crank_voltage" || it.key == "rest_voltage" })
    }

    @Test fun crankWatchGenuineCrankTwoSecondsInIsTooShort() = runTest {
        val sink = FakeRecordSink()
        // Engine off at the first two checks, running at the third (about 2 s after the wait started).
        val car = car(override = rpmByCheck { n -> if (n == 2 || n == 3) "410C0000" else null }, volts = { 12.6 })
        record(car, sink, untilMs = 15_000)
        assertEquals(1, sink.starts.size)
        assertEquals(listOf("not seen: watch too short"), sink.events.filter { it.type == "crank_voltage" }.map { it.detail })
        assertTrue(sink.samples.none { it.key == "crank_voltage" || it.key == "rest_voltage" })
    }

    @Test fun crankWatchHandsOverToThePlainWaitWhenAtrvTimesOut() = runTest {
        val sink = FakeRecordSink()
        // The adapter stops answering ATRV once the wait runs; the engine starts at 40 s.
        val car = car(rpm = { t -> if (t < 40_000) 0 else 800 }, volts = { t -> if (t < 8_000) 12.6 else null })
        record(car, sink, untilMs = 45_000)
        val start = sink.starts.single()
        assertTrue(start < 43_000, "start seen late: $start")
        assertEquals(listOf("not seen: adapter missed a voltage read"), sink.events.filter { it.type == "crank_voltage" }.map { it.detail })
        // After the missed read: the plain wait's RPM spacing, and no more back-to-back ATRV.
        val checks = car.waitRpmChecks(start).filter { it > 12_000 }
        assertTrue(checks.size >= 5 && checks.zipWithNext().all { (a, b) -> b - a >= 2_000 }, "$checks")
        val atrv = car.log.filter { it.second == "ATRV" && it.first in 12_000 until start }.map { it.first }
        assertTrue(atrv.size <= 3, "$atrv")
    }

    @Test fun crankWatchStopsAfterItsMaximumTime() = runTest {
        val sink = FakeRecordSink()
        val car = car(rpm = { t -> if (t < 60_000) 0 else 800 })
        record(car, sink, untilMs = 70_000, config = RecorderConfig(crankWatchMaxMs = 30_000))
        val start = sink.starts.single()
        val checks = car.waitRpmChecks(start)
        val waitStart = checks.first()
        val burst = checks.filter { it < waitStart + 29_000 }
        val plain = checks.filter { it > waitStart + 31_000 }
        assertTrue(burst.zipWithNext().all { (a, b) -> b - a in 1_000..1_300 }, "$burst")
        assertTrue(plain.size >= 5 && plain.zipWithNext().all { (a, b) -> b - a >= 2_000 }, "$plain")
        // No back-to-back ATRV once the watch ended: only the 15 s adapter_voltage reads.
        val atrv = car.log.filter { it.second == "ATRV" && it.first in (waitStart + 31_000) until start }.map { it.first }
        assertTrue(atrv.size <= 2, "$atrv")
        assertEquals(listOf("not seen: watch ended after 30 s"), sink.events.filter { it.type == "crank_voltage" }.map { it.detail })
        assertTrue(sink.samples.none { it.key == "crank_voltage" || it.key == "rest_voltage" })
    }
}
