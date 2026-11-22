package com.fitlogger.app.ui

private const val KM_PER_MI = 1.609344
private const val MAX_KM = 2_000_000.0
private val THOUSANDS = Regex("""\d{1,3}(,\d{3})+(\.\d+)?""")
private val DECIMAL_COMMA = Regex("""\d+,\d{1,2}""")
private val PLAIN = Regex("""\d+(\.\d+)?""")

/**
 * Kilometres for a typed odometer value in [unit] ("km" or "mi"); null when the text is not accepted.
 * Commas: "123,456" and "1,234.5" are thousands separators (removed); "12,5" (a comma followed by 1-2 digits and no
 * dot) is a decimal comma; any other comma use is rejected. Rejected: empty, signs, exponents, letters, zero, and
 * anything above 2,000,000 km.
 */
internal fun odometerKm(text: String, unit: String): Double? {
    val t = text.trim()
    val clean = when {
        THOUSANDS.matches(t) -> t.replace(",", "")
        DECIMAL_COMMA.matches(t) -> t.replace(',', '.')
        PLAIN.matches(t) -> t
        else -> return null
    }
    val v = clean.toDoubleOrNull() ?: return null
    val km = if (unit == Prefs.ODOMETER_MI) v * KM_PER_MI else v
    return if (km.isFinite() && v > 0.0 && km <= MAX_KM) km else null
}
