package com.fitlogger.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fitlogger.obd.fuel.TankResult
import com.fitlogger.obd.record.TripSummary

/**
 * The rows of the trip header card, in display order. A row whose data is missing is left out.
 * [typedOdo] is the owner-typed odometer (start, end) for this trip; used only when the car gave none.
 * [warningCount] is null while unknown (the row is then left out).
 * [loadFailed] means the fill-up / typed-odometer read failed: [tank] and [typedOdo] are then not real data, and the
 * rows that depend on them say "could not load" rather than disappearing.
 */
fun headerRows(
    s: TripSummary?,
    tank: TankResult,
    typedOdo: Pair<Double?, Double?>,
    imperial: Boolean,
    warningCount: Int? = null,
    loadFailed: Boolean = false,
): List<Pair<String, String>> {
    val n = s?.numbers.orEmpty()
    val rows = ArrayList<Pair<String, String>>()

    n["economy_est_l_per_100km"]?.let { eco ->
        val used = n["fuel_used_est_l"]?.let { " · " + Units.display("fuel_used_est_l", it, imperial) + " used" }.orEmpty()
        rows += "Fuel (estimate)" to Units.display("economy_est_l_per_100km", eco, imperial) + used
    }

    if (loadFailed) rows += "Tank (real)" to "could not load"
    else when (tank) {
        is TankResult.Closed -> rows += "Tank (real)" to
            (tank.lPer100km?.let { Units.display("economy_est_l_per_100km", it, imperial) } ?: "not enough data")
        TankResult.Waiting -> rows += "Tank (real)" to "waiting for the next full fill-up"
        TankResult.NoFillUps -> Unit
    }

    (n["trip_distance_km"] ?: n["distance_km"])?.let { d ->
        val src = s?.texts?.get("trip_distance_source")?.let { " ($it)" }.orEmpty()
        rows += "Distance" to Units.display("trip_distance_km", d, imperial) + src
    }

    odometerText(n["odometer_start_km"], n["odometer_end_km"], imperial)?.let { rows += "Odometer" to it }
        ?: if (loadFailed) rows += "Odometer" to "could not load typed odometer"
        else odometerText(typedOdo.first, typedOdo.second, imperial)?.let { rows += "Odometer" to "$it (typed)" }

    n["cvt_fluid_temp_start_c"]?.let { start ->
        val end = n["cvt_fluid_temp_end_c"]
        val temps = if (end != null) Units.display("cvt_fluid_temp_start_c", start, imperial) + " → " + Units.display("cvt_fluid_temp_end_c", end, imperial)
        else Units.display("cvt_fluid_temp_start_c", start, imperial)
        val max = n["cvt_fluid_temp_max_c"]?.let { ", max " + Units.display("cvt_fluid_temp_max_c", it, imperial) }.orEmpty()
        rows += "CVT fluid" to "$temps$max (unconfirmed)"
    }

    n["speed_moving_avg_kmh"]?.let { avg ->
        val idle = n["idle_s"]?.let { " · idle " + Units.duration(it) }.orEmpty()
        rows += "Avg speed" to Units.display("speed_moving_avg_kmh", avg, imperial) + idle
    }

    warningCount?.let { rows += "Warnings" to if (it == 0) "none" else it.toString() }
    return rows
}

private fun odometerText(start: Double?, end: Double?, imperial: Boolean): String? = when {
    start != null && end != null -> Units.display("odometer_km", start, imperial) + " → " + Units.display("odometer_km", end, imperial)
    start != null -> Units.display("odometer_km", start, imperial)
    end != null -> Units.display("odometer_km", end, imperial)
    else -> null
}

@Composable
fun TripHeaderCard(rows: List<Pair<String, String>>) {
    if (rows.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows.forEach { (label, value) ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label, Modifier.weight(1f), fontSize = 16.sp)
                    Text(value, Modifier.weight(1.4f), fontSize = 16.sp)
                }
            }
        }
    }
}
