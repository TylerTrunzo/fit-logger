package com.fitlogger.app.data

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.EcuInfo
import com.fitlogger.obd.record.TripSummary
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TripRowTest {
    private val report = DiscoveryReport(
        adapterInfo = mapOf("ATI" to "ELM327 v1.5", "STDI" to "OBDLink MX+ r2", "ATDPN" to "A6", "PROTOCOL" to "ATSP7"),
        ecus = listOf(
            EcuInfo(0x18DAF10E, setOf(0x0D, 0x03, 0x01), emptySet(), emptySet()),
            EcuInfo(0x7E9, setOf(0x01), emptySet(), emptySet()),
        ),
        vin = "JHMGK5H70KX000000",
        multiPidSupported = true,
        meanResponseMs = 40.0,
    )

    @Test fun mapsDiscoveryReport() {
        val t = TripRow.from(1000, 60, "Europe/Belgrade", report, "1.2.3")
        assertEquals("18DAF10E:01,03,0D; 7E9:01", t.supportedPids)
        assertEquals("OBDLink MX+ r2", t.adapterId)
        assertEquals("ELM327 v1.5", t.adapterFirmware)
        assertEquals("ATSP7", t.protocol, "the protocol discovery settled on wins over the initial ATDPN")
        assertEquals("JHMGK5H70KX000000", t.vin)
        assertNull(t.endMs)
        assertEquals(report, Json.decodeFromString(DiscoveryReport.serializer(), t.discoveryJson))
    }

    @Test fun protocolFallsBackToAtdpn() {
        val t = TripRow.from(0, 0, "UTC", report.copy(adapterInfo = mapOf("ATDPN" to "A6")), "1")
        assertEquals("A6", t.protocol)
    }

    @Test fun summaryJsonRoundTripKeepsOrderAndNulls() {
        val s = TripSummary(
            linkedMapOf("duration_s" to 12.5, "distance_km" to null, "a" to 0.0),
            linkedMapOf("flags" to "interrupted; short trip", "readiness" to null),
        )
        val back = SummaryJson.decode(SummaryJson.encode(s))
        assertEquals(s, back)
        assertEquals(listOf("duration_s", "distance_km", "a"), back.numbers.keys.toList())
    }
}
