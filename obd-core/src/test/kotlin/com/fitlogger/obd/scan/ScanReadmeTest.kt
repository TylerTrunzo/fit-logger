package com.fitlogger.obd.scan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScanReadmeTest {
    @Test
    fun vinFromMultiFrameEngineReply() {
        val raw = "18DAF10E101462F1904A484D\r18DAF10E21474B354835354B\r18DAF10E2258303030303031\r\r>"
        assertEquals("JHMGK5H55KX000001", ScanReadme.vin(raw))
    }

    @Test
    fun noVinFromNegativeOrOtherModuleOrShortReply() {
        assertNull(ScanReadme.vin("18DAF10E037F2211"))
        assertNull(ScanReadme.vin("18DAF128101462F1904A484D\r18DAF12821474B354835354B\r18DAF1282258303030303031"))
        assertNull(ScanReadme.vin("NO DATA"))
        assertNull(ScanReadme.vin("18DAF10E0762F190334A48"))
    }

    // Synthetic VIN, Honda layout: 62 F1 90, a length byte (0x11), 17 VIN characters, 3 zero bytes, 55 padding.
    @Test
    fun vinWithLengthByte() {
        val raw = "18DAF10E101862F190113148\r18DAF10E2147544553543030\r18DAF10E2230303030303030\r18DAF10E2331000000555555\r\r>"
        assertEquals("1HGTEST0000000001", ScanReadme.vin(raw))
    }

    @Test
    fun vinWithoutLengthByteStillWorks() {
        val raw = "18DAF10E101462F190314847\r18DAF10E2154455354303030\r18DAF10E2230303030303031\r\r>"
        assertEquals("1HGTEST0000000001", ScanReadme.vin(raw))
    }

    @Test
    fun moduleScanCountLeavesOutThe1A87DiscoveryRow() {
        val planned = ScanPlan.moduleSmart("30").size.toLong()
        // 30 fully read (every planned identifier, its 22F190 among them) plus its 1A87 probe; 28 never got a 1A87
        val i = ScanReadmeInput(
            exportedAtUtc = "2026-11-20T11:00:00Z", startedUtc = "2026-11-20T10:00:00Z", finishedUtc = "2026-11-20T10:50:00Z",
            status = "done", pauseReason = null, appVersion = "0.5.3", adapterId = null, vin = null,
            totalRequests = planned + 1 + 5, outcomes = mapOf("positive" to planned + 6), answers = 0, discoveryAsked = 256,
            modules = listOf("28", "30"), requestsPerModule = mapOf("30" to planned + 1, "28" to 5L), transcriptIncluded = false,
            kind = ScanKind.MODULES, identProbed = setOf("30"),
        )
        val readme = ScanReadme.markdown(i)
        assertTrue("  - 30: $planned / $planned\n" in readme, readme)
        assertTrue("  - 28: 5 / $planned\n" in readme, readme)
        assertEquals(planned, ScanReadme.moduleAsked(i, "30"))
        assertEquals(0L, ScanReadme.moduleAsked(i.copy(requestsPerModule = emptyMap()), "30"))
    }

    @Test
    fun fullModuleScanReadme() {
        val planned = ScanPlan.moduleFull("30").size.toLong()
        assertEquals(65536L, planned)
        // 30 fully read plus its 1A87 probe, 40 partly, 28 (VSA, last) not started; the engine and the cluster are not swept
        val i = ScanReadmeInput(
            exportedAtUtc = "2026-11-20T11:00:00Z", startedUtc = "2026-11-20T10:00:00Z", finishedUtc = "2026-11-20T10:50:00Z",
            status = "paused", pauseReason = "stopped", appVersion = "0.5.4", adapterId = null, vin = null,
            totalRequests = planned + 1 + 100, outcomes = mapOf("positive" to 10L), answers = 0, discoveryAsked = 256,
            modules = listOf("0E", "28", "30", "40", "60"), requestsPerModule = mapOf("30" to planned + 1, "40" to 100L, "60" to 2L),
            transcriptIncluded = false, kind = ScanKind.MODULES_FULL, identProbed = setOf("30"),
        )
        val readme = ScanReadme.markdown(i)
        assertTrue(readme.startsWith("# Fit Logger full module scan\n"), readme)
        assertTrue("65536" in readme, readme)
        assertTrue("  - 30: $planned / $planned\n" in readme, readme)
        assertTrue("  - 40: 100 / $planned\n" in readme, readme)
        assertTrue("  - 28: 0 / $planned\n" in readme, readme)
        // the VSA module is listed last, as it is swept last; the engine and the cluster get no line
        assertTrue(readme.indexOf("  - 40:") < readme.indexOf("  - 28:"), readme)
        assertTrue("  - 0E:" !in readme && "  - 60:" !in readme, readme)
        assertTrue("except the engine ECU" in readme && "instrument cluster" in readme && "full cluster scan" in readme, readme)
        assertTrue("Only services 22 and 1A" in readme, readme)
    }
}
