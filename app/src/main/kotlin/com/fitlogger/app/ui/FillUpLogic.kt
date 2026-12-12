package com.fitlogger.app.ui

import java.util.Locale

/** How old a dashboard odometer reading may be and still fill in a new fill-up. */
const val AUTO_ODOMETER_MAX_AGE_MS = 30 * 60_000L

private const val L_PER_US_GAL = 3.785411784
private const val MAX_LITRES = 100.0
private val NUMBER = Regex("""\d+([.,]\d+)?""")

private fun number(text: String): Double? {
    val t = text.trim()
    if (!NUMBER.matches(t)) return null
    return t.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
}

/** Litres for a typed fuel amount (US gallons when [usGallons]); null unless it is above 0 and at most 100 litres. */
fun parseAmountLitres(text: String, usGallons: Boolean): Double? {
    val v = number(text) ?: return null
    val litres = if (usGallons) v * L_PER_US_GAL else v
    return if (litres > 0.0 && litres <= MAX_LITRES) litres else null
}

/** A typed price: null for blank or anything that is not a non-negative number. */
fun parsePrice(text: String): Double? = number(text)

/** "139,427 km, read 3 min ago from the car"; null when there is no reading. */
fun odometerLine(reading: Pair<Long, Double>?, nowMs: Long): String? {
    val (t, km) = reading ?: return null
    val mins = ((nowMs - t).coerceAtLeast(0L)) / 60_000L
    val ago = if (mins < 1) "just now" else "$mins min ago"
    return String.format(Locale.US, "%,d km, read %s from the car", Math.round(km), ago)
}

/**
 * Which odometer a fill-up is saved with: the stored car reading of an edit whose time did not change
 * ([keepStoredCarKm]), else a car reading found for the fill-up's time, else a typed value, else none.
 * Returns kilometres and the source ("car", "typed" or "none").
 */
fun chooseOdometer(keepStoredCarKm: Double?, car: Pair<Long, Double>?, typedKm: Double?): Pair<Double?, String> = when {
    keepStoredCarKm != null -> keepStoredCarKm to "car"
    car != null -> car.second to "car"
    typedKm != null -> typedKm to "typed"
    else -> null to "none"
}
