package com.fitlogger.obd.weather

import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OpenMeteoTest {
    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResource("/weather/$name.json")) { "missing fixture $name" }.readText()

    private fun ms(h: Int, min: Int = 0, sec: Int = 0): Long =
        LocalDate.of(2026, 1, 15).atTime(h, min, sec).toInstant(ZoneOffset.UTC).toEpochMilli()

    @Test fun roundsToHundredth() {
        assertEquals(43.13, OpenMeteo.round(43.12567), 0.0)
        assertEquals(-79.0, OpenMeteo.round(-79.0049), 0.0)
    }

    @Test fun urlHasRoundedCoordsAndGmt() {
        val url = OpenMeteo.url(WeatherApi.FORECAST, 43.12567, -79.0049, LocalDate.of(2026, 1, 15))
        assertEquals(
            "https://api.open-meteo.com/v1/forecast?latitude=43.13&longitude=-79.0" +
                "&start_date=2026-01-15&end_date=2026-01-15" +
                "&hourly=temperature_2m,relative_humidity_2m,precipitation,weather_code&timezone=GMT",
            url,
        )
        val archive = OpenMeteo.url(WeatherApi.ARCHIVE, 45.5, -73.6, LocalDate.of(2026, 1, 15))
        assertEquals(true, archive.startsWith("https://archive-api.open-meteo.com/v1/archive?latitude=45.5&longitude=-73.6&"))
    }

    @Test fun apiForAge() {
        val now = 100L * 86_400_000L
        assertEquals(WeatherApi.FORECAST, OpenMeteo.apiFor(now - 59L * 86_400_000L, now))
        assertEquals(WeatherApi.FORECAST, OpenMeteo.apiFor(now - 60L * 86_400_000L, now))
        assertEquals(WeatherApi.ARCHIVE, OpenMeteo.apiFor(now - 61L * 86_400_000L, now))
    }

    @Test fun parsesHour() {
        for (name in listOf("forecast", "archive")) {
            val h = checkNotNull(OpenMeteo.parse(fixture(name), ms(5, 42, 17)))
            assertEquals(ms(5), h.hourUtcMs)
            assertEquals(-6.5, h.temperatureC!!, 1e-9)
            assertEquals(75.0, h.humidityPct!!, 1e-9)
            assertEquals(0.2, h.precipitationMm!!, 1e-9)
            assertEquals(3, h.weatherCode)
        }
    }

    @Test fun missingHourNull() {
        val otherDay = LocalDate.of(2026, 1, 16).atTime(5, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertNull(OpenMeteo.parse(fixture("forecast"), otherDay))
        assertNull(OpenMeteo.parse("not json", ms(5)))
        assertNull(OpenMeteo.parse("""{"error":true,"reason":"bad"}""", ms(5)))
    }

    @Test fun nullValuesStayNull() {
        val last = checkNotNull(OpenMeteo.parse(fixture("archive"), ms(23)))
        assertEquals(WeatherHour(ms(23), null, null, null, null), last)
        val partial = checkNotNull(OpenMeteo.parse(fixture("archive"), ms(10)))
        assertNull(partial.weatherCode)
        assertNotNull(partial.temperatureC)
    }
}
