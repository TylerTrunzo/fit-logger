package com.fitlogger.app.export

import com.fitlogger.obd.pids.DtcMeanings
import com.fitlogger.app.data.FakeTripStore
import com.fitlogger.app.data.WeatherEntity
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.export.WorkbookSheets
import com.fitlogger.obd.fuel.FillUp
import com.fitlogger.obd.warn.Warning
import com.fitlogger.obd.export.driveId
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripSummary
import kotlinx.coroutines.runBlocking
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.zip.ZipInputStream

class ExportManagerTest {
    private val report = DiscoveryReport(emptyMap(), emptyList(), null, false, null)
    private val store = FakeTripStore()
    private val manager = ExportManager(store, "1.2.3") { 1_800_000_000_000L }

    private val nov3 = Instant.parse("2026-11-03T07:00:00Z").toEpochMilli()
    private val nov20 = Instant.parse("2026-11-20T07:00:00Z").toEpochMilli()

    private fun summary(durationS: Double) =
        TripSummary(linkedMapOf("duration_s" to durationS, "distance_km" to 1.0), linkedMapOf("flags" to null))

    /** A closed trip with 10 speed samples (2 per second), 2 GPS fixes, one raw reading, a DTC record and an event. */
    private fun trip(startMs: Long, offsetMin: Int = 60): Long {
        val id = store.openTrip(startMs, offsetMin, "Europe/Belgrade", report, "1.2.3")
        val s = (0 until 10).map { Sample(startMs + it * 500L, "18DAF10E", "speed", 30.0 + it, null) } +
            listOf(
                Sample(startMs + 100, "GPS", "gps_lat", 44.8, null),
                Sample(startMs + 1100, "GPS", "gps_lat", 44.9, null),
                Sample(startMs + 200, "18DAF10E", "pid_41", null, "00076504"),
            )
        store.insertSamples(id, s)
        store.insertOnce(id, OncePerTripRecord(startMs + 50, "dtc_stored", "P0420", "Catalyst"))
        store.insertEvent(id, TripEvent(startMs, "trip_start", ""))
        store.closeTrip(id, startMs + 5_000, "engine_off", summary(5.0), emptyList(), false)
        return id
    }

    private fun zipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val m = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                m[e.name] = z.readBytes()
            }
        }
        return m
    }

    @Test fun workbookHasAllSheets() = runBlocking {
        trip(nov3)
        store.addOdometer(nov3 - 60_000, 60, 12_345.0, "km")
        val bos = ByteArrayOutputStream()
        manager.writeWorkbook(bos, 0, Long.MAX_VALUE)
        val wb = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
        assertEquals(
            listOf("README", "Trip Summary", "OBD Vehicle Health", "Drive Context", "OBD Metrics", "All Readings", "Codes & Tests", "Warnings", "Events", "Odometer", "Fuel-ups"),
            (0 until wb.numberOfSheets).map { wb.getSheetName(it) },
        )
        val readings = wb.getSheet("All Readings")
        val header = readings.getRow(0).map { it.stringCellValue }
        assertEquals(listOf("trip_id", "drive_id", "time_local", "speed (km/h)", "gps_lat (deg)"), header)
        assertEquals(5, readings.lastRowNum, "5 seconds of per-second rows")
        assertEquals(30.5, readings.getRow(1).getCell(3).numericCellValue, 1e-9, "second 0 averages 30 and 31")
        val odo = wb.getSheet("Odometer")
        assertEquals(listOf("time_local", "odometer_km", "entered_unit"), odo.getRow(0).map { it.stringCellValue })
        assertEquals(12_345.0, odo.getRow(1).getCell(1).numericCellValue)
        assertEquals(12_345.0, wb.getSheet("Trip Summary").getRow(1).getCell(6).numericCellValue, "start odometer")
        assertEquals("P0420", wb.getSheet("Codes & Tests").getRow(1).map { it.toString() }.first { it == "P0420" })
        val codes = wb.getSheet("Codes & Tests")
        assertEquals(listOf("trip_id", "drive_id", "time_local", "kind", "code", "value", "meaning"), codes.getRow(0).map { it.stringCellValue })
        assertEquals(DtcMeanings.meaning("P0420"), codes.getRow(1).getCell(6).stringCellValue)
    }

    @Test fun onlyDtcRowsGetAMeaning() = runBlocking {
        val id = trip(nov3)
        store.insertOnce(id, OncePerTripRecord(nov3 + 60, "dtc_pending", "18DAF11D:P0300", "trip_start"))
        store.insertOnce(id, OncePerTripRecord(nov3 + 70, "readiness", "dtc_count", "1"))
        store.insertOnce(id, OncePerTripRecord(nov3 + 80, "dtc_stored", "P1456", "trip_start"))
        val bos = ByteArrayOutputStream()
        manager.writeWorkbook(bos, 0, Long.MAX_VALUE)
        val sheet = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray())).getSheet("Codes & Tests")
        val meanings = (1..sheet.lastRowNum).map { sheet.getRow(it).getCell(6)?.toString().orEmpty() }
        assertEquals(listOf(DtcMeanings.meaning("P0420"), DtcMeanings.meaning("P0300"), "", ""), meanings)
    }

    /** The detailed workbook: up to five rows a second, each holding only what was read in that fifth of a second. */
    @Test fun detailedWorkbookHasARowPerFifthOfASecond() = runBlocking {
        trip(nov3)
        val bos = ByteArrayOutputStream()
        manager.writeWorkbook(bos, 0, Long.MAX_VALUE, binMs = ExportManager.DETAILED_BIN_MS)
        val wb = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
        val readings = wb.getSheet("All Readings")
        // 10 speed samples half a second apart: a row each. The two GPS fixes fall into two of those rows.
        assertEquals(10, readings.lastRowNum)
        assertEquals((0 until 10).map { 30.0 + it }, (1..10).map { readings.getRow(it).getCell(3).numericCellValue }, "no averaging across half seconds")
        assertEquals(44.8, readings.getRow(1).getCell(4).numericCellValue, 1e-9)
        assertEquals(null, readings.getRow(2).getCell(4))
        assertEquals(44.9, readings.getRow(3).getCell(4).numericCellValue, 1e-9)
        // The time cell keeps the fraction of the second and is shown with it.
        val t1 = readings.getRow(1).getCell(2)
        val t2 = readings.getRow(2).getCell(2)
        // A row's time is the start of its fifth of a second: the samples at 0 and 500 ms are in the rows of 0 and 400 ms.
        assertEquals(0.4 / 86_400, t2.numericCellValue - t1.numericCellValue, 1e-9)
        assertTrue(t1.cellStyle.dataFormatString.endsWith("ss.000"), t1.cellStyle.dataFormatString)
        val readme = wb.getSheet("README")
        val rows = (0..readme.lastRowNum).map { r -> readme.getRow(r).map { it.stringCellValue } }
        assertTrue(rows.any { it[1] == "Detailed export" && "fifth of a second" in it[2] }, "the README says what the rows are")
        // The normal workbook is unchanged: one row a second, no such note.
        val plain = ByteArrayOutputStream()
        manager.writeWorkbook(plain, 0, Long.MAX_VALUE)
        val pw = XSSFWorkbook(ByteArrayInputStream(plain.toByteArray()))
        assertEquals(5, pw.getSheet("All Readings").lastRowNum)
        assertTrue((0..pw.getSheet("README").lastRowNum).none { pw.getSheet("README").getRow(it).getCell(1).stringCellValue == "Detailed export" })
        assertTrue(pw.getSheet("All Readings").getRow(1).getCell(2).cellStyle.dataFormatString.endsWith("ss"))
    }

    @Test fun zipHasAllFiles() = runBlocking {
        val id = trip(nov3)
        val db = File.createTempFile("fit", ".db").apply { writeText("sqlite") }
        try {
            val bos = ByteArrayOutputStream()
            manager.writeZip(bos, 0, Long.MAX_VALUE, db)
            val entries = zipEntries(bos.toByteArray())
            val tripCsv = "trips/${driveId(nov3, 60)}_$id.csv"
            assertEquals(
                setOf(
                    "fit-logger.xlsx", "trips_summary.csv", tripCsv, "codes_and_tests.csv", "warnings.csv", "trip_context.csv", "events.csv", "odometer.csv", "fuel_ups.csv",
                    "README.md", "fit.db",
                ),
                entries.keys,
            )
            val wb = XSSFWorkbook(ByteArrayInputStream(entries.getValue("fit-logger.xlsx")))
            assertEquals("README", wb.getSheetName(0))
            assertEquals("sqlite", String(entries.getValue("fit.db")))
            val codes = String(entries.getValue("codes_and_tests.csv"), Charsets.UTF_8).split("\r\n")
            assertEquals("trip_id,drive_id,time_utc,time_local,kind,code,value,meaning", codes[0].removePrefix("\uFEFF"))
            assertTrue(DtcMeanings.meaning("P0420")!! in codes[1], codes[1])
            val summary = String(entries.getValue("trips_summary.csv"), Charsets.UTF_8)
            assertTrue(summary.startsWith("trip_id,drive_id,"), summary)
            assertTrue(summary.contains("\r\n"))
            assertTrue(String(entries.getValue("README.md")).startsWith("# OBD trip export"))
        } finally {
            db.delete()
        }
        val noDb = ByteArrayOutputStream()
        manager.writeZip(noDb, 0, Long.MAX_VALUE, null)
        assertTrue("fit.db" !in zipEntries(noDb.toByteArray()).keys)
    }

    @Test fun workbookHasNewSheetsInOrder() = runBlocking {
        val id = trip(nov3)
        store.insertWarnings(id, listOf(Warning("ltft", false, nov3 + 5_000, 12.0, 10.0, "LTFT high")))
        store.setTags(id, setOf("highway", "commute"))
        store.setNote(id, " felt fine ", nov3)
        store.insertWeather(listOf(weatherRow(id, "start", 4.5)))
        val bos = ByteArrayOutputStream()
        manager.writeWorkbook(bos, 0, Long.MAX_VALUE)
        val wb = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
        assertEquals(
            listOf("README", "Trip Summary", "OBD Vehicle Health", "Drive Context", "OBD Metrics", "All Readings", "Codes & Tests", "Warnings", "Events", "Odometer", "Fuel-ups"),
            (0 until wb.numberOfSheets).map { wb.getSheetName(it) },
        )
        val dc = wb.getSheet("Drive Context")
        assertEquals(WorkbookSheets.driveContextHeader, dc.getRow(0).map { it.stringCellValue })
        assertEquals("commute;highway; felt fine; Fit Logger 1.2.3, trip $id", dc.getRow(1).getCell(11).stringCellValue)
        val w = wb.getSheet("Warnings")
        assertEquals(WorkbookSheets.warningsHeader, w.getRow(0).map { it.stringCellValue })
        assertEquals("ltft", w.getRow(1).getCell(3).stringCellValue)
        assertEquals("after_trip", w.getRow(1).getCell(4).stringCellValue)
        val ts = wb.getSheet("Trip Summary")
        val h = ts.getRow(0).map { it.stringCellValue }
        assertEquals(4.5, ts.getRow(1).getCell(h.indexOf("weather_start_temp_c")).numericCellValue)
        assertEquals(1.0, ts.getRow(1).getCell(h.indexOf("warning_count")).numericCellValue)
        val health = wb.getSheet("OBD Vehicle Health")
        assertEquals("warnings: LTFT high", health.getRow(1).getCell(WorkbookSheets.healthHeader.indexOf("Flags / anomalies")).stringCellValue)
    }

    @Test fun zipHasWarningsAndContextCsv() = runBlocking {
        val id = trip(nov3)
        store.insertWarnings(id, listOf(Warning("coolant", true, nov3 + 1_000, 114.0, 113.0, "Hot, really")))
        store.setTags(id, setOf("A/C"))
        val bos = ByteArrayOutputStream()
        manager.writeZip(bos, 0, Long.MAX_VALUE, null)
        val entries = zipEntries(bos.toByteArray())
        val warnings = String(entries.getValue("warnings.csv"), Charsets.UTF_8).split("\r\n")
        assertEquals("trip_id,drive_id,time_local,rule,kind,value,threshold,detail", warnings[0])
        assertTrue(warnings[1].startsWith("$id,${driveId(nov3, 60)},2026-11-03 08:00:01.000,coolant,live,114"), warnings[1])
        assertTrue(warnings[1].endsWith("\"Hot, really\""), warnings[1])
        val ctx = String(entries.getValue("trip_context.csv"), Charsets.UTF_8).split("\r\n")
        assertEquals("trip_id,drive_id," + WorkbookSheets.contextColumns.joinToString(","), ctx[0])
        assertTrue(ctx[1].startsWith("$id,${driveId(nov3, 60)},"), ctx[1])
        assertTrue(ctx[1].contains(",A/C,"), ctx[1])
        assertTrue(String(entries.getValue("README.md")).contains("warnings.csv"))
    }

    private fun weatherRow(id: Long, which: String, temp: Double) = WeatherEntity(
        tripId = id, which = which, provider = "Open-Meteo", api = "archive", lat = 44.8, lon = 20.4, hourUtcMs = nov3,
        temperatureC = temp, humidityPct = 70.0, precipitationMm = 0.0, weatherCode = 3, fetchedMs = nov3, status = "ok",
    )

    @Test fun perTripCsvFullRate() = runBlocking {
        val id = store.openTrip(nov3, 60, "Europe/Belgrade", report, "1.2.3")
        store.insertSamples(id, (0 until 10).map { Sample(nov3 + it * 100L, "18DAF10E", "rpm", 800.0 + it, null) })
        store.closeTrip(id, nov3 + 1_000, "engine_off", summary(1.0), emptyList(), false)
        val bos = ByteArrayOutputStream()
        manager.writeZip(bos, 0, Long.MAX_VALUE, null)
        val csv = String(zipEntries(bos.toByteArray()).getValue("trips/${driveId(nov3, 60)}_$id.csv"), Charsets.UTF_8)
        val lines = csv.split("\r\n").filter { it.isNotEmpty() }
        assertEquals("time_utc,time_local,source,key,label,value,unit,raw", lines[0])
        assertEquals(11, lines.size, "10 samples in, 10 rows out")
        assertEquals((0 until 10).map { 800.0 + it }, lines.drop(1).map { it.split(",")[5].toDouble() }, "no averaging")
        assertEquals("2026-11-03T07:00:00.000Z,2026-11-03 08:00:00.000,18DAF10E,rpm,Engine RPM,800.0,rpm,", lines[1])
    }

    @Test fun didSamplesInTripCsvNotInAllReadings() = runBlocking {
        val id = store.openTrip(nov3, 60, "Europe/Belgrade", report, "1.2.3")
        store.insertSamples(
            id,
            listOf(
                Sample(nov3, "18DAF10E", "speed", 30.0, null),
                Sample(nov3 + 100, "18DAF10E", "did_1234", null, "0A1B2C"),
                Sample(nov3 + 200, "18DAF128", "did_abcd", null, "FF00"),
            ),
        )
        store.closeTrip(id, nov3 + 1_000, "engine_off", summary(1.0), emptyList(), false)
        val zip = ByteArrayOutputStream()
        manager.writeZip(zip, 0, Long.MAX_VALUE, null)
        val csv = String(zipEntries(zip.toByteArray()).getValue("trips/${driveId(nov3, 60)}_$id.csv"), Charsets.UTF_8)
        assertTrue(csv.contains("18DAF10E,did_1234,,,,0A1B2C"), csv)
        assertTrue(csv.contains("18DAF128,did_abcd,,,,FF00"), csv)
        val bos = ByteArrayOutputStream()
        manager.writeWorkbook(bos, 0, Long.MAX_VALUE)
        val wb = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
        val header = wb.getSheet("All Readings").getRow(0).map { it.stringCellValue }
        assertEquals(listOf("trip_id", "drive_id", "time_local", "speed (km/h)"), header)
    }

    @Test fun phoneSensorReadingsGetUnitHeaders() = runBlocking {
        val id = store.openTrip(nov3, 60, "Europe/Belgrade", report, "1.2.3")
        store.insertSamples(
            id,
            listOf(
                Sample(nov3, "18DAF10E", "speed", 30.0, null),
                Sample(nov3, "PHONE", "phone_pressure", 101.3, null),
                Sample(nov3, "PHONE", "phone_accel_x", 0.25, null),
                Sample(nov3, "PHONE", "phone_lin_accel_max", 1.5, null),
                Sample(nov3, "PHONE", "phone_gyro_z", 2.0, null),
                Sample(nov3, "18DAF10E", "rpm", 800.0, null),
            ),
        )
        store.closeTrip(id, nov3 + 1_000, "engine_off", summary(1.0), emptyList(), false)
        val bos = ByteArrayOutputStream()
        manager.writeWorkbook(bos, 0, Long.MAX_VALUE)
        val wb = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
        val header = wb.getSheet("All Readings").getRow(0).map { it.stringCellValue }
        assertEquals(
            listOf(
                "trip_id", "drive_id", "time_local", "rpm (rpm)", "speed (km/h)",
                "phone_accel_x (m/s²)", "phone_gyro_z (deg/s)", "phone_lin_accel_max (m/s²)", "phone_pressure (kPa)",
            ),
            header,
        )
        val zip = ByteArrayOutputStream()
        manager.writeZip(zip, 0, Long.MAX_VALUE, null)
        val csv = String(zipEntries(zip.toByteArray()).getValue("trips/${driveId(nov3, 60)}_$id.csv"), Charsets.UTF_8)
        assertTrue(csv.contains("PHONE,phone_pressure,Phone barometer pressure,101.3,kPa,"), csv)
    }

    @Test fun rangeFiltersTrips() = runBlocking {
        val early = trip(nov3)
        val late = trip(nov20)
        val open = store.openTrip(nov20 + 60_000, 60, "Europe/Belgrade", report, "1.2.3") // never closed: not exported
        store.insertEvent(open, TripEvent(nov20 + 60_000, "trip_start", ""))
        val bos = ByteArrayOutputStream()
        manager.writeWorkbook(bos, nov20 - 1_000, nov20 + 86_400_000)
        val wb = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
        val summary = wb.getSheet("Trip Summary")
        assertEquals(1, summary.lastRowNum)
        assertEquals(late.toDouble(), summary.getRow(1).getCell(0).numericCellValue)
        val readingTrips = (1..wb.getSheet("All Readings").lastRowNum).map { wb.getSheet("All Readings").getRow(it).getCell(0).numericCellValue }
        assertTrue(readingTrips.isNotEmpty() && readingTrips.all { it == late.toDouble() })
        val eventTrips = (1..wb.getSheet("Events").lastRowNum).map { wb.getSheet("Events").getRow(it).getCell(0)?.numericCellValue }
        assertEquals(listOf(late.toDouble()), eventTrips, "events of other or unfinished trips are left out")
        assertTrue(early != late)
        assertEquals(5L, manager.estimateRows(nov20 - 1_000, nov20 + 86_400_000))
        // The preview counts closed trips by their start, like the export itself.
        assertEquals(ExportPreview(1, 5, nov20, nov20), manager.preview(nov20 - 1_000, nov20 + 86_400_000))
        assertEquals(ExportPreview(2, 10, nov3, nov20), manager.preview(0, Long.MAX_VALUE))
        assertEquals(ExportPreview(0, 0, null, null), manager.preview(nov20 + 1, Long.MAX_VALUE))
    }

    @Test fun splitRangesCutAtTripStartsUnderTheRowLimit() {
        fun t(id: Long, startS: Long, seconds: Long) = TripInfo(id, startS * 1000, (startS + seconds) * 1000, 60, "engine_off")
        val trips = listOf(t(1, 100, 30), t(2, 200, 30), t(3, 300, 50), t(4, 400, 500), t(5, 1000, 10))
        // 30 + 30 fit in 100 rows, 50 more do not; the 500-row trip is over the limit and gets a file of its own.
        assertEquals(
            listOf(0L to 300_000L, 300_000L to 400_000L, 400_000L to 1_000_000L, 1_000_000L to Long.MAX_VALUE),
            ExportManager.splitRanges(trips, 0, Long.MAX_VALUE, maxRows = 100),
        )
        // Everything fits: one range, the whole request.
        assertEquals(listOf(5L to 9_999_999L), ExportManager.splitRanges(trips, 5, 9_999_999, maxRows = 10_000))
        assertTrue(ExportManager.splitRanges(emptyList(), 0, Long.MAX_VALUE, maxRows = 100).isEmpty())
        // Unsorted input and two trips starting in the same millisecond never give an empty or overlapping range.
        val same = listOf(t(2, 100, 80), t(1, 100, 80), t(3, 50, 80))
        assertEquals(listOf(0L to 100_000L, 100_000L to 500_000L), ExportManager.splitRanges(same, 0, 500_000, maxRows = 100))
        // The first trips share a start: no cut before them (that range would hold no trip).
        assertEquals(listOf(0L to 500_000L), ExportManager.splitRanges(listOf(t(1, 100, 80), t(2, 100, 80)), 0, 500_000, maxRows = 100))
        // A short and a long trip sharing a start count together when the cut is decided.
        assertEquals(
            listOf(0L to 100_000L, 100_000L to 500_000L),
            ExportManager.splitRanges(listOf(t(1, 50, 80), t(2, 100, 10), t(3, 100, 80)), 0, 500_000, maxRows = 100),
        )
    }

    @Test fun partsKeepATripsLateEvents() = runBlocking {
        val a = trip(nov3)
        trip(nov20)
        // Written long after the trip, with its id (a summary refresh that failed, for example).
        store.insertEvent(a, TripEvent(nov20 + 3_600_000, "summary_refresh_failed", "x"))
        val (from, to) = manager.smallFileRanges(0, Long.MAX_VALUE, maxRows = 5).first()
        fun lateEvents(tripEventsToMs: Long): Int {
            val bos = ByteArrayOutputStream()
            runBlocking { manager.writeWorkbook(bos, from, to, tripEventsToMs) }
            val events = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray())).getSheet("Events")
            return (1..events.lastRowNum).count { r -> (0 until events.getRow(r).lastCellNum).any { events.getRow(r).getCell(it)?.toString() == "summary_refresh_failed" } }
        }
        assertEquals(0, lateEvents(to), "without the overall end the part cannot see it")
        assertEquals(1, lateEvents(Long.MAX_VALUE))
    }

    @Test fun smallFileRangesCoverEveryTripOnce() = runBlocking {
        val a = trip(nov3)
        val b = trip(nov20)
        val ranges = manager.smallFileRanges(0, Long.MAX_VALUE, maxRows = 5)
        assertEquals(listOf(0L to nov20, nov20 to Long.MAX_VALUE), ranges)
        val ids = ranges.map { (from, to) ->
            val bos = ByteArrayOutputStream()
            manager.writeWorkbook(bos, from, to)
            val summary = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray())).getSheet("Trip Summary")
            (1..summary.lastRowNum).map { summary.getRow(it).getCell(0).numericCellValue.toLong() }
        }
        assertEquals(listOf(listOf(a), listOf(b)), ids)
    }

    @Test fun monthRangesSplitAtLocalMonth() {
        val zone = ZoneId.of("Europe/Belgrade")
        val from = Instant.parse("2026-10-15T00:00:00Z").toEpochMilli()
        val to = Instant.parse("2026-12-10T00:00:00Z").toEpochMilli()
        val nov1Local = Instant.parse("2026-10-31T23:00:00Z").toEpochMilli() // CET (+1) after the October DST change
        val dec1Local = Instant.parse("2026-11-30T23:00:00Z").toEpochMilli()
        assertEquals(listOf(from to nov1Local, nov1Local to dec1Local, dec1Local to to), manager.monthRanges(from, to, zone))
        val utc = manager.monthRanges(from, to, ZoneId.of("UTC"))
        assertEquals(Instant.parse("2026-11-01T00:00:00Z").toEpochMilli(), utc[0].second)
        assertTrue(manager.monthRanges(to, to, zone).isEmpty())
    }

    @Test fun zipHasFuelUpsCsv() = runBlocking {
        trip(nov3)
        // Fill-ups outside the exported range still appear; economy sits on the full fill that closes the tank.
        store.fills += FillUp(1, nov3 - 86_400_000L * 40, 60, 30.0, 40.0, true, 1_000.0, "typed", null)
        store.fills += FillUp(2, nov20, 120, 4.0, null, true, 1_100.0, "car", "Shell, \"super\"")
        val bos = ByteArrayOutputStream()
        manager.writeZip(bos, nov3 - 1000, nov3 + 1000, null)
        val csv = String(zipEntries(bos.toByteArray()).getValue("fuel_ups.csv"), Charsets.UTF_8).trim().lines()
        assertEquals(WorkbookSheets.fuelUpsHeader.joinToString(","), csv[0])
        assertEquals(3, csv.size)
        assertTrue(csv[1].startsWith("2026-09-24 "), csv[1])
        assertTrue(csv[1].endsWith(",30.0,40.0,true,1000.0,typed,,"), csv[1])
        assertTrue(csv[2].startsWith("2026-11-20 09:00:00.000,4.0,,true,1100.0,car,4.0,"), csv[2])
        assertTrue(csv[2].endsWith("\"Shell, \"\"super\"\"\""), csv[2])
        val wb = ByteArrayOutputStream().also { manager.writeWorkbook(it, nov3 - 1000, nov3 + 1000) }
        val sheet = XSSFWorkbook(ByteArrayInputStream(wb.toByteArray())).getSheet("Fuel-ups")
        assertEquals(2, sheet.lastRowNum)
    }

    @Test fun tripCsvDecodedRowHasUnit() = runBlocking {
        val id = store.openTrip(nov3, 60, "Europe/Belgrade", report, "1.2.3")
        store.insertSamples(id, listOf(Sample(nov3 + 100, "decoded", "cvt_ratio", 2.5, null)))
        store.closeTrip(id, nov3 + 5_000, "engine_off", summary(5.0), emptyList(), false)
        val bos = ByteArrayOutputStream()
        manager.writeZip(bos, 0, Long.MAX_VALUE, null)
        val csv = String(zipEntries(bos.toByteArray()).getValue("trips/${driveId(nov3, 60)}_$id.csv"), Charsets.UTF_8)
        val row = csv.lines().first { "cvt_ratio" in it }
        assertTrue(row.contains(",decoded,cvt_ratio,CVT ratio (drive / driven),2.5,ratio,"), row)
    }
}
