package com.fitlogger.obd.warn

import java.util.Locale

/**
 * Live alerts during a drive (design §3): overheating, charging failure and a new check-engine light. Pure. One
 * instance per trip; each rule fires at most once per instance. [previousMilOn] is the last MIL reading of the
 * previous trip, or null when there is none. A rule without a fresh input does nothing: nothing is guessed.
 */
class LiveAlerts(previousMilOn: Boolean?) {
    private var lastMilOn: Boolean? = previousMilOn
    private var overheatSinceMs: Long? = null
    private var lowVoltSinceMs: Long? = null
    private var overheatFired = false
    private var chargingFired = false
    private var milFired = false

    /** Evaluates the recorder's latest readings (channel key → value, tMs) at [nowMs]; returns newly raised alerts. */
    fun update(latest: Map<String, Pair<Double, Long>>, nowMs: Long): List<Warning> =
        listOfNotNull(coolant(latest, nowMs), charging(latest, nowMs), mil(latest, nowMs))

    private fun fresh(latest: Map<String, Pair<Double, Long>>, key: String, nowMs: Long): Double? {
        val (value, tMs) = latest[key] ?: return null
        return if (nowMs - tMs <= FRESH_MS) value else null
    }

    private fun coolant(latest: Map<String, Pair<Double, Long>>, nowMs: Long): Warning? {
        val c = fresh(latest, "coolant_1", nowMs)
        if (c == null || c < OVERHEAT_C) {
            overheatSinceMs = null
            return null
        }
        val since = overheatSinceMs ?: nowMs.also { overheatSinceMs = it }
        if (overheatFired || nowMs - since < OVERHEAT_HOLD_MS) return null
        overheatFired = true
        return Warning(
            "coolant", true, nowMs, c, OVERHEAT_C,
            "Coolant ${whole(c)} °C (limit ${whole(OVERHEAT_C)} °C)",
        )
    }

    private fun charging(latest: Map<String, Pair<Double, Long>>, nowMs: Long): Warning? {
        val v = fresh(latest, "module_voltage", nowMs)
        val rpm = fresh(latest, "rpm", nowMs)
        if (v == null || rpm == null || v >= LOW_V || rpm <= RUNNING_RPM) {
            lowVoltSinceMs = null
            return null
        }
        val since = lowVoltSinceMs ?: nowMs.also { lowVoltSinceMs = it }
        if (chargingFired || nowMs - since < LOW_V_HOLD_MS) return null
        chargingFired = true
        return Warning(
            "charging", true, nowMs, v, LOW_V,
            "Voltage below ${String.format(Locale.ROOT, "%.1f", LOW_V)} V for ${LOW_V_HOLD_MS / 1000} s with the engine running",
        )
    }

    private fun mil(latest: Map<String, Pair<Double, Long>>, nowMs: Long): Warning? {
        val on = (latest["mil_on"]?.first ?: return null) == 1.0
        val wasOn = lastMilOn
        lastMilOn = on
        if (!on || wasOn == true || milFired) return null
        milFired = true
        return Warning("dtc", true, nowMs, 1.0, null, "Check-engine light came on")
    }

    private fun whole(x: Double): String = String.format(Locale.ROOT, "%.0f", x)

    companion object {
        const val OVERHEAT_C = 113.0
        const val OVERHEAT_HOLD_MS = 20_000L
        const val LOW_V = 12.4
        const val LOW_V_HOLD_MS = 60_000L
        const val RUNNING_RPM = 500.0
        const val FRESH_MS = 5_000L
    }
}
