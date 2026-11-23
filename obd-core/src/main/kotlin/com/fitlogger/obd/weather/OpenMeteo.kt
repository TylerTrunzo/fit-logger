package com.fitlogger.obd.weather

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/** The two Open-Meteo hosts the app may contact: recent trips use the forecast API, older ones the archive. */
enum class WeatherApi(val host: String, val path: String) {
    FORECAST("api.open-meteo.com", "/v1/forecast"),
    ARCHIVE("archive-api.open-meteo.com", "/v1/archive"),
}

/** One hour of weather at the trip location; a value the API did not supply is null, never 0. */
data class WeatherHour(
    val hourUtcMs: Long,
    val temperatureC: Double?,
    val humidityPct: Double?,
    val precipitationMm: Double?,
    val weatherCode: Int?,
)

object OpenMeteo {
    private const val DAY_MS = 86_400_000L
    private const val HOUR_MS = 3_600_000L
    private const val FORECAST_MAX_AGE_DAYS = 60L
    private const val HOURLY = "temperature_2m,relative_humidity_2m,precipitation,weather_code"

    /** Rounds a coordinate to 0.01 degrees (about 1 km) so the request never carries a precise location. */
    fun round(deg: Double): Double = Math.round(deg * 100.0) / 100.0

    /** FORECAST for trips at most 60 days old (it keeps ~3 months of past data), ARCHIVE for older ones. */
    fun apiFor(tripStartMs: Long, nowMs: Long): WeatherApi =
        if (nowMs - tripStartMs <= FORECAST_MAX_AGE_DAYS * DAY_MS) WeatherApi.FORECAST else WeatherApi.ARCHIVE

    fun url(api: WeatherApi, lat: Double, lon: Double, dayUtc: LocalDate): String =
        "https://${api.host}${api.path}?latitude=${round(lat)}&longitude=${round(lon)}" +
            "&start_date=$dayUtc&end_date=$dayUtc&hourly=$HOURLY&timezone=GMT"

    /** The hour containing [hourUtcMs] from a response requested with `timezone=GMT`, or null if absent/unparseable. */
    fun parse(json: String, hourUtcMs: Long): WeatherHour? {
        val hourly = try {
            (Json.parseToJsonElement(json) as? JsonObject)?.get("hourly") as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: return null
        val times = hourly["time"] as? JsonArray ?: return null
        val hourStart = Math.floorDiv(hourUtcMs, HOUR_MS) * HOUR_MS
        val idx = times.indexOfFirst { epochMs(it) == hourStart }
        if (idx < 0) return null
        fun number(key: String): Double? = ((hourly[key] as? JsonArray)?.getOrNull(idx) as? JsonPrimitive)?.doubleOrNull
        return WeatherHour(
            hourUtcMs = hourStart,
            temperatureC = number("temperature_2m"),
            humidityPct = number("relative_humidity_2m"),
            precipitationMm = number("precipitation"),
            weatherCode = ((hourly["weather_code"] as? JsonArray)?.getOrNull(idx) as? JsonPrimitive)?.intOrNull,
        )
    }

    private fun epochMs(e: JsonElement): Long? {
        if (e is JsonNull || e !is JsonPrimitive || !e.isString) return null
        return try {
            LocalDateTime.parse(e.content).toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (ex: java.time.format.DateTimeParseException) {
            null
        }
    }
}
