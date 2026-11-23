package com.fitlogger.obd.export

import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.warn.LiveAlerts
import com.fitlogger.obd.warn.WarningRules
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

    @Test
    fun readmeDocumentsWarningsWeatherTagsAndDriveProfile() {
        val md = Readme.markdown("1.0", "2026-11-08T06:00:00Z", "r")
        assertTrue("Warnings" in md && "Drive Context" in md)
        assertTrue("not measured by the car" in md && "Open-Meteo" in md)
        assertTrue("owner" in md && "tags" in md)
        for (k in WorkbookSheets.contextColumns) assertTrue(k in md, k)
        for (rule in listOf("ltft", "charging", "coolant", "dtc", "misfire")) assertTrue("**Warning: $rule**" in md, rule)
        assertTrue("${WarningRules.LTFT_LIMIT_PCT}" in md && "${LiveAlerts.OVERHEAT_C}" in md && "${WarningRules.CHARGING_MAX_V}" in md)
        assertTrue("Drive profile" in md && "Short warm-up" in md && "Highway" in md && "Urban" in md && "Mixed" in md && "Unknown" in md)
    }

    @Test
    fun readmeExplainsDidKeys() {
        val md = Readme.markdown("1.0", "2026-11-08T06:00:00Z", "r")
        assertTrue("did_" in md && "undecoded" in md)
        assertTrue("18DAF10E" in md && "engine/CVT computer" in md)
        assertTrue("18DAF128" in md && "stability control" in md)
        assertTrue("honda_learning" in md && "honda_id" in md && "poll_stat" in md && "0x220000" in md)
        assertTrue("honda_block_reads" in md)
        assertTrue("learning_marker" in md && "aborted:moving" in md && "rpm=" in md && "learning_test" in md)
    }
}
