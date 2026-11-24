package com.fitlogger.obd.scan

import com.fitlogger.obd.CommandGuard
import com.fitlogger.obd.GuardProfile.SCAN
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScanPlanTest {
    @Test
    fun discoveryCovers255Targets() {
        val d = ScanPlan.discovery()
        assertEquals(256, d.size)
        val physical = d.filter { it.module != "func" }
        assertEquals(255, physical.size)
        assertEquals(255, physical.map { it.header }.toSet().size)
        assertTrue(physical.none { it.header == "DAF1F1" })
        assertTrue(physical.all { it.header.startsWith("DA") && it.header.endsWith("F1") && it.header.length == 6 })
        assertEquals("DA00F1", d.first().header)
        assertEquals("00", d.first().module)
        val func = d.last()
        assertEquals("func", func.module)
        assertEquals("DB33F1", func.header)
        assertTrue(d.all { it.step == ScanStep.DISCOVER && it.service == 0x22 && it.command == "22F190" && it.ident == "F190" })
    }

    @Test
    fun engineBaseCountAndOrder() {
        val b = ScanPlan.engineBase()
        assertEquals(65536 + 6 * 256, b.size)
        assertEquals("220000", b.first().command)
        assertEquals("22FFFF", b[65535].command)
        assertEquals("2100", b[65536].command)
        assertEquals("09FF", b.last().command)
        assertEquals(listOf(0x21, 0x1A, 0x01, 0x02, 0x06, 0x09), b.drop(65536).map { it.service }.distinct())
        assertEquals("020000", b[65536 + 3 * 256].command)
        assertEquals("02FF00", b[65536 + 4 * 256 - 1].command)
        assertTrue(b.all { it.step == ScanStep.ENGINE && it.module == ScanPlan.ENGINE && it.header == "DA0EF1" })
        assertEquals("F190", b[0xF190].ident)
    }

    @Test
    fun smartRangesSize() {
        assertEquals(9, ScanPlan.SMART_RANGES.size)
        assertEquals(6144, ScanPlan.SMART_RANGES.sumOf { it.last - it.first + 1 })
        val m = ScanPlan.moduleSmart("28")
        assertEquals(6144, m.size)
        assertEquals("220000", m.first().command)
        assertEquals("22F8FF", m.last().command)
        assertTrue(m.all { it.step == ScanStep.MODULES && it.module == "28" && it.header == "DA28F1" })
    }

    @Test
    fun engineDtcReadsAreTheThreeModes() {
        val r = ScanPlan.engineDtcReads()
        assertEquals(listOf("03", "07", "0A"), r.map { it.command })
        assertTrue(r.all { it.header == "DA0EF1" && it.module == "0E" && it.step == ScanStep.ENGINE })
    }

    @Test
    fun mode19NoDtcs() {
        val r = ScanPlan.engineMode19(emptyList())
        val cmds = r.map { it.command }
        assertTrue(r.all { it.service == 0x19 && it.header == "DA0EF1" && it.step == ScanStep.ENGINE })
        assertEquals(cmds.toSet().size, cmds.size)
        assertTrue("1901FF" in cmds)
        assertTrue("190FFF" in cmds)
        assertTrue("1907FFFF" in cmds)
        assertTrue("1905FF" in cmds)
        assertTrue("1916FF" in cmds)
        assertTrue("1917FF00" in cmds)
        assertTrue("1903" in cmds)
        assertTrue("197F" in cmds)
        assertTrue("19FF" !in cmds)
        // DTC-specific sub-functions are skipped
        for (sub in listOf("04", "06", "10", "09", "18", "19")) {
            assertTrue(cmds.none { it.startsWith("19$sub") }, "19$sub should be skipped")
        }
        assertEquals(0x7F - 6, r.size)
    }

    @Test
    fun mode19WithDtc() {
        val cmds = ScanPlan.engineMode19(listOf("012345")).map { it.command }
        assertTrue("1904012345FF" in cmds)
        assertTrue("1906012345FF" in cmds)
        assertTrue("1910012345FF" in cmds)
        assertTrue("1909012345" in cmds)
        assertTrue("1918012345FF00" in cmds)
        assertTrue("1919012345FF00" in cmds)
        assertEquals(0x7F, cmds.size)
        val ident = ScanPlan.engineMode19(listOf("012345")).first { it.command == "1904012345FF" }.ident
        assertEquals("04012345FF", ident)
    }

    @Test
    fun mode24OnlyPositive() {
        val r = ScanPlan.engineMode24(listOf(0xF190, 0x0005))
        assertEquals(listOf("24F190", "240005"), r.map { it.command })
        assertTrue(r.all { it.service == 0x24 && it.header == "DA0EF1" && it.module == "0E" })
        assertTrue(ScanPlan.engineMode24(emptyList()).isEmpty())
    }

    @Test
    fun moduleFullIs65536AndPassesScanGuard() {
        assertEquals("60", ScanPlan.CLUSTER)
        val m = ScanPlan.moduleFull(ScanPlan.CLUSTER)
        assertEquals(65536, m.size)
        assertEquals("220000", m.first().command)
        assertEquals("22FFFF", m.last().command)
        assertEquals("F190", m[0xF190].ident)
        assertEquals("22F190", m[0xF190].command)
        assertTrue(m.all { it.step == ScanStep.MODULES && it.module == "60" && it.header == "DA60F1" && it.service == 0x22 })
        assertEquals(65536, m.map { it.command }.toSet().size)
        assertTrue(CommandGuard.allowed("ATSHDA60F1", SCAN))
        for (r in m) assertTrue(CommandGuard.allowed(r.command, SCAN), "refused ${r.command}")
        // a lower-case module is addressed the same way
        assertEquals("DA60F1", ScanPlan.moduleFull("60").first().header)
    }

    @Test
    fun everyPlannedCommandPassesScanGuard() {
        val all = ScanPlan.discovery() + ScanPlan.engineBase() + ScanPlan.engineDtcReads() +
            ScanPlan.engineMode19(listOf("012345")) + ScanPlan.engineMode24(listOf(0xF190)) + ScanPlan.moduleSmart("28")
        val headers = HashSet<String>()
        for (r in all) {
            assertTrue(CommandGuard.allowed(r.command, SCAN), "refused ${r.command}")
            assertEquals(r.service, r.command.substring(0, 2).toInt(16))
            if (headers.add(r.header)) assertTrue(CommandGuard.allowed("ATSH${r.header}", SCAN), "refused ATSH${r.header}")
        }
        assertFalse(all.isEmpty())
    }
}
