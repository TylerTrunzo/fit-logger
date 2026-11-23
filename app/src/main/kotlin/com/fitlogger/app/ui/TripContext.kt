package com.fitlogger.app.ui

import com.fitlogger.app.data.WeatherEntity

/** The fixed tags an owner can put on a trip, in the order they are shown and exported. */
val TRIP_TAGS = listOf("commute", "highway", "loaded", "hot day", "A/C", "felt rough")

/** Throws [IllegalArgumentException] naming the first tag that is not in [TRIP_TAGS]. */
fun requireKnownTags(tags: Set<String>) {
    val unknown = tags.firstOrNull { it !in TRIP_TAGS }
    require(unknown == null) { "unknown trip tag: $unknown" }
}

/** Tags joined with `;` in [TRIP_TAGS] order (the export's `tags` column); empty when there are none. */
fun joinTags(tags: Set<String>): String = TRIP_TAGS.filter { it in tags }.joinToString(";")

/** The note as it is stored: trimmed, or null when blank (a blank note is deleted). */
fun normalizeNote(text: String): String? = text.trim().ifEmpty { null }

/** Temperature for display, in °F when [imperial] (stored values stay °C). */
fun weatherTemperature(celsius: Double, imperial: Boolean): String = Units.display("temperature_c", celsius, imperial)

/** WMO weather-interpretation code as words; null for a code this table does not know. */
fun weatherCodeText(code: Int): String? = when (code) {
    0 -> "Clear"
    1, 2, 3 -> "Partly cloudy"
    45, 48 -> "Fog"
    51, 53, 55, 56, 57 -> "Drizzle"
    61, 63, 65, 66, 67 -> "Rain"
    71, 73, 75, 77 -> "Snow"
    80, 81, 82 -> "Rain showers"
    85, 86 -> "Snow showers"
    95, 96, 99 -> "Thunderstorm"
    else -> null
}

/** One line for a trip's start or end weather row: the values, or why there are none. */
fun weatherLine(row: WeatherEntity?, imperial: Boolean): String = when {
    row == null -> "Not fetched yet"
    row.status == "error" -> "Weather could not be fetched (will retry)"
    row.status == "no_location" -> "No location"
    else -> listOfNotNull(
        row.temperatureC?.let { weatherTemperature(it, imperial) },
        row.humidityPct?.let { "${Math.round(it)}% humidity" },
        row.precipitationMm?.let { "${String.format(java.util.Locale.US, "%.1f", it)} mm rain" },
        row.weatherCode?.let { weatherCodeText(it) },
    ).joinToString(", ").ifEmpty { "Not fetched yet" }
}

/** Outcome of a request to open one trip's detail; [list] is the trips list to keep showing (possibly freshly reloaded). */
sealed interface TripRequestResult<T> {
    val list: List<T>

    data class Open<T>(val item: T, override val list: List<T>) : TripRequestResult<T>

    data class Missing<T>(override val list: List<T>) : TripRequestResult<T>
}

/**
 * Finds trip [id] in [current]; when it is not there the list may be stale (the trip ended after it loaded), so
 * [reload] runs once and the reloaded list is searched. Blocks if [reload] does: call it off the main thread.
 */
fun <T> resolveTripRequest(current: List<T>, id: Long, idOf: (T) -> Long, reload: () -> List<T>): TripRequestResult<T> {
    current.firstOrNull { idOf(it) == id }?.let { return TripRequestResult.Open(it, current) }
    val fresh = reload()
    return fresh.firstOrNull { idOf(it) == id }?.let { TripRequestResult.Open(it, fresh) } ?: TripRequestResult.Missing(fresh)
}

/** The note being edited against the last text known to be stored; decides what still needs saving. Main thread only. */
class NoteDraft(saved: String) {
    private var saved = saved
    var text = saved
        private set

    fun edit(newText: String) {
        text = newText
    }

    /** Replaces both the stored and the edited text (the stored note was just loaded). */
    fun reset(stored: String) {
        saved = stored
        text = stored
    }

    /** The text to save now, or null when it equals what is stored (ignoring surrounding whitespace). "" means delete. */
    fun pending(): String? = text.takeIf { normalizeNote(it) != normalizeNote(saved) }

    /** Records that [savedText] (from [pending]) reached the database; later edits stay pending. */
    fun markSaved(savedText: String) {
        saved = savedText
    }
}
