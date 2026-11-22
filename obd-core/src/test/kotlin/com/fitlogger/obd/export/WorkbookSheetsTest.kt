package com.fitlogger.obd.export

import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.record.TripSummary
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class WorkbookSheetsTest {
    private val start = Instant.parse("2026-11-08T05:38:08Z").toEpochMilli()

    private fun meta(offset: Int = 60) = TripMeta(7, start, start + 600_000, offset, "engine_off", 100.0, 105.0, "trip-7.csv")

    @Test
    fun driveIdUsesTripOffset() {
        assertEquals("2026-11-08 06-38-08", driveId(start, 60))
        assertEquals("2026-11-08 00-38-08", driveId(start, -300))
    }

    @Test
    fun healthHeaderHas50Columns() {
        assertEquals(50, WorkbookSheets.healthHeader.size)
    }

    @Test
    fun healthHeaderMatchesWorkbook() {
        val h = WorkbookSheets.healthHeader
        assertEquals("Drive ID", h.first())
        assertEquals("Distance method", h[33])
        assertEquals("Throttle max %", h.last())
        assertEquals("CVT min C", h[9])
        assertEquals("Flags / anomalies", h[35])
    }

    private fun summary(): TripSummary {
        val n = LinkedHashMap<String, Double?>()
        n["duration_s"] = 600.0
        n["distance_km"] = 5.5
        n["coolant_min_c"] = 20.0
        n["coolant_avg_c"] = 50.0
        n["coolant_max_c"] = 80.0
        n["throttle_max"] = 33.0
        val t = LinkedHashMap<String, String?>()
        t["flags"] = "short trip"
        t["dtc_scan_status"] = "Full scan"
        t["dtc_codes"] = "P0301 (stored)"
        return TripSummary(n, t)
    }

    @Test
    fun cvtColumnsEmpty() {
        val h = WorkbookSheets.healthHeader
        val row = WorkbookSheets.healthRow(meta(), summary())
        assertEquals(h.size, row.size)
        for (i in 9..11) assertNull(row[i])
        for (i in 29..32) assertNull(row[i])
        assertEquals("2026-11-08 06-38-08", row[0])
        assertTrue(row[1] is ExcelDate)
        assertEquals(100.0, row[2])
        assertEquals(10.0, row[4])
        assertEquals(5.5, row[5])
        assertEquals(80.0, row[8])
        assertEquals("Speed integration (PID 0D), gaps > 5 s excluded", row[33])
        assertNull(row[34])
        assertEquals("short trip", row[h.indexOf("Flags / anomalies")])
        assertEquals("trip-7.csv", row[h.indexOf("Canonical source")])
        assertEquals("Full scan; codes: P0301 (stored)", row[h.indexOf("DTC scan status")])
        assertEquals(33.0, row.last())
    }

    @Test
    fun odometerOnlyFromNearbyReadings() {
        val min = 60_000L
        val r = listOf(
            OdometerReading(start - 120 * min, 0, 90.0, "km"),
            OdometerReading(start - 10 * min, 0, 99.0, "km"),
            OdometerReading(start + 600_000 + 5 * min, 0, 106.0, "km"),
            OdometerReading(start + 600_000 + 20 * min, 0, 110.0, "km"),
        )
        assertEquals(99.0 to 106.0, WorkbookSheets.odometerFor(start, start + 600_000, r))
        assertEquals(null to null, WorkbookSheets.odometerFor(start, start + 600_000, listOf(r[0])))
        assertEquals(98.0, WorkbookSheets.odometerFor(start, start + 600_000, listOf(OdometerReading(start + 2 * min, 0, 98.0, "km"))).first)
    }

    @Test
    fun metricsAndSummarySheets() {
        assertEquals(15, WorkbookSheets.metricsHeader.size)
        val rows = WorkbookSheets.metricsRows(meta(), listOf(ChannelStat("rpm", 3, 1.0, 2.0, 3.0, 1.0, 3.0, 0.5, 2.0)))
        assertEquals(listOf("2026-11-08 06-38-08", "Engine RPM", "rpm", 3, 1.0, 2.0, 3.0, 1.0, 3.0, 0.5, 2.0, 1.0, 2.0, 3.0, "None (metric source)"), rows[0])
        val s = summary()
        assertEquals(WorkbookSheets.summaryHeader().size, WorkbookSheets.summaryRow(meta(), s).size)
        assertEquals("trip_id", WorkbookSheets.summaryHeader()[0])
        assertTrue("distance_km" in WorkbookSheets.summaryHeader())
    }
}
