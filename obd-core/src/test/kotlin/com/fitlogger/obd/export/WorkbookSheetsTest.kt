package com.fitlogger.obd.export

import com.fitlogger.obd.fuel.FillUp
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.record.TripSummary
import com.fitlogger.obd.warn.Warning
import com.fitlogger.obd.weather.WeatherHour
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
        val row = WorkbookSheets.healthRow(meta(), summary(), TripContext.EMPTY)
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
    fun textSummaryKeysAreTextColumnsInTheWorkbookRow() {
        val texts = LinkedHashMap<String, String?>()
        for (k in TripSummarizer.textKeys) texts[k] = "v_$k"
        val numbers = LinkedHashMap<String, Double?>()
        for (k in TripSummarizer.columnDocs.keys - TripSummarizer.textKeys) numbers[k] = 1.0
        val row = WorkbookSheets.summaryRow(meta(), TripSummary(numbers, texts), TripContext.EMPTY)
        val header = WorkbookSheets.summaryHeader()
        assertTrue("honda_learning" in TripSummarizer.textKeys)
        for (k in TripSummarizer.textKeys) assertEquals("v_$k", row[header.indexOf(k)], k)
        for (k in numbers.keys) assertEquals(1.0, row[header.indexOf(k)], k)
    }

    @Test
    fun metricsAndSummarySheets() {
        assertEquals(15, WorkbookSheets.metricsHeader.size)
        val rows = WorkbookSheets.metricsRows(meta(), listOf(ChannelStat("rpm", 3, 1.0, 2.0, 3.0, 1.0, 3.0, 0.5, 2.0)))
        assertEquals(listOf("2026-11-08 06-38-08", "Engine RPM", "rpm", 3, 1.0, 2.0, 3.0, 1.0, 3.0, 0.5, 2.0, 1.0, 2.0, 3.0, "None (metric source)"), rows[0])
        val s = summary()
        assertEquals(WorkbookSheets.summaryHeader().size, WorkbookSheets.summaryRow(meta(), s, TripContext.EMPTY).size)
        assertEquals("trip_id", WorkbookSheets.summaryHeader()[0])
        assertTrue("distance_km" in WorkbookSheets.summaryHeader())
    }

    private fun sum(vararg n: Pair<String, Double?>) = TripSummary(LinkedHashMap(mapOf(*n)), LinkedHashMap())

    @Test
    fun driveContextHeaderMatchesWorkbook() {
        assertEquals(
            listOf(
                "Drive ID", "Drive profile", "Coolant end C", "CVT end C", "Module voltage min V", "Module voltage avg V",
                "Module voltage max V", "Moving TC median gap rpm", "Moving TC sample count", "Moving samples <=50 rpm",
                "Scanner fuel used US gal", "Notes / source",
            ),
            WorkbookSheets.driveContextHeader,
        )
    }

    @Test
    fun driveProfileRules() {
        fun p(vararg n: Pair<String, Double?>) = WorkbookSheets.driveProfile(sum(*n))
        val long = arrayOf("duration_s" to 1800.0, "coolant_max_c" to 90.0)
        assertEquals("Unknown", p(*long))
        assertEquals("Unknown", p(*long, "moving_s" to 0.0, "moving_above_80_s" to 0.0))
        assertEquals("Short warm-up", p("duration_s" to 1800.0, "coolant_max_c" to 65.0, "moving_s" to 1000.0, "moving_above_80_s" to 900.0))
        assertEquals("Short warm-up", p("duration_s" to 540.0, "coolant_max_c" to 90.0, "moving_s" to 500.0, "moving_above_80_s" to 400.0))
        assertEquals("Highway", p(*long, "moving_s" to 1000.0, "moving_above_80_s" to 600.0))
        assertEquals("Highway", p(*long, "moving_s" to 1000.0, "moving_above_80_s" to 500.0))
        assertEquals("Urban", p(*long, "moving_s" to 1000.0, "moving_above_80_s" to 100.0))
        assertEquals("Mixed", p(*long, "moving_s" to 1000.0, "moving_above_80_s" to 300.0))
        assertEquals("Mixed", p(*long, "moving_s" to 1000.0, "moving_above_80_s" to 150.0))
    }

    @Test
    fun driveContextEmptyCells() {
        val s = sum("duration_s" to 1800.0, "coolant_max_c" to 90.0, "moving_s" to 1000.0, "moving_above_80_s" to 100.0, "coolant_end_c" to 88.0)
        val row = WorkbookSheets.driveContextRow(meta(), s, TripContext.EMPTY, "0.3.0")
        assertEquals(WorkbookSheets.driveContextHeader.size, row.size)
        assertEquals("2026-11-08 06-38-08", row[0])
        assertEquals("Urban", row[1])
        assertEquals(88.0, row[2])
        for (i in listOf(3, 4, 5, 6, 7, 8, 9, 10)) assertNull(row[i], "column $i")
        val withFuel = sum("fuel_used_est_l" to 3.785411784, "module_voltage_min" to 12.1, "module_voltage_avg" to 13.8, "module_voltage_max" to 14.2)
        val r2 = WorkbookSheets.driveContextRow(meta(), withFuel, TripContext.EMPTY, "0.3.0")
        assertEquals(1.0, r2[10] as Double, 1e-9)
        assertEquals(listOf<Any?>(12.1, 13.8, 14.2), r2.subList(4, 7))
        assertEquals("Unknown", r2[1])
    }

    @Test
    fun notesSourceText() {
        val c = TripContext(null, null, null, listOf("commute", "A/C"), "note text", emptyList())
        val row = WorkbookSheets.driveContextRow(meta(), sum(), c, "0.3.0")
        assertEquals("commute;A/C; note text; Fit Logger 0.3.0, trip 7", row.last())
        assertEquals("Fit Logger 0.3.0, trip 7", WorkbookSheets.driveContextRow(meta(), sum(), TripContext.EMPTY, "0.3.0").last())
    }

    @Test
    fun healthFlagsIncludeWarnings() {
        val flagsAt = WorkbookSheets.healthHeader.indexOf("Flags / anomalies")
        val w = listOf(Warning("ltft", false, 1, 12.0, 10.0, "LTFT high"), Warning("coolant", true, 2, 114.0, 113.0, "Coolant hot"))
        val c = TripContext(null, null, null, emptyList(), null, w)
        assertEquals("short trip; warnings: LTFT high | Coolant hot", WorkbookSheets.healthRow(meta(), summary(), c)[flagsAt])
        assertEquals("short trip", WorkbookSheets.healthRow(meta(), summary(), TripContext.EMPTY)[flagsAt])
        val noFlags = TripSummary(LinkedHashMap(), LinkedHashMap())
        assertEquals("warnings: LTFT high | Coolant hot", WorkbookSheets.healthRow(meta(), noFlags, c)[flagsAt])
    }

    @Test
    fun summaryRowCarriesContextColumns() {
        val c = TripContext(
            WeatherHour(0, 5.5, 80.0, 0.2, 61), null, "Open-Meteo", listOf("commute", "highway"), "n",
            listOf(Warning("ltft", false, 1, 12.0, 10.0, "x")),
        )
        val h = WorkbookSheets.summaryHeader()
        assertEquals(WorkbookSheets.contextColumns, h.takeLast(12))
        val row = WorkbookSheets.summaryRow(meta(), summary(), c)
        assertEquals(h.size, row.size)
        fun at(k: String) = row[h.indexOf(k)]
        assertEquals(5.5, at("weather_start_temp_c"))
        assertEquals(61, at("weather_start_code"))
        assertNull(at("weather_end_temp_c"))
        assertEquals("Open-Meteo", at("weather_provider"))
        assertEquals("commute;highway", at("tags"))
        assertEquals("n", at("note"))
        assertEquals(1, at("warning_count"))
    }

    @Test
    fun warningRowsAndHeader() {
        assertEquals(listOf("trip_id", "drive_id", "time_local", "rule", "kind", "value", "threshold", "detail"), WorkbookSheets.warningsHeader)
        val w = Warning("ltft", false, start, 12.0, 10.0, "d")
        assertEquals(listOf<Any?>(7L, "2026-11-08 06-38-08", "2026-11-08 06:38:08.000", "ltft", "after_trip", 12.0, 10.0, "d"), WorkbookSheets.warningRow(meta(), w, "2026-11-08 06:38:08.000"))
        assertEquals("live", WorkbookSheets.warningRow(meta(), w.copy(live = true), "t")[4])
    }

    private fun sumOf(vararg n: Pair<String, Double?>, texts: Map<String, String?> = emptyMap()) =
        TripSummary(LinkedHashMap<String, Double?>().apply { n.forEach { put(it.first, it.second) } }, LinkedHashMap(texts))

    private fun health(s: TripSummary, m: TripMeta = meta()): (String) -> Any? {
        val row = WorkbookSheets.healthRow(m, s, TripContext.EMPTY)
        return { k -> row[WorkbookSheets.healthHeader.indexOf(k)] }
    }

    @Test
    fun healthRowPrefersCarOdometer() {
        val at = health(sumOf("odometer_start_km" to 50_000.0, "odometer_end_km" to 50_012.0))
        assertEquals(50_000.0, at("Start odometer km"))
        assertEquals(50_012.0, at("End odometer km"))
    }

    @Test
    fun healthRowTypedOdometerFallback() {
        val at = health(sumOf("odometer_start_km" to null))
        assertEquals(100.0, at("Start odometer km"))
        assertEquals(105.0, at("End odometer km"))
    }

    @Test
    fun healthDistanceAndMethodFollowSource() {
        val w = health(sumOf("trip_distance_km" to 7.5, "distance_km" to 7.0, texts = mapOf("trip_distance_source" to "wheels")))
        assertEquals(7.5, w("Trip distance km"))
        assertEquals("Wheel speeds (VSA 4004), PID 0D speed in gaps", w("Distance method"))
        val v = health(sumOf("trip_distance_km" to 7.0, "distance_km" to 7.0, texts = mapOf("trip_distance_source" to "vehicle speed")))
        assertEquals("Speed integration (PID 0D), gaps > 5 s excluded", v("Distance method"))
    }

    @Test
    fun healthCvtAndSteadyGapColumns() {
        val at = health(sumOf(
            "cvt_fluid_temp_min_c" to 40.0, "cvt_fluid_temp_avg_c" to 60.0, "cvt_fluid_temp_max_c" to 80.0,
            "tc_slip_steady_min_rpm" to 1.0, "tc_slip_steady_avg_rpm" to 2.0, "tc_slip_steady_max_rpm" to 3.0, "tc_slip_steady_count" to 99.0,
        ))
        assertEquals(listOf<Any?>(40.0, 60.0, 80.0), listOf("CVT min C", "CVT avg C", "CVT max C").map(at))
        assertEquals(listOf<Any?>(1.0, 2.0, 3.0, 99.0), listOf("Steady TC gap min rpm", "Steady TC gap avg rpm", "Steady TC gap max rpm", "TC gap sample count").map(at))
    }

    @Test
    fun driveContextMovingGapColumns() {
        val s = sumOf("cvt_fluid_temp_end_c" to 71.0, "tc_slip_moving_median_rpm" to 12.0, "tc_slip_moving_count" to 500.0, "tc_slip_moving_le50_count" to 480.0)
        val row = WorkbookSheets.driveContextRow(meta(), s, TripContext.EMPTY, "0.5.0")
        fun at(k: String) = row[WorkbookSheets.driveContextHeader.indexOf(k)]
        assertEquals(71.0, at("CVT end C"))
        assertEquals(12.0, at("Moving TC median gap rpm"))
        assertEquals(500.0, at("Moving TC sample count"))
        assertEquals(480.0, at("Moving samples <=50 rpm"))
        assertEquals("CVT temperature unconfirmed; Fit Logger 0.5.0, trip 7", at("Notes / source"))
    }

    @Test
    fun noHondaDataLeavesCellsBlank() {
        val s = sumOf("duration_s" to 600.0, "distance_km" to 5.5)
        val none = TripMeta(7, start, start + 600_000, 60, "engine_off", null, null, "t.csv")
        val at = health(s, none)
        for (k in listOf("Start odometer km", "End odometer km", "CVT min C", "CVT avg C", "CVT max C", "Steady TC gap min rpm", "TC gap sample count")) assertNull(at(k), k)
        val row = WorkbookSheets.driveContextRow(none, s, TripContext.EMPTY, "0.5.0")
        for (k in listOf("CVT end C", "Moving TC median gap rpm", "Moving TC sample count", "Moving samples <=50 rpm")) assertNull(row[WorkbookSheets.driveContextHeader.indexOf(k)], k)
        assertEquals("Fit Logger 0.5.0, trip 7", row.last())
    }

    @Test
    fun odometerWindowStopsAtShortTripEnd() {
        val r = listOf(OdometerReading(start + 120_000, 0, 999.0, "km"), OdometerReading(start - 60_000, 0, 500.0, "km"))
        // Trip is 60 s long: the reading 2 min in is after its end, so it is not a start reading (it is the end reading).
        assertEquals(500.0 to 999.0, WorkbookSheets.odometerFor(start, start + 60_000, r))
    }

    @Test
    fun fuelUpRowValues() {
        assertEquals(
            listOf("time_local", "litres", "total_price", "full", "odometer_km", "odometer_source", "economy_l_per_100km", "note"),
            WorkbookSheets.fuelUpsHeader,
        )
        val f = FillUp(3, start, 60, 31.5, 45.0, true, 51_000.0, "car", "Shell")
        assertEquals(listOf<Any?>("T", 31.5, 45.0, true, 51_000.0, "car", 6.2, "Shell"), WorkbookSheets.fuelUpRow(f, 6.2, "T"))
        val bare = FillUp(4, start, 60, 10.0, null, false, null, "none", null)
        assertEquals(listOf<Any?>("T", 10.0, null, false, null, "none", null, null), WorkbookSheets.fuelUpRow(bare, null, "T"))
    }
}
