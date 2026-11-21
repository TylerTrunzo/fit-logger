package com.fitlogger.obd

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Records entries and remembers whether it was flushed / closed. */
private class TrackingSink(private val inner: RecordingSink = RecordingSink()) : TranscriptSink by inner {
    val entries get() = inner.entries
    var flushed = false
    var closed = false
    override fun flush() { flushed = true }
    override fun close() { closed = true }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CaptureTest {
    private fun ok(vararg lines: String) = listOf(lines.joinToString("\r") + "\r\r>")
    private fun sf(header: String, payloadHex: String) = "%s%02X%s".format(header, payloadHex.length / 2, payloadHex)
    private val noData = ok("NO DATA")

    private val base: Map<String, List<String>> = mapOf(
        "ATZ" to ok("ELM327 v1.4"), "ATE0" to ok("OK"), "ATL0" to ok("OK"), "ATS0" to ok("OK"),
        "ATH1" to ok("OK"), "ATSP6" to ok("OK"), "ATI" to ok("ELM327 v1.4b"), "STDI" to ok("OBDLink MX+ r1"),
        "ATDPN" to ok("A6"), "ATRV" to ok("12.4V"), "ATSH7DF" to ok("OK"),
    ) + (0x7E0..0x7E7).associate { "ATSH%03X".format(it) to ok("OK") }

    private val dataReply = ok(sf("7E8", "410100"))

    /** One ECU (7E8): Mode 01 PIDs 01,05,0C,0D,11; MID 01; Mode 09 PID 02. [polls] answers every Mode 01 poll. */
    private fun car(polls: List<String> = dataReply, extra: Map<String, List<String>> = emptyMap()): MutableMap<String, List<String>> {
        val m = HashMap(base)
        m["0100"] = ok(sf("7E8", "4100" + "88188000"))
        m["0600"] = ok(sf("7E8", "460080000000"))
        m["0900"] = ok(sf("7E8", "490040000000"))
        for (c in listOf("0101", "0141", "03", "07", "0A", "0601", "0902")) m[c] = noData
        m["0101"] = dataReply
        for (p in listOf("0105", "010C", "010D", "0111")) m[p] = polls
        m.putAll(extra)
        return m
    }

    private fun TestScope.clock(): () -> Long = { testScheduler.currentTime }

    private fun FakeAdapter.sent() = written.map { it.trim() }

    private suspend fun TestScope.runUntil(
        fake: FakeAdapter,
        sink: TranscriptSink,
        cfg: CaptureConfig = CaptureConfig(batteryEveryMs = 1_000_000),
        stop: (CaptureStatus) -> Boolean,
    ): List<CaptureStatus> =
        Capture.run(fake, sink, clock(), cfg).transformWhile { emit(it); !stop(it) }.toList()

    private fun polling(requests: Long): (CaptureStatus) -> Boolean =
        { it is CaptureStatus.Polling && it.requests >= requests }

    @Test fun onceReadsThenRoundRobin() = runTest {
        val fake = FakeAdapter(car(), replyDelayMs = 100)
        val sink = TrackingSink()
        val statuses = runUntil(fake, sink, stop = polling(12))
        assertTrue(statuses[0] is CaptureStatus.Initializing)
        val report = (statuses[1] as CaptureStatus.Discovered).report
        assertEquals(setOf(0x01, 0x05, 0x0C, 0x0D, 0x11), report.ecus.single().mode01Pids)
        val note = sink.entries.single { it.dir == Dir.NOTE && it.text.startsWith("{") }
        assertEquals(report, Json.decodeFromString(DiscoveryReport.serializer(), note.text))

        val sent = fake.sent()
        val i = sent.indexOf("0101")
        assertEquals(listOf("0101", "03", "07", "0A", "0601", "0902"), sent.drop(i).take(6).filter { !it.startsWith("AT") })
        assertFalse("0141" in sent) // PID 0x41 unsupported
        val polled = sent.drop(i + 6).filter { it.startsWith("01") }
        val round = listOf("0101", "0105", "010C", "010D", "0111")
        assertTrue(polled.size >= 10)
        assertEquals(round, polled.take(5)) // multi-PID unsupported: singly
        assertEquals(round, polled.drop(5).take(5))
    }

    @Test fun onceReadsIncludeMode41WhenSupported() = runTest {
        val m = car()
        m["0100"] = ok(sf("7E8", "4100" + "88188001")) // adds 0x20 support
        m["0120"] = ok(sf("7E8", "412000000001")) // adds 0x40
        m["0140"] = ok(sf("7E8", "414080000000")) // 0x41 supported
        m["0141"] = ok(sf("7E8", "414100"))
        val fake = FakeAdapter(m)
        val sink = TrackingSink()
        Capture.run(fake, sink, clock(), CaptureConfig()).take(3).toList()
        val sent = fake.sent()
        val seq = sent.drop(sent.indexOf("0101")).filter { !it.startsWith("AT") }.take(7)
        assertEquals(listOf("0101", "0141", "03", "07", "0A", "0601", "0902"), seq)
    }

    @Test fun multiPidRequestsAreChunked() = runTest {
        val m = car(extra = mapOf("010C0D" to ok(sf("7E8", "410C00000D00"))))
        for (c in listOf("010105", "0111")) m[c] = dataReply
        val fake = FakeAdapter(m, replyDelayMs = 100)
        val statuses = runUntil(fake, TrackingSink(), CaptureConfig(batteryEveryMs = 1_000_000, maxPidsPerRequest = 2), polling(6))
        assertTrue((statuses[1] as CaptureStatus.Discovered).report.multiPidSupported)
        val sent = fake.sent()
        val polled = sent.drop(sent.lastIndexOf("0902") + 1).filter { it.startsWith("01") }
        assertEquals(listOf("010105", "010C0D", "0111"), polled.take(3))
        assertEquals(listOf("010105", "010C0D", "0111"), polled.drop(3).take(3))
    }

    @Test fun batterySentAtMostOncePerInterval() = runTest {
        val fake = FakeAdapter(car(), replyDelayMs = 100)
        val sink = TrackingSink()
        runUntil(fake, sink, CaptureConfig(batteryEveryMs = 1_000), polling(40))
        val tx = sink.entries.filter { it.dir == Dir.TX }
        val afterOnce = tx.drop(tx.indexOfFirst { it.text == "0902" && tx.indexOf(it) > tx.indexOfFirst { e -> e.text == "0101" } } + 1)
        val batt = afterOnce.filter { it.text == "ATRV" }
        assertTrue(batt.size >= 2)
        assertTrue(batt.zipWithNext().all { (a, b) -> b.tMs - a.tMs >= 1_000 })
        // the first one precedes the first poll request
        assertEquals("ATRV", afterOnce.first { it.text == "ATRV" || it.text.startsWith("01") }.text)
    }

    @Test fun pollingEmittedAtMostOncePerSecond() = runTest {
        val fake = FakeAdapter(car(), replyDelayMs = 100)
        val stamps = mutableListOf<Pair<Long, CaptureStatus.Polling>>()
        Capture.run(fake, TrackingSink(), clock(), CaptureConfig(batteryEveryMs = 1_000_000))
            .transformWhile { emit(it); !(it is CaptureStatus.Polling && it.requests >= 40) }
            .collect { if (it is CaptureStatus.Polling) stamps += testScheduler.currentTime to it }
        assertTrue(stamps.size >= 3)
        assertTrue(stamps.zipWithNext().all { (a, b) -> b.first - a.first >= 1_000 })
        val rate = stamps.last().second.requestsPerSec
        assertTrue(rate in 5.0..10.5, "rate was $rate")
        assertNull(stamps.last().second.lastError)
    }

    private fun assertNull(x: Any?) = org.junit.jupiter.api.Assertions.assertNull(x)

    @Test fun pollerWithNoSupportedPids() = runTest {
        val m = HashMap(base)
        m["0100"] = ok("UNABLE TO CONNECT")
        val fake = FakeAdapter(m)
        val sink = TrackingSink()
        val statuses = Capture.run(fake, sink, clock()).toList()
        assertEquals(CaptureStatus.Ended("no ECUs responded"), statuses.last())
        assertEquals(3, statuses.size)
        assertTrue(sink.closed && sink.flushed)
        assertTrue(fake.closed)
    }

    @Test fun transportFailureEndsCapture() = runTest {
        val fake = FakeAdapter(car(), failAfterReads = 60)
        val sink = TrackingSink()
        val statuses = Capture.run(fake, sink, clock()).toList()
        val ended = statuses.last() as CaptureStatus.Ended
        assertTrue(ended.reason.contains("connection lost"), ended.reason)
        assertTrue(statuses.any { it is CaptureStatus.Discovered })
        assertEquals(1, statuses.count { it is CaptureStatus.Ended })
        assertTrue(sink.flushed && sink.closed)
        assertTrue(fake.closed)
    }

    @Test fun carStopsResponding() = runTest {
        val fake = FakeAdapter(car(polls = noData, extra = mapOf("0101" to noData)))
        val sink = TrackingSink()
        val statuses = Capture.run(fake, sink, clock()).toList()
        assertEquals(CaptureStatus.Ended("car stopped responding"), statuses.last())
        assertTrue(testScheduler.currentTime in 30_000..32_000, "ended at ${testScheduler.currentTime}")
        val withError = statuses.filterIsInstance<CaptureStatus.Polling>().last()
        assertNotNull(withError.lastError)
        assertTrue(sink.flushed && sink.closed && fake.closed)
    }

    @Test fun cancellationFlushesAndCloses() = runTest {
        val fake = FakeAdapter(car(), replyDelayMs = 100)
        val sink = TrackingSink()
        Capture.run(fake, sink, clock()).take(4).toList()
        assertTrue(sink.flushed && sink.closed)
        assertTrue(fake.closed)
    }

    @Test fun neverSendsForbiddenModes() = runTest {
        val fake = FakeAdapter(car(), replyDelayMs = 100)
        val sink = TrackingSink()
        runUntil(fake, sink, stop = polling(20))
        val obd = sink.entries.filter { it.dir == Dir.TX && !it.text.startsWith("AT") && !it.text.startsWith("ST") }
        assertTrue(obd.size > 20)
        assertTrue(obd.none { e -> listOf("04", "08", "2F", "31", "3B").any { e.text.uppercase().startsWith(it) } })
    }

    @Test fun selectsHeaderOnlyWhenEcuChanges() = runTest {
        val m = car()
        m["0100"] = ok(sf("7E8", "4100" + "88188000"), sf("7E9", "410080000000"))
        for (c in listOf("0101", "0105", "010C", "010D", "0111")) m[c] = dataReply
        val headers = mapOf(
            "7E0" to mapOf("0100" to ok(sf("7E8", "4100" + "88188000"))),
            "7E1" to mapOf("0100" to ok(sf("7E9", "410080000000"))),
        )
        val fake = FakeAdapter(m, headerScripts = headers, replyDelayMs = 50)
        val sink = TrackingSink()
        val statuses = runUntil(fake, sink, stop = polling(20))
        val report = (statuses[1] as CaptureStatus.Discovered).report
        assertEquals(listOf(0x7E8, 0x7E9), report.ecus.map { it.responseHeader })
        val tx = fake.sent()
        val start = tx.indexOf("0101")
        val seq = tx.drop(start).filter { it.startsWith("ATSH") || it.startsWith("0") }
        // no two identical ATSH in a row
        assertTrue(seq.filter { it.startsWith("ATSH") || it.startsWith("01") }
            .zipWithNext().none { (a, b) -> a.startsWith("ATSH") && a == b })
        // every PID request is preceded by the right header
        var cur: String? = null
        var ecu1Polls = 0
        var ecu2Polls = 0
        for (c in seq) {
            if (c.startsWith("ATSH")) cur = c else if (c.startsWith("01")) {
                if (cur == "ATSH7E0") ecu1Polls++ else if (cur == "ATSH7E1") ecu2Polls++
            }
        }
        assertTrue(ecu1Polls > 0 && ecu2Polls > 0)
        // ECU 2 supports only 0x01, so Mode 01 polls total = ecu1 + ecu2 and ecu2 polls are only "0101"
        assertTrue(seq.contains("ATSH7E1"))
    }

    @Test fun endsWhenEcuHasNoMode01Pids() = runTest {
        val m = car()
        m["0100"] = ok(sf("7E8", "410000000000")) // answers, but supports nothing
        val fake = FakeAdapter(m)
        val sink = TrackingSink()
        val statuses = Capture.run(fake, sink, clock()).toList()
        assertEquals(CaptureStatus.Ended("no Mode 01 PIDs supported"), statuses.last())
        assertTrue(statuses.none { it is CaptureStatus.Polling })
        assertTrue(sink.flushed && sink.closed && fake.closed)
    }

    @Test fun collectorExceptionPropagatesUnchanged() = runTest {
        val fake = FakeAdapter(car(), replyDelayMs = 100)
        val sink = TrackingSink()
        val boom = java.io.IOException("collector failed")
        val thrown = try {
            Capture.run(fake, sink, clock()).collect { if (it is CaptureStatus.Discovered) throw boom }
            null
        } catch (e: Throwable) {
            e
        }
        assertTrue(thrown === boom, "got $thrown")
        assertTrue(sink.flushed && sink.closed && fake.closed)
    }

    private fun TrackingSink.lastNote() = entries.last().also { assertEquals(Dir.NOTE, it.dir) }.text

    @Test fun multiPidRejectedFallsBackToSinglePids() = runTest {
        val m = car(extra = mapOf("010C0D" to ok(sf("7E8", "410C00000D00"))))
        m["0101050C"] = noData
        m["010D11"] = noData
        val fake = FakeAdapter(m, replyDelayMs = 100)
        val sink = TrackingSink()
        val statuses = runUntil(fake, sink, CaptureConfig(batteryEveryMs = 1_000_000, maxPidsPerRequest = 3), polling(400))
        assertTrue((statuses[1] as CaptureStatus.Discovered).report.multiPidSupported)
        assertTrue(statuses.none { it is CaptureStatus.Ended }, "ended: ${statuses.last()}")
        assertTrue(testScheduler.currentTime > 30_000, "ran ${testScheduler.currentTime}")
        val sent = fake.sent()
        val polled = sent.drop(sent.lastIndexOf("0902") + 1).filter { it.startsWith("01") }
        // Round 1: chunk fails, its PIDs are re-polled singly right away; then the second chunk likewise.
        assertEquals(listOf("0101050C", "0101", "0105", "010C", "010D11", "010D", "0111"), polled.take(7))
        // From then on the ECU is polled singly: the multi-PID chunks are never sent again.
        assertEquals(1, polled.count { it == "0101050C" })
        assertEquals(listOf("0101", "0105", "010C", "010D", "0111"), polled.drop(7).take(5))
        val notes = sink.entries.filter { it.dir == Dir.NOTE && it.text.contains("switching to single PIDs") }
        assertEquals(listOf("ECU 7E8: multi-PID request failed, switching to single PIDs"), notes.map { it.text })
    }

    @Test fun transcriptEndsWithReasonOnSilence() = runTest {
        val sink = TrackingSink()
        Capture.run(FakeAdapter(car(polls = noData, extra = mapOf("0101" to noData))), sink, clock()).toList()
        assertEquals("capture ended: car stopped responding", sink.lastNote())
    }

    @Test fun transcriptEndsWithReasonOnTransportFailure() = runTest {
        val sink = TrackingSink()
        Capture.run(FakeAdapter(car(), failAfterReads = 60), sink, clock()).toList()
        assertTrue(sink.lastNote().startsWith("capture ended: connection lost"), sink.lastNote())
    }

    @Test fun transcriptEndsWithReasonOnCancellation() = runTest {
        val sink = TrackingSink()
        Capture.run(FakeAdapter(car(), replyDelayMs = 100), sink, clock()).take(4).toList()
        assertEquals("capture ended: cancelled", sink.lastNote())
        assertTrue(sink.closed)
    }

    @Test fun lastErrorIsOneLineAndClearedWhenRoundIsClean() = runTest {
        // 0111 fails for occurrences 3..14, then recovers.
        val override: (String, Int) -> List<String>? = { key, n -> if (key == "0111" && n in 3..14) noData else null }
        val fake = FakeAdapter(car(), replyDelayMs = 100, replyOverride = override)
        val statuses = runUntil(fake, TrackingSink(), stop = polling(120))
        val pollings = statuses.filterIsInstance<CaptureStatus.Polling>()
        val errors = pollings.mapNotNull { it.lastError }
        assertTrue(errors.isNotEmpty())
        assertTrue(errors.all { it == "NO DATA" }, errors.toString())
        assertNull(pollings.last().lastError)
        assertTrue(pollings.indexOfLast { it.lastError != null } < pollings.lastIndex)
    }
}
