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

/** A non-200 answer from the weather host. 4xx will not clear by itself, except 408 and 429; 5xx may. */
class WeatherHttpException(val code: Int) : IOException("HTTP $code")

/** The response had no usable data for the wanted hour: asking again will not help. */
private class NoDataException(message: String) : IOException(message)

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
        if (code != HttpURLConnection.HTTP_OK) throw WeatherHttpException(code)
        return conn.inputStream.bufferedReader().use { it.readText() }
    } finally {
        conn.disconnect()
    }
}

private const val TIMEOUT_MS = 15_000
private const val BATCH = 50
private const val RETRY_ERRORS_AFTER_MS = 7L * 86_400_000L
private const val PROVIDER = "Open-Meteo"

/** Request timeout and too many requests: they clear by themselves, so they are retried like 5xx. */
private val TRANSIENT_4XX = setOf(408, 429)

/**
 * Fills in weather for closed trips that have none: the hour of the trip's start at its first GPS fix, and the hour
 * of its end at its last. Only rounded coordinates and a date leave the phone ([OpenMeteo.url]). Blocking.
 *
 * A trip with no GPS fix gets `no_location` rows and is not retried. A failure that will not clear (HTTP 4xx other
 * than 408 and 429, or no data for the wanted hour) stores `error` rows, which make the trip eligible again only after
 * 7 days. A transient failure (IOException, HTTP 5xx, 408 or 429) stores nothing and is counted in [failed] so the
 * caller can retry. No failure stops the other trips.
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
        for (id in store.tripsNeedingWeather(BATCH, clock() - RETRY_ERRORS_AFTER_MS)) {
            try {
                if (fetchTrip(id)) done++
            } catch (e: Exception) {
                onError(id, e)
                if (isPermanent(e)) {
                    try {
                        storeError(id)
                    } catch (e2: Exception) {
                        failed++
                    }
                } else {
                    failed++
                }
            }
        }
        return done
    }

    private fun isPermanent(e: Exception) =
        e is NoDataException || (e is WeatherHttpException && e.code in 400..499 && e.code !in TRANSIENT_4XX)

    /** Marks both ends `error` (with the rounded fix when there is one) so the trip is not asked for again for a week. */
    private fun storeError(id: Long) {
        val startMs = store.tripStartMs(id) ?: return
        val endMs = store.tripEndMs(id) ?: return
        val now = clock()
        val fix = store.firstLastFix(id)
        fun row(which: String, atMs: Long, at: Pair<Double, Double>?) = WeatherEntity(
            tripId = id, which = which, provider = PROVIDER, api = OpenMeteo.apiFor(atMs, now).name.lowercase(),
            lat = at?.let { OpenMeteo.round(it.first) }, lon = at?.let { OpenMeteo.round(it.second) },
            hourUtcMs = Math.floorDiv(atMs, 3_600_000L) * 3_600_000L, temperatureC = null, humidityPct = null,
            precipitationMm = null, weatherCode = null, fetchedMs = now, status = "error",
        )
        store.insertWeather(listOf(row("start", startMs, fix?.first), row("end", endMs, fix?.second)))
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
            ?: throw NoDataException("no $which hour in the response")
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
