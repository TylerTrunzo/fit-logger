package com.fitlogger.app.scan

import com.fitlogger.app.data.ScanDone
import com.fitlogger.app.data.ScanProbeReply
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class RoomScanSinkTest {
    private fun sf(header: String, payloadHex: String) = "%s%02X%s\r\r>".format(header, payloadHex.length / 2, payloadHex)

    @Test
    fun modulesCountBothProbesButNotTheEngine1ASweep() {
        val rows = listOf(
            ScanProbeReply("0E", "22F190", sf("18DAF10E", "62F19041")),
            ScanProbeReply("28", "22F190", sf("18DAF128", "7F2231")),
            ScanProbeReply("30", "22F190", "NO DATA\r\r>"),
            ScanProbeReply("func", "22F190", sf("18DAF140", "62F19042")),
            // found by 1A87 only, positive and negative alike
            ScanProbeReply("30", "1A87", sf("18DAF130", "5A870102")),
            ScanProbeReply("52", "1A87", sf("18DAF152", "7F1A11")),
            ScanProbeReply("60", "1A87", "NO DATA\r\r>"),
            // the standard scan's engine 1A sweep: a stray frame from 70 does not make 70 a module
            ScanProbeReply("0E", "1A87", sf("18DAF10E", "5A870304") .removeSuffix("\r\r>") + "\r" + sf("18DAF170", "5A87")),
        )
        assertEquals(listOf("0E", "28", "30", "40", "52"), RoomScanSink.discoveredModules(rows))
        // a standard run (22F190 rows plus the engine's own 1A87) gives what 22F190 alone gives
        val standard = rows.filter { it.request == "22F190" } + rows.last()
        assertEquals(listOf("0E", "28", "40"), RoomScanSink.discoveredModules(standard))
    }

    @Test
    fun doneSetSharesOneStringPerModuleAndRequest() {
        // fresh String objects, as a database cursor returns them row by row
        fun fresh(v: String) = String(v.toCharArray())
        val rows = listOf("30", "30", "40", "30").mapIndexed { i, m -> ScanDone(fresh(m), fresh(if (i == 2) "220000" else "22000$i")) }
        val done = RoomScanSink.doneSet(rows)
        assertEquals(setOf("30" to "220000", "30" to "220001", "40" to "220000", "30" to "220003"), done)
        val byModule = done.groupBy { it.first }
        val thirties = byModule.getValue("30")
        thirties.forEach { assertSame(thirties.first().first, it.first) }
        val zeros = done.filter { it.second == "220000" }
        assertSame(zeros[0].second, zeros[1].second)
    }
}
