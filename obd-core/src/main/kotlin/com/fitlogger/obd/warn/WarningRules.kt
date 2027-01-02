package com.fitlogger.obd.warn

import com.fitlogger.obd.pids.DtcMeanings
import com.fitlogger.obd.pids.Mode06
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.TripSummary
import java.util.Locale
import kotlin.math.abs

/** A derived warning (not a reading). [live] is true for alerts raised during a drive. */
data class Warning(
    val rule: String,
    val live: Boolean,
    val tMs: Long,
    val value: Double?,
    val threshold: Double?,
    val detail: String,
)

/** An earlier closed trip's stored summary and once-per-trip reads, as input to the history-based rules. */
data class PastTrip(val summary: TripSummary, val once: List<OncePerTripRecord>)

/**
 * After-trip warning rules (design §3). Pure. A rule whose input is missing produces nothing: no input is ever
 * guessed. Thresholds are constants so they are easy to change once real data exists.
 */
object WarningRules {
    const val LTFT_LIMIT_PCT = 10.0
    const val LTFT_MIN_WARM_S = 120.0
    const val CHARGING_MAX_V = 13.5
    const val CHARGING_MIN_RUNNING_S = 300.0
    /** At any speed: 8 °C above the 96 °C the radiator fan lets this car's coolant reach in slow traffic. */
    const val COOLANT_FIXED_C = 104.0
    const val COOLANT_MARGIN_C = 8.0
    const val COOLANT_LEARN_TRIPS = 10
    const val COOLANT_HISTORY = 30
    const val WARM_TRIP_S = 600.0
    const val CVT_LIMIT_C = 110.0
    /** The hottest CVT fluid in the owner's recordings up to v0.5.9 (slow traffic; 95 to 96 °C on motorway climbs). */
    const val CVT_USUAL_MAX_C = 98.0
    const val MISFIRE_MARGIN = 2

    private const val MISFIRE_TID = 0x0B
    private const val MISFIRE_FIRST_MID = 0xA2
    private const val MISFIRE_CYLINDERS = 4
    private const val MISFIRE_TRIPS = 3
    private val DTC_KINDS = setOf("dtc_stored", "dtc_pending", "dtc_permanent")

    /** [history] holds earlier closed trips, newest first. All after-trip warnings are stamped [endMs]. */
    fun evaluate(endMs: Long, summary: TripSummary, once: List<OncePerTripRecord>, history: List<PastTrip>): List<Warning> =
        listOfNotNull(
            ltft(endMs, summary),
            charging(endMs, summary),
            coolant(endMs, summary, history),
            cvt(endMs, summary),
            dtc(endMs, once, history),
            misfire(endMs, once, history),
        )

    private fun ltft(endMs: Long, s: TripSummary): Warning? {
        val avg = s.numbers["warm_ltft_avg"] ?: return null
        val warmS = s.numbers["warm_s"] ?: return null
        if (warmS < LTFT_MIN_WARM_S || abs(avg) <= LTFT_LIMIT_PCT) return null
        return Warning(
            "ltft", false, endMs, avg, LTFT_LIMIT_PCT,
            "Warm LTFT average ${signed(avg)} % (limit ±${num(LTFT_LIMIT_PCT)} %)",
        )
    }

    private fun charging(endMs: Long, s: TripSummary): Warning? {
        val maxV = s.numbers["running_module_voltage_max"] ?: return null
        val runningS = s.numbers["running_s"] ?: return null
        if (runningS < CHARGING_MIN_RUNNING_S || maxV > CHARGING_MAX_V) return null
        return Warning(
            "charging", false, endMs, maxV, CHARGING_MAX_V,
            "Module voltage never above ${num(maxV)} V in ${num(runningS / 60)} min of running (limit ${num(CHARGING_MAX_V)} V)",
        )
    }

    /**
     * Two checks. At any speed: above [COOLANT_FIXED_C], past what the radiator fan allows. At speed: the maximum once
     * the car had been at speed for a while (`coolant_max_at_speed_c`) against what is normal for this car at speed.
     * The trip's overall maximum is not compared with a learned normal: in slow traffic the fan lets the coolant swing
     * to about 96 °C by design, which is what used to raise this warning in traffic jams.
     */
    private fun coolant(endMs: Long, s: TripSummary, history: List<PastTrip>): Warning? {
        val maxC = s.numbers["coolant_max_c"] ?: return null
        if (maxC > COOLANT_FIXED_C) {
            return Warning("coolant", false, endMs, maxC, COOLANT_FIXED_C, "Coolant max ${num(maxC)} °C (limit ${num(COOLANT_FIXED_C)} °C at any speed)")
        }
        val atSpeed = s.numbers["coolant_max_at_speed_c"] ?: return null
        val normals = history
            .filter { (it.summary.numbers["warm_s"] ?: 0.0) >= WARM_TRIP_S }
            .mapNotNull { it.summary.numbers["coolant_max_at_speed_c"] }
            .take(COOLANT_HISTORY)
        if (normals.size < COOLANT_LEARN_TRIPS) return null
        val normal = median(normals)
        val threshold = normal + COOLANT_MARGIN_C
        if (atSpeed <= threshold) return null
        return Warning(
            "coolant", false, endMs, atSpeed, threshold,
            "Coolant max ${num(atSpeed)} °C at speed, normal ${num(normal)} °C (+${num(COOLANT_MARGIN_C)} °C)",
        )
    }

    /**
     * The limit is the app's own, not Honda's: set well above the 96 to 98 °C this car's fluid reaches on motorway
     * climbs and in slow traffic ([CVT_USUAL_MAX_C]), so a warning means hotter than anything recorded so far.
     */
    private fun cvt(endMs: Long, s: TripSummary): Warning? {
        val maxC = s.numbers["cvt_fluid_temp_max_c"] ?: return null
        if (maxC <= CVT_LIMIT_C) return null
        return Warning(
            "cvt", false, endMs, maxC, CVT_LIMIT_C,
            "CVT fluid max ${num(maxC)} °C (the app's own limit ${num(CVT_LIMIT_C)} °C; this car's usual maximum is ${num(CVT_USUAL_MAX_C)} °C)",
        )
    }

    private fun dtcCodes(once: List<OncePerTripRecord>): Set<String> =
        once.filter { it.kind in DTC_KINDS && it.code != "none" && !it.code.startsWith("raw:") }
            .map { it.code }.toSet()

    private fun dtc(endMs: Long, once: List<OncePerTripRecord>, history: List<PastTrip>): Warning? {
        val previous = history.firstOrNull()?.once ?: return null
        if (previous.none { it.kind in DTC_KINDS }) return null
        val fresh = (dtcCodes(once) - dtcCodes(previous)).sorted()
        if (fresh.isEmpty()) return null
        // A code from another module is `<header>:<code>`; the meaning belongs to the part after the colon.
        val named = fresh.joinToString("; ") {
            val code = it.substringAfterLast(':')
            it.removeSuffix(code) + DtcMeanings.label(code)
        }
        return Warning("dtc", false, endMs, null, null, "New trouble code: $named")
    }

    /** TID 0B value per cylinder (index 0..3) from the trip's mode06 reads; null where not read. */
    private fun misfireCounts(once: List<OncePerTripRecord>): List<Int?> {
        val counts = arrayOfNulls<Int>(MISFIRE_CYLINDERS)
        for (r in once) {
            if (r.kind != "mode06") continue
            val mid = r.code.substringAfterLast(':').toIntOrNull(16) ?: continue
            val cyl = mid - MISFIRE_FIRST_MID
            if (cyl !in 0 until MISFIRE_CYLINDERS || counts[cyl] != null) continue
            counts[cyl] = Mode06.parse(r.value)?.firstOrNull { it.tid == MISFIRE_TID }?.value
        }
        return counts.toList()
    }

    private fun misfire(endMs: Long, once: List<OncePerTripRecord>, history: List<PastTrip>): Warning? {
        if (history.size < MISFIRE_TRIPS - 1) return null
        val newest = misfireCounts(once)
        val middle = misfireCounts(history[0].once)
        val oldest = misfireCounts(history[1].once)
        if (newest.any { it == null }) return null
        for (cyl in 0 until MISFIRE_CYLINDERS) {
            val now = newest[cyl] ?: continue
            val mid = middle[cyl] ?: continue
            val old = oldest[cyl] ?: continue
            if (!(old < mid && mid < now)) continue
            val topOther = newest.filterIndexed { i, _ -> i != cyl }.maxOf { it ?: 0 }
            if (now < topOther + MISFIRE_MARGIN) continue
            return Warning(
                "misfire", false, endMs, now.toDouble(), (topOther + MISFIRE_MARGIN).toDouble(),
                "Misfire count rising on cylinder ${cyl + 1}: $old, $mid, $now (others at most $topOther)",
            )
        }
        return null
    }

    private fun median(v: List<Double>): Double {
        val s = v.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }

    private fun num(x: Double): String =
        if (x == Math.rint(x)) x.toLong().toString() else String.format(Locale.ROOT, "%.1f", x)

    private fun signed(x: Double): String = (if (x >= 0) "+" else "") + String.format(Locale.ROOT, "%.1f", x)
}
