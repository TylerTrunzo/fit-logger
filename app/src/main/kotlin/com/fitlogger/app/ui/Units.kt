package com.fitlogger.app.ui

import com.fitlogger.obd.pids.PidCatalog
import java.util.Locale

/**
 * Display-only unit conversion. Stored data and exports stay metric; screens convert here when the imperial toggle is on.
 * The unit comes from [PidCatalog] for channel keys, else from the summary-column key suffix.
 */
object Units {
    private const val KM_PER_MI = 1.609344
    private const val L_PER_GAL = 3.785411784
    private const val PSI_PER_KPA = 0.1450377
    private const val MPG_FACTOR = 235.214583

    /** Unit of [key] in SI / car-native terms ("" when none is known). */
    fun unitOf(key: String): String {
        PidCatalog.channel(key)?.unit?.let { return it }
        return when {
            key.endsWith("_l_per_100km") -> "L/100 km"
            key.endsWith("_kmh") -> "km/h"
            key.endsWith("_km") -> "km"
            key.endsWith("_c") -> "°C"
            key.endsWith("_kpa") -> "kPa"
            key.endsWith("_gs") -> "g/s"
            key.endsWith("_per_s") -> "1/s"
            key.endsWith("_l") -> "L"
            key.endsWith("_s") -> "s"
            key.contains("voltage") -> "V"
            key.startsWith("rpm_") || key.endsWith("_rpm") || key == "rpm" -> "rpm"
            key.endsWith("_pct") -> "%"
            isPercentLike(key) -> "%"
            else -> ""
        }
    }

    private fun isPercentLike(key: String) = listOf("stft", "ltft", "load", "throttle", "fuel_level", "percent").any { key.contains(it) }

    private fun isCount(key: String) = key.endsWith("_count") || key.contains("samples_below") || key.contains("count")

    private fun fmt(v: Double, decimals: Int) = String.format(Locale.US, "%.${decimals}f", v)

    /** [siValue] of [key] as converted number text and its unit, converted to US units when [imperial]. Economy ≤ 0 imperial gives "-". */
    fun parts(key: String, siValue: Double, imperial: Boolean): Pair<String, String> {
        val unit = unitOf(key)
        val (v, u) = when {
            imperial && unit == "km/h" -> siValue / KM_PER_MI to "mph"
            imperial && unit == "°C" -> siValue * 9.0 / 5.0 + 32.0 to "°F"
            imperial && unit == "km" -> siValue / KM_PER_MI to "mi"
            imperial && unit == "kPa" -> siValue * PSI_PER_KPA to "psi"
            imperial && unit == "L" -> siValue / L_PER_GAL to "gal"
            imperial && unit == "L/100 km" -> {
                if (siValue <= 0.0) return "-" to "mpg"
                MPG_FACTOR / siValue to "mpg"
            }
            else -> siValue to unit
        }
        val decimals = if (u == "rpm" || u == "%" || isCount(key)) 0 else 1
        return fmt(v, decimals) to (if (u == "count") "" else u)
    }

    /** [siValue] of [key] as text with its unit, converted to US units when [imperial]. */
    fun display(key: String, siValue: Double, imperial: Boolean): String {
        val (text, unit) = parts(key, siValue, imperial)
        if (text == "-") return text
        return if (unit.isEmpty()) text else "$text $unit"
    }

    /** Human duration for lists: "45 s", "12 min", "1 h 05 min". */
    fun duration(seconds: Double): String {
        val s = seconds.toLong()
        return when {
            s < 60 -> "$s s"
            s < 3600 -> "${s / 60} min"
            else -> String.format(Locale.US, "%d h %02d min", s / 3600, (s % 3600) / 60)
        }
    }
}
