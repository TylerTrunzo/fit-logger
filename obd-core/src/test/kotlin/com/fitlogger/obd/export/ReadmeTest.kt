package com.fitlogger.obd.export

import com.fitlogger.obd.honda.HondaBlocks
import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.BLOCK_STAT_BASE
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.warn.LiveAlerts
import com.fitlogger.obd.warn.WarningRules
import org.junit.jupiter.api.Assertions.assertEquals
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
    fun readmeSaysWhereCodeMeaningsComeFrom() {
        val md = Readme.markdown("1.0", "2026-11-08T06:00:00Z", "r")
        assertTrue("generic SAE descriptions from the app's built-in table" in md)
        assertTrue("maker-specific codes have none" in md)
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

    /** The poll_stat example names a data block (counted there), not an identification block (never counted). */
    @Test
    fun pollStatExampleIsACountedDataBlock() {
        val md = Readme.markdown("1.0", "2026-11-08T06:00:00Z", "r")
        val m = Regex("DID ([0-9A-F]{4}) is pid 0x([0-9A-F]{6})").find(md)
        assertTrue(m != null, "poll_stat example missing")
        val did = m!!.groupValues[1].toInt(16)
        assertTrue(HondaBlocks.data.any { it.did == did }, "DID ${m.groupValues[1]} is not a data block")
        assertTrue(HondaBlocks.identification.none { it.did == did }, "DID ${m.groupValues[1]} is an identification block")
        assertEquals(BLOCK_STAT_BASE or did, m.groupValues[2].toInt(16))
    }

    @Test
    fun readmeOdometerRuleMentionsCarReading() {
        val md = Readme.markdown("0.5.0", "2026-12-12T00:00:00Z", "No trips")
        assertTrue("Entered by the owner only" !in md)
        assertTrue("car's own odometer reading" in md)
        assertTrue("even with Honda learning off" in md)
    }

    @Test
    fun readmeListsDecodedChannelsWithStatus() {
        val md = Readme.markdown("0.5.0", "2026-12-12T00:00:00Z", "No trips")
        for (c in com.fitlogger.obd.honda.HondaDecoder.channels) {
            val line = md.lines().firstOrNull { it.startsWith("- **${c.key}**") && c.how in it }
            assertTrue(line != null, "decoded channel ${c.key} missing")
            assertTrue(c.unit in line!!, c.key)
            assertTrue((if (c.confirmed) "confirmed" else "unconfirmed") in line, c.key)
        }
        assertTrue("blank until Phase 2" !in md)
        assertTrue("Phase 2" !in md)
        assertTrue("fuel_ups.csv" in md)
        assertTrue("1.60" in md && "GPS" in md)
    }

    @Test
    fun readmeListsEveryNonPidChannelWithHowItIsMade() {
        val md = Readme.markdown("0.5.3", "2026-12-21T00:00:00Z", "r")
        fun line(k: String) = md.lines().first { it.startsWith("- **$k**") }
        for (k in PidCatalog.nonPidKeys) {
            val c = PidCatalog.channel(k)!!
            assertTrue(c.label in line(k) && "unit ${c.unit}" in line(k), k)
        }
        assertTrue("adapter ATRV read every 15 s" in line("adapter_voltage"))
        for (k in listOf("gps_lat", "gps_lon", "gps_alt_m", "gps_speed_kmh", "gps_bearing_deg", "gps_accuracy_m")) {
            assertTrue("phone GPS" in line(k), k)
        }
        for (k in PidCatalog.nonPidKeys.filter { it.startsWith("phone_") }) {
            assertTrue("phone GPS" !in line(k), k)
            assertTrue("phone" in line(k).substringAfter("unit "), k)
        }
        for (k in listOf("phone_accel_x", "phone_gyro_y", "phone_lin_accel_max")) {
            assertTrue("phone sensor" in line(k) && "phone axes not car axes" in line(k), k)
        }
        assertTrue("mean of each second" in line("phone_accel_z") && "mean of each second" in line("phone_pressure"))
        assertTrue("largest vector magnitude within each second" in line("phone_lin_accel_max"))
        for (k in listOf("phone_battery_pct", "phone_battery_temp", "phone_charging", "phone_thermal")) {
            assertTrue("every 15 s" in line(k), k)
        }
    }
}
