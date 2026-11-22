package com.fitlogger.obd.export

import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.TripSummarizer
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReadmeTest {
    @Test
    fun readmeListsEveryChannelAndColumn() {
        val md = Readme.markdown("1.0", "2026-11-08T06:00:00Z", "2026-11-01 to 2026-11-08")
        for (p in PidCatalog.all) for (c in p.channels) assertTrue(c.key in md, c.key)
        assertTrue("adapter_voltage" in md && "gps_lat" in md)
        for (k in TripSummarizer.columnDocs.keys) assertTrue(k in md, k)
        assertTrue("18DAF10E" in md && "OBDLink MX+" in md)
        assertTrue("1.0" in md && "2026-11-08T06:00:00Z" in md)
        assertTrue("pid_0c" in md && "mode01_raw" in md && "PIDs 41 and 9F" in md)
        assertTrue("_raw\"" !in md && "pid_0C_raw" !in md)
        val rows = Readme.sheetRows("1.0", "2026-11-08T06:00:00Z", "r")
        assertTrue(rows.all { it.size == 3 })
        assertTrue(rows.any { it[1] == "rpm" })
    }
}
