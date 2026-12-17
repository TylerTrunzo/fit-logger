package com.fitlogger.app.ui

import com.fitlogger.obd.record.RecorderStatus
import com.fitlogger.obd.record.TripSummary
import java.util.Locale

enum class DashLevel { OK, ALERT, OFFLINE }

/** Dash for a missing or stale value (U+2013). */
private const val DASH = "–"

private const val FAST_STALE_MS = 10_000L
private const val SLOW_STALE_MS = 60_000L
private const val HOT_C = 108.0
private const val LOW_VOLTS = 12.5
private const val LOW_HOLD_MS = 60_000L
private const val RUNNING_RPM = 500.0
private const val MAX_GAP_MS = 10_000L

private fun fresh(latest: Map<String, Pair<Double, Long>>, key: String, nowMs: Long, maxAgeMs: Long): Double? {
    val (v, t) = latest[key] ?: return null
    return if (nowMs - t <= maxAgeMs) v else null
}

/** Tracks how long the battery-low condition has held; true once it held ≥ 60 s. Call [update] on every refresh. */
class BatteryWatch {
    private var sinceMs: Long? = null

    private var lastUpdateMs: Long? = null

    fun update(latest: Map<String, Pair<Double, Long>>, nowMs: Long): Boolean {
        // Composition pauses in the background; a gap means the hold time can no longer be trusted.
        lastUpdateMs?.let { if (nowMs - it > MAX_GAP_MS) sinceMs = null }
        lastUpdateMs = nowMs
        val volts = fresh(latest, "module_voltage", nowMs, FAST_STALE_MS)
        val rpm = fresh(latest, "rpm", nowMs, FAST_STALE_MS)
        if (volts == null || rpm == null || rpm <= RUNNING_RPM || volts >= LOW_VOLTS) {
            sinceMs = null
            return false
        }
        val since = sinceMs ?: nowMs.also { sinceMs = it }
        return nowMs - since >= LOW_HOLD_MS
    }

    fun reset() {
        sinceMs = null
        lastUpdateMs = null
    }
}

data class DashView(
    val level: DashLevel,
    val statusText: String,
    val headline: String,
    val headlineLabel: String,
    val tank: String,
    val distance: String,
    val time: String,
    val coolant: String,
    val battery: String,
    val cvt: String,
    val tankLabel: String,
    val distanceLabel: String,
    val timeLabel: String,
    val coolantLabel: String,
    val batteryLabel: String,
    val cvtLabel: String,
)

/** Number text only; the unit goes in the label ([unitLabel]). */
private fun number(key: String, siValue: Double, imperial: Boolean) = Units.parts(key, siValue, imperial).first

private fun unitLabel(key: String, imperial: Boolean) = Units.parts(key, 0.0, imperial).second

private fun hoursMinutes(seconds: Double): String {
    val minutes = (seconds / 60.0).toLong().coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", minutes / 60, minutes % 60)
}

private fun economyText(lPer100km: Double?, imperial: Boolean): String {
    if (lPer100km == null || lPer100km <= 0.0) return DASH
    return number("economy_est_l_per_100km", lPer100km, imperial)
}

private fun distanceText(km: Double?, imperial: Boolean): String =
    if (km == null) DASH else number("trip_distance_km", km, imperial)

private class DashLabels(
    val tank: String, val distance: String, val time: String,
    val coolant: String, val battery: String, val cvt: String,
)

fun dashView(
    recorder: RecorderStatus?,
    paused: Boolean,
    nowMs: Long,
    imperial: Boolean,
    batteryLow: Boolean,
    lastTrip: TripSummary?,
    lastTripLoaded: Boolean = true,
): DashView {
    val economyUnit = unitLabel("economy_est_l_per_100km", imperial)
    val tempUnit = unitLabel("coolant_1", imperial)
    val labels = DashLabels(
        tank = "Tank %",
        distance = "Distance ${unitLabel("trip_distance_km", imperial)}",
        time = "Time h:min",
        coolant = "Coolant $tempUnit",
        battery = "Battery V",
        cvt = "CVT $tempUnit (unconfirmed)",
    )
    if (paused || recorder !is RecorderStatus.Recording) {
        val status = when {
            paused -> "Logging paused"
            recorder is RecorderStatus.Connecting -> "Connecting"
            recorder is RecorderStatus.Waiting -> "Waiting for engine"
            else -> "Not connected"
        }
        val n = lastTrip?.numbers
        return DashView(
            level = DashLevel.OFFLINE,
            statusText = status,
            headline = if (lastTrip == null) DASH else economyText(n?.get("economy_est_l_per_100km"), imperial),
            headlineLabel = when {
                !lastTripLoaded -> ""
                lastTrip == null -> "No trips yet"
                else -> "$economyUnit last trip (estimate)"
            },
            tank = DASH,
            distance = distanceText(n?.get("trip_distance_km"), imperial),
            time = n?.get("duration_s")?.let(::hoursMinutes) ?: DASH,
            coolant = DASH,
            battery = DASH,
            cvt = DASH,
            tankLabel = labels.tank, distanceLabel = labels.distance, timeLabel = labels.time,
            coolantLabel = labels.coolant, batteryLabel = labels.battery, cvtLabel = labels.cvt,
        )
    }
    val latest = recorder.latest
    val coolantC = fresh(latest, "coolant_1", nowMs, FAST_STALE_MS)
    val volts = fresh(latest, "module_voltage", nowMs, FAST_STALE_MS)
    val cvtC = fresh(latest, "cvt_fluid_temp", nowMs, FAST_STALE_MS)
    val fuel = fresh(latest, "fuel_level", nowMs, SLOW_STALE_MS)
    val mil = fresh(latest, "mil_on", nowMs, SLOW_STALE_MS)

    val (level, text) = when {
        mil != null && mil == 1.0 -> DashLevel.ALERT to "CHECK ENGINE LIGHT ON"
        recorder.dtcs.isNotEmpty() -> {
            val more = recorder.dtcs.size - 1
            DashLevel.ALERT to "TROUBLE CODE ${recorder.dtcs.first()}" + if (more > 0) " +$more more" else ""
        }
        coolantC != null && coolantC >= HOT_C ->
            DashLevel.ALERT to "ENGINE HOT ${Units.display("coolant_1", coolantC, imperial)}"
        batteryLow && volts != null ->
            DashLevel.ALERT to "BATTERY NOT CHARGING ${Units.display("module_voltage", volts, imperial)}"
        else -> DashLevel.OK to "CAR OK"
    }
    val live = recorder.live
    return DashView(
        level = level,
        statusText = text,
        headline = economyText(live?.economyLPer100km, imperial),
        headlineLabel = "$economyUnit " + if (live?.complete == false) "since reconnect (estimate)" else "this trip (estimate)",
        tank = fuel?.let { number("fuel_level", it, imperial) } ?: DASH,
        distance = distanceText(live?.distanceKm, imperial),
        time = hoursMinutes((nowMs - recorder.startedMs) / 1000.0),
        coolant = coolantC?.let { number("coolant_1", it, imperial) } ?: DASH,
        battery = volts?.let { number("module_voltage", it, imperial) } ?: DASH,
        cvt = cvtC?.let { number("cvt_fluid_temp", it, imperial) } ?: DASH,
        tankLabel = labels.tank, distanceLabel = labels.distance, timeLabel = labels.time,
        coolantLabel = labels.coolant, batteryLabel = labels.battery, cvtLabel = labels.cvt,
    )
}
