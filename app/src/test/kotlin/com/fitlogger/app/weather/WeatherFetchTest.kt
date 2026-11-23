package com.fitlogger.app.weather

import com.fitlogger.app.data.FakeTripStore
import com.fitlogger.app.data.WeatherEntity
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.record.Sample
import com.fitlogger.obd.record.TripSummary
import com.fitlogger.obd.weather.WeatherApi
import java.io.File
import java.io.IOException
import java.net.URI
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WeatherFetchTest {
    // The Task 13 fixture (hand-written, hourly 2026-01-15 UTC), shared from obd-core's test resources.
    private val body = File("../obd-core/src/test/resources/weather/forecast.json").readText()

    private val startMs = Instant.parse("2026-01-15T05:20:00Z").toEpochMilli()
    private val endMs = Instant.parse("2026-01-15T06:40:00Z").toEpochMilli()
    private val nowMs = Instant.parse("2026-01-16T00:00:00Z").toEpochMilli()

    private val store = FakeTripStore()
    private val urls = mutableListOf<String>()
    private var failure: IOException? = null
    private val http: (String) -> String = {
        urls += it
        failure?.let { throw it }
        body
    }

    private val emptyReport = DiscoveryReport(emptyMap(), emptyList(), null, false, null)

    private fun closedTrip(withGps: Boolean = true, start: Long = startMs, end: Long = endMs): Long {
        val id = store.openTrip(start, 0, "UTC", emptyReport, "t")
        if (withGps) {
            store.insertSamples(id, listOf(
                Sample(start + 1_000, "GPS", "gps_lat", 45.5012, null), Sample(start + 1_000, "GPS", "gps_lon", -73.6049, null),
                Sample(end - 1_000, "GPS", "gps_lat", 45.6321, null), Sample(end - 1_000, "GPS", "gps_lon", -73.5123, null),
            ))
        }
        store.closeTrip(id, end, "ignition_off", TripSummary(LinkedHashMap(), LinkedHashMap()), emptyList(), false)
        return id
    }

    private fun fetch() = WeatherFetch(store, http, { nowMs })

    @Test fun fetchesStartAndEnd() {
        val id = closedTrip()
        assertEquals(1, fetch().runOnce())
        val rows = store.weather.filter { it.tripId == id }.sortedBy { it.which }
        assertEquals(listOf("end", "start"), rows.map { it.which })
        val start = rows.single { it.which == "start" }
        assertEquals("ok", start.status)
        assertEquals("Open-Meteo", start.provider)
        assertEquals("forecast", start.api)
        assertEquals(45.5, start.lat)
        assertEquals(-73.6, start.lon)
        assertEquals(Instant.parse("2026-01-15T05:00:00Z").toEpochMilli(), start.hourUtcMs)
        assertEquals(-6.5, start.temperatureC)
        assertEquals(75.0, start.humidityPct)
        assertEquals(0.2, start.precipitationMm)
        assertEquals(3, start.weatherCode)
        assertEquals(nowMs, start.fetchedMs)
        val end = rows.single { it.which == "end" }
        assertEquals(45.63, end.lat)
        assertEquals(-73.51, end.lon)
        assertEquals(Instant.parse("2026-01-15T06:00:00Z").toEpochMilli(), end.hourUtcMs)
        assertEquals(-6.2, end.temperatureC)
        assertEquals(2, urls.size)
    }

    @Test fun tripWithoutGpsMarkedNoLocation() {
        val id = closedTrip(withGps = false)
        assertEquals(1, fetch().runOnce())
        val rows = store.weather.filter { it.tripId == id }
        assertEquals(listOf("end", "start"), rows.map { it.which }.sorted())
        assertTrue(rows.all { it.status == "no_location" && it.lat == null && it.lon == null && it.temperatureC == null })
        assertTrue(urls.isEmpty())
        // Not retried: a second run finds nothing to do.
        assertEquals(0, fetch().runOnce())
    }

    @Test fun httpErrorStoresNothing() {
        closedTrip()
        failure = WeatherHttpException(500)
        val f = fetch()
        assertEquals(0, f.runOnce())
        assertTrue(store.weather.isEmpty())
        assertEquals(1, f.failed)
        // Retried on the next run.
        failure = null
        assertEquals(1, fetch().runOnce())
        assertEquals(2, store.weather.size)
    }

    @Test fun noDataForHourStoresError() {
        val id = closedTrip()
        val other: (String) -> String = { urls += it; body.replace("2026-01-15", "2026-01-14") }
        val f = WeatherFetch(store, other, { nowMs })
        assertEquals(0, f.runOnce())
        assertEquals(0, f.failed)
        val rows = store.weather.filter { it.tripId == id }
        assertEquals(listOf("end", "start"), rows.map { it.which }.sorted())
        assertTrue(rows.all { it.status == "error" && it.temperatureC == null && it.fetchedMs == nowMs })
        assertEquals(45.5, rows.single { it.which == "start" }.lat)
        // Not asked again straight away.
        urls.clear()
        assertEquals(0, fetch().runOnce())
        assertTrue(urls.isEmpty())
    }

    @Test fun http4xxStoresError() {
        val id = closedTrip()
        failure = WeatherHttpException(400)
        val f = fetch()
        f.runOnce()
        assertEquals(0, f.failed)
        assertEquals(listOf("error", "error"), store.weather.filter { it.tripId == id }.map { it.status })
    }

    @Test fun http5xxStoresNothingAndSignalsRetry() {
        closedTrip()
        failure = WeatherHttpException(503)
        val f = fetch()
        f.runOnce()
        assertEquals(1, f.failed)
        assertTrue(store.weather.isEmpty())
    }

    @Test fun http408And429StoreNothingAndSignalRetry() {
        for (code in listOf(408, 429)) {
            closedTrip()
            failure = WeatherHttpException(code)
            val f = fetch()
            f.runOnce()
            assertTrue(f.failed >= 1, "HTTP $code is transient")
            assertTrue(store.weather.isEmpty(), "HTTP $code stores nothing")
        }
    }

    @Test fun ioErrorSignalsRetry() {
        closedTrip()
        failure = java.net.SocketTimeoutException("timeout")
        val f = fetch()
        f.runOnce()
        assertEquals(1, f.failed)
        assertTrue(store.weather.isEmpty())
    }

    @Test fun errorRowsOlderThanSevenDaysAreFetchedAgain() {
        val old = closedTrip()
        val fresh = closedTrip()
        val day = 86_400_000L
        fun err(id: Long, fetched: Long) = listOf("start", "end").map {
            WeatherEntity(tripId = id, which = it, provider = "Open-Meteo", api = "forecast", lat = null, lon = null,
                hourUtcMs = null, temperatureC = null, humidityPct = null, precipitationMm = null, weatherCode = null,
                fetchedMs = fetched, status = "error")
        }
        store.insertWeather(err(old, nowMs - 8 * day) + err(fresh, nowMs - 6 * day))
        assertEquals(listOf(old), store.tripsNeedingWeather(10, nowMs - 7 * day))
        assertEquals(1, fetch().runOnce())
        // The new fetch replaced the old error rows.
        assertEquals(listOf("ok", "ok"), store.weather.filter { it.tripId == old }.map { it.status })
        assertEquals(listOf("error", "error"), store.weather.filter { it.tripId == fresh }.map { it.status })
    }

    @Test fun oneFailingTripDoesNotStopTheOthers() {
        val bad = closedTrip()
        val good = closedTrip()
        val failing: (String) -> String = { if (urls.isEmpty()) { urls += it; throw WeatherHttpException(500) } else { urls += it; body } }
        // First request belongs to the newest trip; whichever fails, the other still completes.
        assertEquals(1, WeatherFetch(store, failing, { nowMs }).runOnce())
        assertEquals(1, store.weather.map { it.tripId }.distinct().size)
        assertTrue(bad != good)
    }

    @Test fun openTripsAreNotFetched() {
        store.openTrip(startMs, 0, "UTC", emptyReport, "t")
        assertEquals(0, fetch().runOnce())
        assertTrue(urls.isEmpty())
    }

    @Test fun onlyKnownHostsRequested() {
        closedTrip()
        // An old trip goes to the archive host.
        closedTrip(start = nowMs - 100L * 86_400_000L, end = nowMs - 100L * 86_400_000L + 600_000L)
        fetch().runOnce()
        assertTrue(urls.isNotEmpty())
        val hosts = WeatherApi.entries.map { it.host }.toSet()
        for (u in urls) {
            val uri = URI(u)
            assertEquals("https", uri.scheme)
            assertTrue(uri.host in hosts, u)
            // Only rounded coordinates and dates: nothing else in the query.
            val keys = uri.query.split('&').map { it.substringBefore('=') }.toSet()
            assertEquals(setOf("latitude", "longitude", "start_date", "end_date", "hourly", "timezone"), keys)
            assertTrue(Regex("latitude=-?\\d+\\.\\d{1,2}&longitude=-?\\d+\\.\\d{1,2}&").containsMatchIn(u), u)
        }
        assertTrue(urls.any { URI(it).host == WeatherApi.ARCHIVE.host })
        assertTrue(urls.any { URI(it).host == WeatherApi.FORECAST.host })
    }

    @Test fun urlGuardAllowsOnlyHttpsWeatherHosts() {
        assertTrue(isAllowedWeatherUrl("https://api.open-meteo.com/v1/forecast?latitude=1"))
        assertTrue(isAllowedWeatherUrl("https://archive-api.open-meteo.com/v1/archive?latitude=1"))
        assertFalse(isAllowedWeatherUrl("http://api.open-meteo.com/v1/forecast?latitude=1"))
        assertFalse(isAllowedWeatherUrl("https://example.com/v1/forecast"))
        assertFalse(isAllowedWeatherUrl("https://api.open-meteo.com.evil.test/v1/forecast"))
        assertFalse(isAllowedWeatherUrl("https://user@evil.test@api.open-meteo.com/v1/forecast"))
        assertFalse(isAllowedWeatherUrl("not a url"))
    }

    @Test fun tripsNeedingWeatherSkipsDone() {
        val a = closedTrip()
        val b = closedTrip()
        fetch().runOnce()
        assertEquals(emptyList<Long>(), store.tripsNeedingWeather(10, 0))
        assertNull(store.firstLastFix(999))
        assertTrue(a != b)
    }
}
