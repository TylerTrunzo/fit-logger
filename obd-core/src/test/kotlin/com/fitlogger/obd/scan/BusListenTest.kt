package com.fitlogger.obd.scan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BusListenTest {
    @Test fun elevenBitFrames() {
        val raw = "1A00001020304050607\r3B41122\r1A0FFEE\r\r>"
        val s = BusListen.parse(raw, 3)
        assertEquals(3, s.frames)
        assertEquals(mapOf("1A0" to 2, "3B4" to 1), s.ids)
        assertFalse(s.bufferFull)
        assertFalse(s.noData)
    }

    @Test fun twentyNineBitFrames() {
        val raw = "18DAF10E0641000102\r\n18FEF1000102030405060708\r18DAF10E02\r>"
        val s = BusListen.parse(raw, 8)
        assertEquals(3, s.frames)
        assertEquals(mapOf("18DAF10E" to 2, "18FEF100" to 1), s.ids)
        // ids come out sorted
        assertEquals(listOf("18DAF10E", "18FEF100"), s.ids.keys.toList())
    }

    @Test fun bufferFullIsFlaggedAndFramesBeforeItCount() {
        val s = BusListen.parse("1A00102\r1A00103\rBUFFER FULL\r\r>", 3)
        assertEquals(2, s.frames)
        assertTrue(s.bufferFull)
    }

    @Test fun noiseLinesAreNotFrames() {
        val raw = "ATMA\rATSP6\rSEARCHING...\r?\rOK\rCAN ERROR\rSTOPPED\r<RX ERROR\r1A00102 <DATA ERROR\r\r\r>\r>"
        val s = BusListen.parse(raw, 3)
        assertEquals(0, s.frames)
        assertTrue(s.ids.isEmpty())
        assertFalse(s.bufferFull)
        val nd = BusListen.parse("NO DATA\r\r>", 3)
        assertEquals(0, nd.frames)
        assertTrue(nd.noData)
        assertEquals(ListenSummary(0, emptyMap(), false, false), BusListen.parse("", 8))
    }

    @Test fun malformedHexLinesAreNotFrames() {
        // too short for the ID, an odd number of data characters, more than 8 data bytes
        assertEquals(0, BusListen.parse("1A\r1A0012\r1A0010203040506070809\r", 3).frames)
        // an 11-bit-looking line is not a 29-bit frame
        assertEquals(0, BusListen.parse("1A00102\r", 8).frames)
        // lower case and spaces (ATS1) still parse
        assertEquals(mapOf("1A0" to 1), BusListen.parse("1a0 01 02\r", 3).ids)
    }

    @Test fun resultsCsvAndText() {
        val r11 = ListenResult(ListenProtocol.CAN11, BusListen.parse("1A00102\r1A00103\r3B4AA\r", 3))
        val r29 = ListenResult(ListenProtocol.CAN29, BusListen.parse("STOPPED\r>", 8))
        val results = BusListen.results(listOf("listen_29bit" to "STOPPED\r>", "other" to "x", "listen_11bit" to "1A00102\r1A00103\r3B4AA\r"))
        assertEquals(listOf(r11, r29), results)

        assertEquals(
            listOf(
                listOf("protocol", "id", "frames", "frames_per_s"),
                listOf("11-bit", "all", "3", "0.20"),
                listOf("11-bit", "1A0", "2", "0.13"),
                listOf("11-bit", "3B4", "1", "0.07"),
                listOf("29-bit", "all", "0", "0.00"),
            ),
            BusListen.csvRows(results),
        )
        assertEquals("Heard 3 messages from 2 senders (11-bit: 3 · 29-bit: 0).", BusListen.resultText(results))
        assertEquals("The car sent nothing on this plug.", BusListen.resultText(listOf(r29, r29.copy(protocol = ListenProtocol.CAN11))))
        assertEquals("Heard 0 messages from 0 senders (11-bit: 0 · 29-bit: not yet).", BusListen.resultText(listOf(r29.copy(protocol = ListenProtocol.CAN11))))
        assertNull(BusListen.resultText(emptyList()))

        val big = ListenSummary(4812, (1..37).associate { "%03X".format(it) to 1 }, bufferFull = false, noData = false)
        assertEquals(
            "Heard 4,812 messages from 37 senders (11-bit: 4,812 · 29-bit: 0).",
            BusListen.resultText(listOf(ListenResult(ListenProtocol.CAN11, big), r29)),
        )
        val full = big.copy(bufferFull = true)
        assertTrue(BusListen.resultText(listOf(ListenResult(ListenProtocol.CAN11, full), r29))!!.endsWith("(the adapter's buffer was full)."))
    }

    @Test fun protocolsAndRequests() {
        assertEquals(listOf("ATSP6 ATMA", "ATSP7 ATMA"), ListenProtocol.entries.map { it.request })
        assertEquals(listOf("listen_11bit", "listen_29bit"), ListenProtocol.entries.map { it.ident })
        assertEquals(ScanKind.LISTEN, ScanKind.of("listen"))
    }

    @Test fun readmeExplainsTheTest() {
        val input = ScanReadmeInput(
            exportedAtUtc = "2026-12-22T10:00:00.000Z", startedUtc = "2026-12-22T09:00:00.000Z", finishedUtc = "2026-12-22T09:01:00.000Z",
            status = "done", pauseReason = null, appVersion = "0.5.3", adapterId = "00:04:3E:AA:BB:CC", vin = null,
            totalRequests = 2, outcomes = mapOf("positive" to 1L, "no_reply" to 1L), answers = 1, discoveryAsked = 0,
            modules = emptyList(), requestsPerModule = mapOf("bus" to 2L), transcriptIncluded = true, kind = ScanKind.LISTEN,
            listen = listOf(
                ListenResult(ListenProtocol.CAN11, BusListen.parse("1A00102\r3B4AA\r", 3)),
                ListenResult(ListenProtocol.CAN29, BusListen.parse("", 8)),
            ),
        )
        val md = ScanReadme.markdown(input)
        assertTrue(md.startsWith("# Fit Logger listen test"), md)
        assertTrue("Nothing was sent to the car" in md, md)
        assertTrue("15 seconds" in md, md)
        assertTrue("Heard 2 messages from 2 senders (11-bit: 2 · 29-bit: 0)." in md, md)
        assertTrue("`bus_listen.csv`" in md, md)
        assertFalse("Step 1" in md, md)
    }
}
