package com.fitlogger.obd.record

import java.util.Locale

/** One adapter battery-voltage reading (ATRV) taken while waiting for the engine. */
data class VoltReading(val tMs: Long, val volts: Double)

/**
 * The battery voltage around an engine start, worked out from the adapter readings taken back-to-back while waiting
 * for the engine. [crank]: the readings of the last [CRANK_WINDOW_MS] before the engine was seen running; [rest]: the
 * median of the readings older than [REST_BEFORE_MS] (or the oldest reading when there is none), stamped with the
 * newest reading it uses; [min]: the lowest [crank] reading, null when [crank] is empty.
 */
data class CrankVoltage(val crank: List<VoltReading>, val rest: VoltReading, val min: Double?) {
    /** The `crank_voltage` event's detail, e.g. `rest 12.5 V, min 10.2 V`. */
    val detail: String
        get() = "rest ${one(rest.volts)} V, " + (min?.let { "min ${one(it)} V" } ?: "no reading in the last 5 s")

    companion object {
        /** How long the rolling buffer keeps readings. */
        const val BUFFER_MS = 10_000L
        /** Readings this close before the engine was seen running are the crank readings. */
        const val CRANK_WINDOW_MS = 5_000L
        /** Readings older than this before the engine was seen running are the resting battery. */
        const val REST_BEFORE_MS = 3_000L

        /**
         * True when the watch's oldest buffered reading ([oldestMs]) is at least [CRANK_WINDOW_MS] before the engine
         * was seen running ([detectedMs]); a shorter watch cannot tell a crank from a running engine's readings.
         */
        fun watchedLongEnough(oldestMs: Long, detectedMs: Long): Boolean = oldestMs <= detectedMs - CRANK_WINDOW_MS

        /** Null when there are no readings. [readings] must be time-ordered. */
        fun of(readings: List<VoltReading>, detectedMs: Long): CrankVoltage? {
            if (readings.isEmpty()) return null
            val crank = readings.filter { it.tMs >= detectedMs - CRANK_WINDOW_MS }
            val old = readings.filter { it.tMs < detectedMs - REST_BEFORE_MS }
            val rest = if (old.isEmpty()) readings.first() else VoltReading(old.last().tMs, median(old.map { it.volts }))
            return CrankVoltage(crank, rest, crank.minOfOrNull { it.volts })
        }

        fun median(values: List<Double>): Double {
            require(values.isNotEmpty())
            val s = values.sorted()
            val m = s.size / 2
            return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
        }

        private fun one(v: Double) = String.format(Locale.ROOT, "%.1f", v)
    }
}
