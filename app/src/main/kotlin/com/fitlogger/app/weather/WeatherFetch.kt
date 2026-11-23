package com.fitlogger.app.weather

import com.fitlogger.app.data.TripStore
import com.fitlogger.app.data.WeatherEntity
import com.fitlogger.obd.weather.OpenMeteo
import com.fitlogger.obd.weather.WeatherApi
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.time.ZoneOffset

/** True only for an `https` URL on one of the two [WeatherApi] hosts (no user-info, default port). */
fun isAllowedWeatherUrl(url: String): Boolean {
    val uri = try {
        URI(url)
    } catch (e: java.net.URISyntaxException) {
        return false
    }
    return uri.scheme == "https" && uri.userInfo == null && uri.port == -1 && WeatherApi.entries.any { it.host == uri.host }
}

/** GET [url] with 15 s timeouts; refuses anything but an https weather-host URL. Blocking: not on the main thread. */
fun weatherHttpGet(url: String): String {
    if (!isAllowedWeatherUrl(url)) throw IOException("refusing to contact a non-weather host")
    val conn = URL(url).openConnection() as HttpURLConnection
    try {
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.instanceFollowRedirects = false
        conn.requestMethod = "GET"
        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
        return conn.inputStream.bufferedReader().use { it.readText() }
    } finally {
        conn.disconnect()
    }
}

private const val TIMEOUT_MS = 15_000
private const val BATCH = 50
private const val PROVIDER = "Open-Meteo"

/**
 * Fills in weather for closed trips that have none: the hour of the trip's start at its first GPS fix, and the hour
 * of its end at its last. Only rounded coordinates and a date leave the phone ([OpenMeteo.url]). Blocking.
 *
 * A trip with no GPS fix gets `no_location` rows and is not retried. Any failure (HTTP, unreadable or incomplete
 * response) stores nothing for that trip, so the next run retries it; it never stops the other trips.
 */
class WeatherFetch(
    private val store: TripStore,
    private val http: (String) -> String,
    private val clock: () -> Long,
    private val onError: (tripId: Long, e: Exception) -> Unit = { _, _ -> },
) {
    /** Trips that failed in the last [runOnce]. */
    var failed = 0
        private set

    /** Returns how many trips were completed (fetched or marked `no_location`). */
    fun runOnce(): Int {
        failed = 0
        var done = 0
        for (id in store.tripsNeedingWeather(BATCH)) {
            try {
                if (fetchTrip(id)) done++
            } catch (e: Exception) {
                failed++
                onError(id, e)
            }
        }
        return done
    }

    private fun fetchTrip(id: Long): Boolean {
        val startMs = store.tripStartMs(id) ?: return false
        val endMs = store.tripEndMs(id) ?: return false
        val now = clock()
        val fix = store.firstLastFix(id)
        if (fix == null) {
            store.insertWeather(listOf(
                noLocation(id, "start", startMs, now), noLocation(id, "end", endMs, now),
            ))
            return true
        }
        val rows = listOf(
            fetchHour(id, "start", startMs, fix.first, now),
            fetchHour(id, "end", endMs, fix.second, now),
        )
        store.insertWeather(rows)
        return true
    }

    private fun fetchHour(id: Long, which: String, atMs: Long, at: Pair<Double, Double>, now: Long): WeatherEntity {
        val api = OpenMeteo.apiFor(atMs, now)
        val day = Instant.ofEpochMilli(atMs).atZone(ZoneOffset.UTC).toLocalDate()
        val hour = OpenMeteo.parse(http(OpenMeteo.url(api, at.first, at.second, day)), atMs)
            ?: throw IOException("no $which hour in the response")
        return WeatherEntity(
            tripId = id, which = which, provider = PROVIDER, api = api.name.lowercase(),
            lat = OpenMeteo.round(at.first), lon = OpenMeteo.round(at.second), hourUtcMs = hour.hourUtcMs,
            temperatureC = hour.temperatureC, humidityPct = hour.humidityPct, precipitationMm = hour.precipitationMm,
            weatherCode = hour.weatherCode, fetchedMs = now, status = "ok",
        )
    }

    private fun noLocation(id: Long, which: String, atMs: Long, now: Long) = WeatherEntity(
        tripId = id, which = which, provider = PROVIDER, api = OpenMeteo.apiFor(atMs, now).name.lowercase(),
        lat = null, lon = null, hourUtcMs = null, temperatureC = null, humidityPct = null, precipitationMm = null,
        weatherCode = null, fetchedMs = now, status = "no_location",
    )
}
