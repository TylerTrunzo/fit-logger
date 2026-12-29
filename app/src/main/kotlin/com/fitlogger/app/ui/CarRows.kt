package com.fitlogger.app.ui

import com.fitlogger.obd.honda.HondaDecoder
import com.fitlogger.obd.pids.PidCatalog
import java.util.Locale

/** Block readings (CVT, wheel speed, selector) older than this show "-". */
const val CAR_BLOCK_STALE_MS = 10_000L

/** The car odometer is read only every 60 s (300 s after misses), so it may be up to 6 minutes old. */
const val CAR_ODOMETER_STALE_MS = 360_000L

/**
 * Name of a reading in the Live screen's "All values" list: its catalog label (else the key), with " (unconfirmed)"
 * after a decoded reading whose formula is not yet proven on this car, so it is never shown as plain fact.
 */
fun liveValueLabel(key: String): String {
    val label = PidCatalog.channel(key)?.label ?: key
    return if (HondaDecoder.channel(key)?.confirmed == false) "$label (unconfirmed)" else label
}

private val SELECTOR_LETTERS = mapOf(0 to "P", 1 to "R", 2 to "N", 3 to "D", 4 to "L")

/**
 * Rows of the Live screen "Car" group as (label, text). A reading missing or older than its limit shows "-".
 * Pure so it can be unit tested; values arrive in SI / native units and are converted here for display.
 */
fun carRows(latest: Map<String, Pair<Double, Long>>, nowMs: Long, imperial: Boolean): List<Pair<String, String>> {
    fun row(label: String, key: String, limitMs: Long = CAR_BLOCK_STALE_MS, show: (Double) -> String): Pair<String, String> {
        val v = latest[key]
        val text = if (v == null || nowMs - v.second > limitMs) "-" else show(v.first)
        return label to text
    }
    return listOf(
        row("Car odometer", "odometer_car", CAR_ODOMETER_STALE_MS) { Units.display("odometer_car", it, imperial) },
        row(PidCatalog.channel("cvt_fluid_temp")?.label ?: "CVT fluid temperature", "cvt_fluid_temp") {
            Units.display("cvt_fluid_temp", it, imperial)
        },
        row("CVT ratio", "cvt_ratio") { String.format(Locale.US, "%.2f", it) },
        row("Torque converter slip", "tc_slip_rpm") { Units.display("tc_slip_rpm", it, imperial) },
        row("Gear selector", "selector") { SELECTOR_LETTERS[it.toInt().takeIf { c -> c.toDouble() == it }] ?: "-" },
        row("Wheel speed", "wheel_speed_avg") { Units.display("wheel_speed_avg", it, imperial) },
    )
}
