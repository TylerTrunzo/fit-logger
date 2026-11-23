package com.fitlogger.obd.export

import com.fitlogger.obd.warn.Warning
import com.fitlogger.obd.weather.WeatherHour

/**
 * What surrounds a trip rather than being read from the car: weather at its start and end hour (external model data),
 * the owner's [tags] (already in display order) and [note], and the trip's [warnings]. Empty parts are null or empty.
 */
data class TripContext(
    val weatherStart: WeatherHour?,
    val weatherEnd: WeatherHour?,
    val weatherProvider: String?,
    val tags: List<String>,
    val note: String?,
    val warnings: List<Warning>,
) {
    companion object {
        val EMPTY = TripContext(null, null, null, emptyList(), null, emptyList())
    }
}
