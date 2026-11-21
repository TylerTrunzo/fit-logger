package com.fitlogger.obd

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoveryTest {
    private fun ok(vararg lines: String) = listOf(lines.joinToString("\r") + "\r\r>")
    private val noData = ok("NO DATA")
    private val initScript: Map<String, List<String>> = mapOf(
        "ATZ" to ok("ELM327 v1.4"), "ATE0" to ok("OK"), "ATL0" to ok("OK"), "ATS0" to ok("OK"),
        "ATH1" to ok("OK"), "ATSP6" to ok("OK"), "ATI" to ok("ELM327 v1.4b"), "STDI" to ok("OBDLink MX+ r1"),
        "ATDPN" to ok("A6"), "ATRV" to ok("12.4V"),
        "ATSH7DF" to ok("OK"),
    ) + (0x7E0..0x7E7).associate { "ATSH%03X".format(it) to ok("OK") }

    private fun session(script: Map<String, List<String>>, headers: Map<String, Map<String, List<String>>> = emptyMap(), fake: FakeAdapter = FakeAdapter(initScript + script, null, headers)) =
        ElmSession(fake, NullSink, { 0L })

    private fun sf(header: String, payloadHex: String) = "%s%02X%s".format(header, payloadHex.length / 2, payloadHex)

    @Test fun discoveryWalksBitmapsPerEcu() = runTest {
        val fake = FakeAdapter(
            initScript + mapOf("0100" to ok(sf("7E8", "4100BE3FA813"), sf("7E9", "410000000001".replace("01", "00")))),
            null,
            mapOf(
                "7E0" to mapOf(
                    "0100" to ok(sf("7E8", "4100BE3FA813")),
                    "0120" to ok(sf("7E8", "412080000000")), // PID 21 only, bit for 0x40 clear
                    "0600" to ok(sf("7E8", "460080000000")),
                    "0900" to ok(sf("7E8", "490040000000")),
                ),
                "7E1" to mapOf("0100" to ok(sf("7E9", "410040000000"))),
            ),
        )
        val report = Discovery.run(ElmSession(fake, NullSink, { 0L }), { 0L })
        assertEquals(listOf(0x7E8, 0x7E9), report.ecus.map { it.responseHeader })
        assertEquals(
            setOf(0x01, 0x03, 0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x13, 0x15, 0x1C, 0x1F, 0x21),
            report.ecus[0].mode01Pids,
        )
        assertEquals(setOf(0x01), report.ecus[0].mode06Mids)
        assertEquals(setOf(0x02), report.ecus[0].mode09Pids)
        assertEquals(setOf(0x02), report.ecus[1].mode01Pids)
        assertFalse(fake.written.any { it.trim() == "0140" })
        assertEquals("12.4V", report.adapterInfo["ATRV"]!!.trim().removeSuffix(">").trim())
        assertEquals(setOf("ATI", "STDI", "ATDPN", "ATRV"), report.adapterInfo.keys)
        assertEquals(listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH1", "ATSP6", "ATI", "STDI", "ATDPN", "ATRV"), fake.written.take(10).map { it.trim() })
    }

    @Test fun physicalProbeFindsNonFunctionalEcu() = runTest {
        val report = Discovery.run(
            session(
                mapOf("0100" to noData),
                mapOf("7E2" to mapOf("0100" to ok(sf("7EA", "4100000000 00".replace(" ", ""))))),
            ),
            { 0L },
        )
        assertEquals(listOf(0x7EA), report.ecus.map { it.responseHeader })
    }

    @Test fun readsVinFromMode09() = runTest {
        val vin = "1HGGK5H40KM000001"
        val hex = vin.map { "%02X".format(it.code) }.joinToString("")
        val frames = ok(
            "7E8101449020" + "1" + hex.substring(0, 6),
            "7E8" + "21" + hex.substring(6, 20),
            "7E8" + "22" + hex.substring(20, 34),
        )
        val report = Discovery.run(
            session(
                mapOf(
                    "0100" to ok(sf("7E8", "4100000000" + "00")), "0902" to frames,
                ),
            ),
            { 0L },
        )
        assertEquals(vin, report.vin)
    }

    private fun multi(reply: List<String>): DiscoveryReport = kotlinx.coroutines.runBlocking {
        Discovery.run(
            session(mapOf("0100" to ok(sf("7E8", "41000818 0000".replace(" ", ""))), "010C0D" to reply)),
            { 0L },
        )
    }

    @Test fun detectsMultiPid() = runTest {
        // 0100 bitmap 08180000: PIDs 5, 12(0x0C), 13(0x0D)
        assertTrue(multi(ok(sf("7E8", "410C1AF80D3C"))).multiPidSupported)
        assertFalse(multi(ok(sf("7E8", "410C1AF8"))).multiPidSupported)
    }

    @Test fun discoveryWithNoEcus() = runTest {
        val report = Discovery.run(
            session(mapOf("0100" to ok("UNABLE TO CONNECT"))),
            { 0L },
        )
        assertEquals(emptyList<EcuInfo>(), report.ecus)
        assertNull(report.vin)
        assertFalse(report.multiPidSupported)
        assertNull(report.meanResponseMs)
    }

    @Test fun fallsBackToAutomaticProtocolWhenCan11Silent() = runTest {
        // Real-car transcript: every 0100 on ATSP6 answered NO DATA. Discovery must then try ATSP0.
        var auto = false
        val fake = FakeAdapter(
            initScript + mapOf("ATSP0" to ok("OK"), "0900" to noData, "0600" to noData),
            replyOverride = { cmd, _ ->
                when {
                    cmd == "ATSP0" -> { auto = true; null }
                    cmd == "ATDPN" && auto -> ok("A6")
                    cmd == "0100" && !auto -> noData
                    cmd == "0100" -> ok("SEARCHING...", sf("7E8", "4100BE3FA813"))
                    else -> null
                }
            },
        )
        val report = Discovery.run(ElmSession(fake, NullSink, { 0L }), { 0L })
        val sent = fake.written.map { it.trim() }
        val autoAt = sent.indexOf("ATSP0")
        assertTrue(autoAt > sent.indexOf("ATSP6"), "ATSP0 sent after ATSP6 failed: $sent")
        assertEquals(listOf(0x7E8), report.ecus.map { it.responseHeader })
        assertEquals("A6\r\r>", report.adapterInfo["ATDPN_AUTO"])
    }

    @Test fun noFallbackWhenCan11Answers() = runTest {
        val fake = FakeAdapter(initScript + mapOf("0100" to ok(sf("7E8", "4100BE3FA813")), "0900" to noData, "0600" to noData))
        Discovery.run(ElmSession(fake, NullSink, { 0L }), { 0L })
        assertFalse(fake.written.any { it.trim() == "ATSP0" })
    }

    @Test fun recordsBusDiagnosticsWhenNothingAnswers() = runTest {
        val fake = FakeAdapter(
            initScript + mapOf(
                "0100" to noData, "ATSP0" to ok("OK"), "ATCSM1" to ok("OK"),
                "ATMA" to listOf("1A0 8 00 11\r"), "" to ok("STOPPED"),
                "ATCS" to ok("T:00 R:00"), "ATPPS" to ok("00:FF F"),
            ),
        )
        val report = Discovery.run(ElmSession(fake, NullSink, { 0L }), { 0L })
        val sent = fake.written.map { it.trim() }
        assertTrue(sent.indexOf("ATCSM1") in 0 until sent.indexOf("ATMA"), "silent mode before monitoring: $sent")
        assertTrue("1A0 8 00 11" in report.adapterInfo.getValue("MONITOR_CAN11"))
        assertEquals("T:00 R:00\r\r>", report.adapterInfo["ATCS"])
        assertEquals("00:FF F\r\r>", report.adapterInfo["ATPPS"])
    }

    @Test fun slowCarAnswersOnceReplyTimeoutIsLongest() = runTest {
        // Real-car pattern: NO DATA everywhere at default timing, no CAN errors, silent bus.
        var slow = false
        val fake = FakeAdapter(
            initScript + mapOf(
                "ATCSM1" to ok("OK"), "ATAT0" to ok("OK"), "ATMA" to listOf(), "" to ok("STOPPED"),
                "0900" to noData, "0600" to noData, "0120" to noData,
            ),
            replyOverride = { cmd, _ ->
                when {
                    cmd == "ATSTFF" -> { slow = true; ok("OK") }
                    cmd == "0100" && !slow -> noData
                    cmd == "0100" -> ok(sf("7E8", "4100BE3FA812"))
                    else -> null
                }
            },
        )
        val report = Discovery.run(ElmSession(fake, NullSink, { 0L }), { 0L })
        val sent = fake.written.map { it.trim() }
        assertEquals(listOf(0x7E8), report.ecus.map { it.responseHeader })
        assertEquals("replied: 7E8", report.adapterInfo["SLOW_TIMING"])
        assertTrue("LATE_REPLY_MONITOR" in report.adapterInfo)
        assertTrue(sent.indexOf("ATAT0") < sent.indexOf("ATSTFF"), "$sent")
        assertFalse("ATSP0" in sent, "no protocol search once the slow retry works: $sent")
    }

    @Test fun findsTwentyNineBitEcu() = runTest {
        // Owner's car: Car Scanner reports ISO 15765-4 CAN (29 bit ID); 11-bit requests get NO DATA.
        var protocol = "6"
        val fake = FakeAdapter(
            initScript + mapOf("ATSP7" to ok("OK"), "ATSHDB33F1" to ok("OK"), "ATSHDA10F1" to ok("OK")),
            replyOverride = { cmd, _ ->
                if (cmd.startsWith("ATSP")) protocol = cmd.removePrefix("ATSP")
                when {
                    cmd == "0100" && protocol != "7" -> noData
                    cmd == "0100" -> ok("18DAF110064100BE3FA813")
                    cmd == "0120" || cmd == "0600" || cmd == "0900" || cmd == "0902" -> noData
                    cmd == "010C0D" -> noData
                    else -> null
                }
            },
        )
        val report = Discovery.run(ElmSession(fake, NullSink, { 0L }), { 0L })
        val sent = fake.written.map { it.trim() }
        assertEquals(listOf(0x18DAF110), report.ecus.map { it.responseHeader })
        assertEquals("ATSP7", report.adapterInfo["PROTOCOL"])
        assertTrue(0x0C in report.ecus.single().mode01Pids)
        assertTrue("ATSHDA10F1" in sent, "physical 29-bit header used for the bitmap walk: $sent")
        assertFalse("ATSP0" in sent, "no protocol search once 29-bit answered: $sent")
    }
}
