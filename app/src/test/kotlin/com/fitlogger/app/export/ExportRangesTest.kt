package com.fitlogger.app.export

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class ExportRangesTest {
    private val zone = ZoneId.of("Europe/Rome")
    private fun ms(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private fun day(text: String) = LocalDate.parse(text)

    @Test fun bothDaysAreIncludedInFull() {
        val r = ExportRanges.days(day("2026-12-27"), day("2026-12-30"), zone)
        assertEquals(ms("2026-12-27T00:00:00"), r.fromMs)
        assertEquals(ms("2026-12-31T00:00:00"), r.toMs)
        assertTrue(r.holds(ms("2026-12-27T00:00:00")) && r.holds(ms("2026-12-30T23:59:59")))
        assertFalse(r.holds(ms("2026-12-26T23:59:59")) || r.holds(ms("2026-12-31T00:00:00")))
    }

    @Test fun aTripBelongsToTheDayItStartedEvenWhenItEndsTheNextDay() {
        // Started 23:25 on the 30th, ended 01:08 on the 31st: chosen by its start alone.
        val start = ms("2026-12-30T23:25:22")
        assertTrue(ExportRanges.days(day("2026-12-30"), day("2026-12-30"), zone).holds(start))
        assertFalse(ExportRanges.days(day("2026-12-31"), day("2026-12-31"), zone).holds(start))
    }

    @Test fun oneDayAndReversedDays() {
        val one = ExportRanges.days(day("2026-12-30"), day("2026-12-30"), zone)
        assertEquals(86_400_000L, one.toMs - one.fromMs)
        // "To" before "From": the two are swapped, never an empty range.
        assertEquals(ExportRanges.days(day("2026-12-27"), day("2026-12-30"), zone), ExportRanges.days(day("2026-12-30"), day("2026-12-27"), zone))
    }

    @Test fun aDayWithAClockChangeIsStillOneWholeDay() {
        val r = ExportRanges.days(day("2026-10-25"), day("2026-10-25"), zone) // 25 hours long in Rome
        assertEquals(25 * 3_600_000L, r.toMs - r.fromMs)
    }

    @Test fun lastSevenDaysCountsToday() {
        val r = ExportRanges.lastDays(7, day("2026-12-31"), zone)
        assertEquals(ExportRanges.days(day("2026-12-25"), day("2026-12-31"), zone), r)
    }

    @Test fun sinceLastExportStartsJustAfterTheNewestExportedTrip() {
        val last = ms("2026-12-30T12:43:03")
        val r = ExportRanges.since(last)
        assertFalse(r.holds(last), "the trip already exported is left out")
        assertTrue(r.holds(last + 1) && r.holds(ms("2027-06-01T00:00:00")))
        assertEquals(ExportRange(0, Long.MAX_VALUE), ExportRanges.ALL)
    }

    @Test fun newestExportedTripOnlyMovesForward() {
        assertEquals(500L, ExportRanges.newestExported(stored = null, exported = 500L, skipped = 0))
        assertEquals(900L, ExportRanges.newestExported(stored = 500L, exported = 900L, skipped = 0))
        // Re-exporting an old month must not make the next "since last export" repeat everything after it.
        assertEquals(900L, ExportRanges.newestExported(stored = 900L, exported = 500L, skipped = 0))
        assertEquals(900L, ExportRanges.newestExported(stored = 900L, exported = null, skipped = 0))
        assertEquals(null, ExportRanges.newestExported(stored = null, exported = null, skipped = 0))
    }

    @Test fun exportingALaterWindowDoesNotHideTheTripsSkippedBeforeIt() {
        // Marker on 1 Dec, then "Last 7 days" exported on 31 Dec with 12 trips in between never exported:
        // the marker stays, so "Since last export" still offers those 12.
        assertEquals(100L, ExportRanges.newestExported(stored = 100L, exported = 900L, skipped = 12))
        // The first export ever sets the starting point whatever it held.
        assertEquals(900L, ExportRanges.newestExported(stored = null, exported = 900L, skipped = 12))
    }

    @Test fun whatTheScreenShowsIsWhatIsExported() {
        val today = day("2026-12-31")
        val all = ExportChoice.all(firstTripDay = day("2026-12-12"), today = today)
        assertEquals(ExportRanges.ALL, all.range)
        assertEquals(day("2026-12-12") to today, all.fromDay to all.toDay)
        assertEquals(today, ExportChoice.all(firstTripDay = null, today = today).fromDay)

        val week = ExportChoice.lastDays(7, today, zone)
        assertEquals(ExportRanges.days(day("2026-12-25"), today, zone), week.range)
        assertEquals(day("2026-12-25") to today, week.fromDay to week.toDay)
        assertEquals(null, week.sinceMs)

        // Days picked the wrong way round are swapped on screen and in the range alike.
        val picked = ExportChoice.days(day("2026-12-30"), day("2026-12-27"), zone)
        assertEquals(day("2026-12-27") to day("2026-12-30"), picked.fromDay to picked.toDay)
        assertEquals(ExportRanges.days(day("2026-12-27"), day("2026-12-30"), zone), picked.range)

        val last = ms("2026-12-30T12:43:03")
        val since = ExportChoice.since(last, today, zone)
        assertEquals(ExportRanges.since(last), since.range)
        assertEquals(day("2026-12-30") to today, since.fromDay to since.toDay)
        assertEquals(last, since.sinceMs)
    }

    @Test fun theScreenOpensOnTheTripsNotExportedYet() {
        val today = day("2026-12-31")
        val first = day("2026-12-12")
        val last = ms("2026-12-30T12:43:03")
        assertEquals(ExportChoice.since(last, today, zone), ExportChoice.initial(last, newTrips = 3, first, today, zone))
        // Nothing new since the last export, or no export yet: everything.
        assertEquals(ExportChoice.all(first, today), ExportChoice.initial(last, newTrips = 0, first, today, zone))
        assertEquals(ExportChoice.all(first, today), ExportChoice.initial(null, newTrips = 0, first, today, zone))
    }

    @Test fun previewLine() {
        assertEquals("No trips in this range.", ExportPreview(0, 0, null, null).text())
        assertEquals("1 trip · 45 s · about 45 rows", ExportPreview(1, 45, 1, 1).text())
        assertEquals("22 trips · 13 h 10 min · about 47,400 rows", ExportPreview(22, 47_400, 1, 2).text())
        assertEquals("3 trips · 12 min · about 720 rows", ExportPreview(3, 720, 1, 2).text())
    }
}
