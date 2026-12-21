package com.fitlogger.obd

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@OptIn(ExperimentalCoroutinesApi::class)
class ElmSessionTest {
    @Test fun fragmentedResponse() = runTest {
        val fake = FakeAdapter(mapOf("010C" to listOf("7E8044", "10C1AF8\r", "\u0000\r>")))
        val r = ElmSession(fake, NullSink, { 0L }).command("010C")
        assertEquals(listOf("7E804410C1AF8"), (r as ElmResponse.Lines).lines)
    }

    private suspend fun reply(cmd: String, body: String): ElmResponse {
        val fake = FakeAdapter(mapOf(cmd to listOf(body + "\r\r>")))
        return ElmSession(fake, NullSink, { 0L }).command(cmd)
    }

    @Test fun classifiesNonDataReplies() = runTest {
        val searching = reply("010C", "SEARCHING...\r7E803410D00")
        assertEquals(listOf("7E803410D00"), (searching as ElmResponse.Lines).lines)
        assertTrue(reply("010C", "NO DATA") is ElmResponse.NoData)
        fun kind(r: ElmResponse) = (r as ElmResponse.AdapterError).kind
        assertEquals(ErrorKind.UNABLE_TO_CONNECT, kind(reply("010C", "UNABLE TO CONNECT")))
        assertEquals(ErrorKind.CAN_ERROR, kind(reply("010C", "CAN ERROR")))
        assertEquals(ErrorKind.BUS_INIT, kind(reply("010C", "BUS INIT: ...ERROR")))
        assertEquals(ErrorKind.BUS_ERROR, kind(reply("010C", "BUS ERROR")))
        assertEquals(ErrorKind.BUFFER_FULL, kind(reply("010C", "BUFFER FULL")))
        assertEquals(ErrorKind.STOPPED, kind(reply("010C", "STOPPED")))
        assertEquals(ErrorKind.OTHER, kind(reply("010C", "<DATA ERROR")))
        // unmapped command: FakeAdapter default reply is "?" (ATFOO is no longer sendable, the guard refuses it)
        val unknown = ElmSession(FakeAdapter(emptyMap()), NullSink, { 0L }).command("ATPPS")
        assertEquals(ErrorKind.UNKNOWN_COMMAND, kind(unknown))
        // echo on: echoed command line dropped
        val echo = ElmSession(
            FakeAdapter(mapOf("ATZ" to listOf("ATZ\r\rELM327 v1.4b\r\r>"))), NullSink, { 0L },
        ).command("ATZ")
        assertEquals(listOf("ELM327 v1.4b"), (echo as ElmResponse.Lines).lines)
    }

    @Test fun timeoutReturnsPartial() = runTest {
        val fake = FakeAdapter(mapOf("010C" to listOf("7E80")))
        val r = ElmSession(fake, NullSink, { 0L }).command("010C", timeoutMs = 500)
        assertEquals(ElmResponse.Timeout("7E80"), r)
        assertEquals(500L, testScheduler.currentTime)
    }

    @Test fun forbiddenModesRejected() = runTest {
        val fake = FakeAdapter(emptyMap())
        val session = ElmSession(fake, NullSink, { 0L })
        listOf("04", "08 01", "2F0101", "3101", "3B01", "", "0100\r04", "ATZ\n04", "0100\u000004").forEach {
            assertThrows<ForbiddenCommandException> { runBlocking { session.command(it) } }
        }
        assertEquals(emptyList<String>(), fake.written)
        // allowed ones pass the guard
        listOf("0100", "03", "0600", "07", "0902", "0A", "atz", "STDI", "01 0C").forEach {
            session.command(it)
        }
        assertEquals(9, fake.written.size)
    }

    @Test fun everyByteTranscribedBeforeParse() = runTest {
        val fake = FakeAdapter(mapOf("010C" to listOf("7E8044", "10C1AF8\r\r>")))
        val sink = RecordingSink()
        ElmSession(fake, sink, { 5L }).command("010C")
        assertEquals(listOf(Dir.TX, Dir.RX, Dir.RX), sink.entries.map { it.dir })
        assertEquals("010C", sink.entries[0].text)
        assertEquals("7E8044" + "10C1AF8\r\r>", sink.entries.drop(1).joinToString("") { it.text })
    }

    @Test fun lateReplyAfterTimeoutIsDiscarded() = runTest {
        val fake = FakeAdapter(mapOf("010C" to listOf("7E80"), "010D" to listOf("7E803410D3C\r\r>")))
        val sink = RecordingSink()
        val session = ElmSession(fake, sink, { testScheduler.currentTime })
        assertTrue(session.command("010C", timeoutMs = 500) is ElmResponse.Timeout)
        fake.inject("44\r\r>") // the late remainder of the first reply
        val r = session.command("010D")
        assertEquals(listOf("7E803410D3C"), (r as ElmResponse.Lines).lines)
        val texts = sink.entries.map { it.dir to it.text }
        val noteIdx = texts.indexOf(Dir.NOTE to "late reply discarded")
        assertTrue(noteIdx > 0)
        assertEquals(Dir.RX to "44\r\r>", texts[noteIdx - 1])
        assertEquals(Dir.TX to "010D", texts[noteIdx + 1])
    }

    @Test fun noLateReplyCostsAtMostWindow() = runTest {
        val fake = FakeAdapter(mapOf("010C" to listOf("7E80"), "010D" to listOf("7E803410D3C\r\r>")))
        val session = ElmSession(fake, NullSink, { 0L })
        session.command("010C", timeoutMs = 500)
        val t0 = testScheduler.currentTime
        assertTrue(session.command("010D") is ElmResponse.Lines)
        assertEquals(500L, testScheduler.currentTime - t0)
    }

    @Test fun monitorListensThenStopsWithCarriageReturn() = runTest {
        val fake = FakeAdapter(mapOf("ATMA" to listOf("1A0 8 00 11\r", "3B4 8 22 33\r"), "" to listOf("STOPPED\r\r>")))
        val heard = ElmSession(fake, NullSink, { 0L }).monitor(3000)
        assertEquals(listOf("ATMA\r", "\r"), fake.written)
        assertTrue("1A0 8 00 11" in heard && "3B4 8 22 33" in heard && "STOPPED" in heard, heard)
        assertEquals(3000L, testScheduler.currentTime)
    }

    @Test fun monitorStoppedEarlyByTheAdapterSendsNoCarriageReturn() = runTest {
        // BUFFER FULL ends monitoring with a prompt: a lone CR now would repeat ATMA on ELM/STN adapters
        val fake = FakeAdapter(mapOf("ATMA" to listOf("1A0 8 00 11\r", "BUFFER FULL\r\r>"), "ATSP7" to listOf("OK\r\r>")))
        val session = ElmSession(fake, NullSink, { 0L })
        val heard = session.monitor(15_000)
        assertEquals(listOf("ATMA\r"), fake.written)
        assertTrue("1A0 8 00 11" in heard && "BUFFER FULL" in heard, heard)
        assertEquals(0L, testScheduler.currentTime)
        // the next command is clean: no late-reply wait, and its reply is its own
        assertEquals(listOf("OK"), (session.command("ATSP7") as ElmResponse.Lines).lines)
        assertEquals(listOf("ATMA\r", "ATSP7\r"), fake.written)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun monitorWithNoPromptSendsTheStopAndHandlesTheTimeout() = runTest {
        val fake = FakeAdapter(mapOf("ATMA" to listOf("1A0 8 00 11\r"), "" to emptyList(), "ATSP7" to listOf("OK\r\r>")))
        val session = ElmSession(fake, NullSink, { 0L })
        val heard = session.monitor(3000)
        assertEquals(listOf("ATMA\r", "\r"), fake.written)
        assertTrue("1A0 8 00 11" in heard, heard)
        assertEquals(3000L + 2000L, testScheduler.currentTime)
        // timed out: the next command first waits out the late-reply window, then gets its own reply
        assertEquals(listOf("OK"), (session.command("ATSP7") as ElmResponse.Lines).lines)
        assertEquals(5000L + 500L, testScheduler.currentTime) // the 500 ms late-reply window
    }

    @Test fun guardProfileIsWiredThrough() = runTest {
        val scanFake = FakeAdapter(mapOf("22F190" to listOf("18DAF10E0662F19041\r\r>")))
        val r = ElmSession(scanFake, NullSink, { 0L }, GuardProfile.SCAN).command("22F190")
        assertEquals(listOf("18DAF10E0662F19041"), (r as ElmResponse.Lines).lines)
        assertEquals(listOf("22F190\r"), scanFake.written)

        val tripFake = FakeAdapter(mapOf("2101" to listOf("18DAF10E0661010041\r\r>")))
        val trip = ElmSession(tripFake, NullSink, { 0L }, GuardProfile.TRIP)
        assertThrows<ForbiddenCommandException> { runBlocking { trip.command("2101") } }
        assertThrows<ForbiddenCommandException> { runBlocking { ElmSession(tripFake, NullSink, { 0L }).command("2101") } }
        assertEquals(emptyList<String>(), tripFake.written)
    }

    @Test fun awaitMoreReadsWithoutSending() = runTest {
        val fake = FakeAdapter(mapOf("220005" to listOf("18DAF10E037F2278\r")))
        val session = ElmSession(fake, NullSink, { testScheduler.currentTime }, GuardProfile.SCAN)
        assertEquals(ElmResponse.Timeout("18DAF10E037F2278\r"), session.command("220005", 1000))
        fake.inject("18DAF10E0462000511\r\r>")
        assertEquals("18DAF10E0462000511\r\r>", session.awaitMore(5000))
        assertEquals(listOf("220005\r"), fake.written)
        // nothing more: waits the full time, returns empty
        assertEquals("", session.awaitMore(500))
    }
}
