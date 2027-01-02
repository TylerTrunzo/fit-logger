package com.fitlogger.obd.record

import com.fitlogger.obd.honda.HondaDecoder
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One trip's summary columns, metric, in workbook column order. A value that could not be computed is null, never 0. */
data class TripSummary(val numbers: LinkedHashMap<String, Double?>, val texts: LinkedHashMap<String, String?>)

/**
 * Computes a trip's summary columns from its logged readings in one pass over the samples (memory does not grow with
 * trip length). Samples must arrive time-ordered across all keys; samples without a value (raw only) are ignored.
 *
 * Definitions: *moving* = speed > 3 km/h; *idle* = rpm > 0 and speed ≤ 3; *cruise* = speed ≥ 60 km/h;
 * *running* = rpm > 500; *warm* (the workbook's rule) = latest coolant_1 ≥ 70 °C and latest rpm > 500, both ≤ 10 s
 * old. "Latest" = the most recent sample of that key at or before the current sample's time. Interval sums use the
 * value at the start of each interval between consecutive samples of a channel; intervals longer than 5 s are gaps.
 */
object TripSummarizer {
    /** Version of the summary's columns and rules; stored with each summary so old ones can be recalculated. */
    const val VERSION = 5

    /** `coolant_max_at_speed_c`: at this speed or more, without a break, for this long before a reading counts. */
    const val AT_SPEED_KMH = 40.0
    const val AT_SPEED_HOLD_MS = 120_000L

    private const val GAP_MS = 5_000L
    private const val WHEEL_GAP_MS = 10_000L
    private const val WHEEL_COVERAGE_MIN_PCT = 90.0
    private const val STEADY_MIN_KMH = 60.0
    private const val STEADY_DELTA_KMH = 2.0
    private const val STEADY_LOOKBACK_MS = 5_000L
    private const val SLIP_SPEED_AGE_MS = 2_000L
    private const val SLIP_SMALL_RPM = 50.0
    private const val WARM_AGE_MS = 10_000L
    private const val FRESH_MS = 5_000L
    private const val LONG_GAP_MS = 30_000L
    private const val STOICH_AFR = 14.7
    private const val PETROL_G_PER_L = 745.0

    /**
     * Raises the fuel estimate to what the pump shows. Over six tanks where every kilometre was recorded (2026-12-23
     * to 2026-12-30, full to full) the uncalibrated estimate was 144.12 L against 159.28 L at the pump: 9.5 % low,
     * between 6 % and 11 % on each tank. With this factor each of the six is within 4 % of the pump.
     */
    const val FUEL_CALIBRATION = 1.10
    private const val GPS_MAX_ACCURACY_M = 30.0
    private const val EARTH_RADIUS_M = 6_371_000.0

    private val numberDocs: List<Pair<String, String>> = listOf(
        "duration_s" to "s; trip end minus trip start",
        "engine_on_s" to "s; sum of intervals between consecutive rpm samples ≤ 5 s apart whose starting rpm > 0",
        "distance_km" to "km; ∫ speed dt over speed intervals ≤ 5 s (value at interval start); longer gaps not integrated",
        "wheel_distance_km" to "km; trapezoid ∫ of wheel_speed_avg (Honda wheel block) over consecutive samples ≤ 10 s apart, plus " +
            "fill: speed × dt of every vehicle-speed (PID 0D) interval ≤ 5 s whose midpoint lies in no wheel interval; null " +
            "when the trip has no wheel_speed_avg sample",
        "wheel_distance_coverage_pct" to "%; wheel part of wheel_distance_km ÷ (wheel part + fill) × 100; null when the trip has no wheel_speed_avg sample",
        "trip_distance_km" to "km; wheel_distance_km when wheel_distance_coverage_pct ≥ 90, else distance_km (see trip_distance_source)",
        "odometer_start_km" to "km; first odometer_car sample (the car's dashboard odometer, read from the instrument cluster)",
        "odometer_end_km" to "km; last odometer_car sample",
        "cvt_fluid_temp_start_c" to "°C; first cvt_fluid_temp sample",
        "cvt_fluid_temp_min_c" to "°C; minimum of cvt_fluid_temp samples",
        "cvt_fluid_temp_avg_c" to "°C; plain mean of cvt_fluid_temp samples",
        "cvt_fluid_temp_max_c" to "°C; maximum of cvt_fluid_temp samples",
        "cvt_fluid_temp_end_c" to "°C; last cvt_fluid_temp sample",
        "cvt_ratio_min" to "ratio; minimum of cvt_ratio samples (decoded only while moving)",
        "cvt_ratio_max" to "ratio; maximum of cvt_ratio samples (decoded only while moving)",
        "tc_slip_steady_min_rpm" to "rpm; minimum of tc_slip_rpm samples taken in steady cruise (latest speed ≤ 2 s old and ≥ 60 km/h, " +
            "within 2 km/h of the speed sample nearest 5 s earlier, and that earlier sample must lie within 2.5 s of the 5 s mark; with no such earlier speed sample the reading is not steady)",
        "tc_slip_steady_avg_rpm" to "rpm; plain mean of steady-cruise tc_slip_rpm samples",
        "tc_slip_steady_max_rpm" to "rpm; maximum of steady-cruise tc_slip_rpm samples",
        "tc_slip_steady_count" to "count; steady-cruise tc_slip_rpm samples; null if the trip has no tc_slip_rpm sample",
        "tc_slip_moving_min_rpm" to "rpm; minimum of tc_slip_rpm samples not in steady cruise (including samples with no recent speed reading, which count as moving)",
        "tc_slip_moving_avg_rpm" to "rpm; plain mean of tc_slip_rpm samples not in steady cruise",
        "tc_slip_moving_median_rpm" to "rpm; median of tc_slip_rpm samples not in steady cruise",
        "tc_slip_moving_max_rpm" to "rpm; maximum of tc_slip_rpm samples not in steady cruise",
        "tc_slip_moving_count" to "count; tc_slip_rpm samples not in steady cruise; null if the trip has no tc_slip_rpm sample",
        "tc_slip_moving_le50_count" to "count; samples not in steady cruise with |tc_slip_rpm| ≤ 50; null if the trip has no tc_slip_rpm sample",
        "gps_distance_km" to "km; haversine sum between consecutive GPS fixes with accuracy ≤ 30 m, steps > 5 s apart skipped",
        "moving_s" to "s; sum of speed intervals (≤ 5 s) starting with speed > 3 km/h",
        "idle_s" to "s; sum of speed intervals (≤ 5 s) starting with speed ≤ 3 km/h and latest rpm > 0 (≤ 5 s old)",
        "speed_min_kmh" to "km/h; minimum of speed samples",
        "speed_avg_kmh" to "km/h; plain mean of speed samples (no time weighting)",
        "speed_moving_avg_kmh" to "km/h; plain mean of speed samples > 3 km/h",
        "speed_max_kmh" to "km/h; maximum of speed samples",
        "rpm_min" to "rpm; minimum of rpm samples",
        "rpm_avg" to "rpm; plain mean of rpm samples",
        "rpm_max" to "rpm; maximum of rpm samples",
        "coolant_start_c" to "°C; first coolant_1 sample",
        "coolant_min_c" to "°C; minimum of coolant_1 samples",
        "coolant_avg_c" to "°C; plain mean of coolant_1 samples",
        "coolant_max_c" to "°C; maximum of coolant_1 samples",
        "coolant_max_at_speed_c" to "°C; maximum of the coolant_1 samples taken after speed had stayed at 40 km/h or more for at least 120 s " +
            "(speed samples ≤ 5 s apart, the latest ≤ 5 s old); empty when the trip had no such time. Slow traffic, where the radiator fan " +
            "lets coolant swing up to about 96 °C, is left out, so this is the figure the after-trip coolant warning compares",
        "coolant_end_c" to "°C; last coolant_1 sample",
        "warmup_s" to "s; from trip start to the first coolant_1 sample ≥ 80 °C; null if never reached",
        "stft_avg" to "%; plain mean of stft_b1 samples",
        "ltft_avg" to "%; plain mean of ltft_b1 samples",
        "ltft_idle_avg" to "%; mean of ltft_b1 samples while idle (latest speed ≤ 3 km/h and latest rpm > 0, both ≤ 5 s old)",
        "ltft_cruise_avg" to "%; mean of ltft_b1 samples while cruising (latest speed ≥ 60 km/h, ≤ 5 s old)",
        "warm_stft_min" to "%; minimum of stft_b1 samples taken while warm (coolant ≥ 70 °C and rpm > 500, both ≤ 10 s old)",
        "warm_stft_avg" to "%; mean of stft_b1 samples taken while warm (workbook rule)",
        "warm_stft_max" to "%; maximum of stft_b1 samples taken while warm",
        "warm_ltft_min" to "%; minimum of ltft_b1 samples taken while warm",
        "warm_ltft_avg" to "%; mean of ltft_b1 samples taken while warm (workbook rule)",
        "warm_ltft_max" to "%; maximum of ltft_b1 samples taken while warm",
        "load_min" to "%; minimum of engine_load samples",
        "load_avg" to "%; plain mean of engine_load samples",
        "load_max" to "%; maximum of engine_load samples",
        "maf_min_gs" to "g/s; minimum of maf_a samples",
        "maf_avg_gs" to "g/s; plain mean of maf_a samples",
        "maf_max_gs" to "g/s; maximum of maf_a samples",
        "map_min_kpa" to "kPa; minimum of map samples",
        "map_avg_kpa" to "kPa; plain mean of map samples",
        "map_max_kpa" to "kPa; maximum of map samples",
        "throttle_min" to "%; minimum of throttle samples",
        "throttle_avg" to "%; plain mean of throttle samples",
        "throttle_max" to "%; maximum of throttle samples",
        "iat_avg_c" to "°C; plain mean of iat_1 samples",
        "iat_max_c" to "°C; maximum of iat_1 samples",
        "baro_avg_kpa" to "kPa; plain mean of baro samples",
        "module_voltage_min" to "V; minimum of module_voltage (ECU, PID 42) samples",
        "module_voltage_avg" to "V; plain mean of module_voltage samples",
        "module_voltage_max" to "V; maximum of module_voltage samples",
        "adapter_voltage_min" to "V; minimum of adapter_voltage (ELM ATRV) samples",
        "adapter_voltage_avg" to "V; plain mean of adapter_voltage samples",
        "adapter_voltage_max" to "V; maximum of adapter_voltage samples",
        "adapter_voltage_before_start" to "V; last adapter_voltage sample before the first rpm sample > 0",
        "crank_voltage_min" to "V; minimum of crank_voltage samples (adapter ATRV read back-to-back in the last 5 s before the engine was seen running); null if the crank was not seen",
        "rest_voltage" to "V; first rest_voltage sample (median adapter ATRV more than 3 s before the engine started); null if the crank was not seen",
        "running_voltage_min" to "V; minimum adapter_voltage while running (latest rpm > 500, ≤ 5 s old)",
        "running_samples_below_11v" to "count; adapter_voltage samples < 11 V while running; null if none while running",
        "running_s" to "s; sum of rpm intervals (≤ 5 s) starting with rpm > 500",
        "warm_s" to "s; sum of rpm intervals (≤ 5 s) starting while warm (coolant ≥ 70 °C and rpm > 500, both ≤ 10 s old); only intervals with a coolant_1 ≤ 10 s old " +
            "count as evaluable, null if none",
        "running_module_voltage_max" to "V; maximum of module_voltage samples taken while running (latest rpm > 500, ≤ 5 s old)",
        "moving_above_80_s" to "s; sum of speed intervals (≤ 5 s) starting with speed > 80 km/h",
        "fuel_level_start" to "%; first fuel_level sample",
        "fuel_level_end" to "%; last fuel_level sample",
        "fuel_used_est_l" to "L; ESTIMATE: Σ over maf_a intervals (≤ 5 s) of maf_a / (14.7 · λ) · dt / 745 g/L, λ = latest " +
            "commanded_lambda (≤ 5 s old, else 1.0); 0 g/s while latest fuel_system_1_status = 4 and λ ≥ 1.0 (fuel cut); the sum × 1.10, " +
            "the factor that matched six full-to-full tanks at the pump (each within 4 %)",
        "fuel_est_lambda_missing_s" to "s; part of the fuel estimate's maf_a intervals with no commanded_lambda ≤ 5 s old (λ 1.0 assumed)",
        "economy_est_l_per_100km" to "L/100 km; ESTIMATE: fuel_used_est_l / trip_distance_km · 100; null when trip_distance_km < 0.5",
        "catalyst_temp_max_c" to "°C; maximum of catalyst_temp_b1s1 samples",
        "dtc_count" to "count; distinct decoded stored + pending + permanent codes from the trip-start reads and the " +
            "trip-end stored re-read (excluding none and undecodable replies); null if no DTC read answered",
        "values_per_s" to "1/s; samples with a numeric value (all sources except values the app derived from raw Honda blocks, the phone's own sensors and the " +
            "crank_voltage / rest_voltage readings taken before the start) / duration_s",
        "gap_count" to "count; intervals > 5 s between consecutive rpm samples",
        "longest_gap_s" to "s; longest interval between consecutive rpm samples",
        "honda_block_reads" to "count; raw Honda block samples (keys did_xxxx, undecoded) stored in the trip; 0 when learning was on " +
            "and none answered; null when learning was off or the trip has no honda_learning event",
    )

    private val textDocs: List<Pair<String, String>> = listOf(
        "trip_distance_source" to "text; wheels when trip_distance_km is the wheel distance (coverage ≥ 90 %), else vehicle speed",
        "dtc_codes" to "text; distinct codes, comma-separated: trip-start codes as \"P0301 (stored)\", a code seen only " +
            "in the trip-end stored re-read as \"P0420 (stored, at trip end)\"; \"none\" if the reads answered with no " +
            "codes; undecodable replies as \"raw <hex> (kind)\" with the same trip-end marking; null if no read answered",
        "dtc_scan_status" to "text; which of Mode 03 (stored), 07 (pending), 0A (permanent) answered at trip start " +
            "(Full scan / Partial scan / No scan), then \"; trip-end stored read: answered\", \"no answer\" (read " +
            "but nothing came back) or \"not attempted\" (the trip did not end by engine off or ECU silence, e.g. " +
            "stopped, paused, link lost or interrupted)",
        "readiness" to "text; raw Mode 01 PID 01 reply data bytes (hex) read at trip start",
        "honda_learning" to "text; on or off, from the trip's honda_learning event (whether this trip read Honda blocks); null if the trip has none",
        "learning_test" to "text; the guided parked test (learning_marker events): complete when its last step final_idle " +
            "ended, partial when the trip has markers but not that one (stopped, skipped or the car moved); null when the test " +
            "was not run in this trip",
        "flags" to "text; factual, \"; \"-separated: interrupted, short trip (engine_on_s < 60), N gaps > 30 s (\"1 gap > 30 s\" for one), " +
            "unlogged driving X km before this trip, GPS: no fix; null when none",
    )

    /**
     * The `learning_marker` detail that makes `learning_test` complete: the guided test's last step (`final_idle`, the
     * app's step list checks it against this) ended normally.
     */
    const val LEARNING_TEST_COMPLETE_MARKER = "final_idle:end"

    /** Summary keys that hold text (the rest are numbers): the single source of truth for exporters and the failed summary. */
    val textKeys: Set<String> = textDocs.map { it.first }.toSet()

    /** Column key → unit and how it is computed (README text). Number columns first, then text columns. */
    val columnDocs: LinkedHashMap<String, String> = LinkedHashMap<String, String>().apply { (numberDocs + textDocs).forEach { put(it.first, it.second) } }

    private class Stat {
        var n = 0
        var sum = 0.0
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY

        fun add(v: Double) {
            n++
            sum += v
            min = min(min, v)
            max = max(max, v)
        }

        val minOrNull get() = if (n > 0) min else null
        val avgOrNull get() = if (n > 0) sum / n else null
        val maxOrNull get() = if (n > 0) max else null
    }

    /** Running state of one summary; bounded by the number of channels, not by trip length. */
    private class Acc(val startMs: Long) {
        val latestV = HashMap<String, Double>()
        val latestT = HashMap<String, Long>()
        val stats = HashMap<String, Stat>()
        var numeric = 0L

        fun stat(key: String) = stats.getOrPut(key) { Stat() }

        fun latest(key: String, t: Long, maxAgeMs: Long): Double? {
            val lt = latestT[key] ?: return null
            return if (t - lt <= maxAgeMs) latestV[key] else null
        }

        fun warm(t: Long): Boolean {
            val c = latest("coolant_1", t, WARM_AGE_MS)
            val r = latest("rpm", t, WARM_AGE_MS)
            return c != null && r != null && c >= 70.0 && r > 500.0
        }

        fun idle(t: Long): Boolean {
            val s = latest("speed", t, FRESH_MS)
            val r = latest("rpm", t, FRESH_MS)
            return s != null && r != null && s <= 3.0 && r > 0.0
        }

        // speed intervals
        var prevSpeedT: Long? = null
        var prevSpeedV = 0.0
        var prevSpeedIdle = false
        var distanceKm: Double? = null
        var movingMs: Long? = null
        var movingAbove80Ms: Long? = null
        var idleMs: Long? = null
        val movingSpeed = Stat()

        // rpm intervals
        var prevRpmT: Long? = null
        var prevRpmV = 0.0
        var engineOnMs: Long? = null
        var gapCount: Int? = null
        var longGaps = 0
        var longestGapMs: Long? = null
        var engineStarted = false
        var prevRpmWarm = false
        var prevRpmWarmKnown = false
        var runningMs: Long? = null
        var warmMs: Long? = null

        // coolant, fuel level
        var coolantStart: Double? = null
        var coolantEnd: Double? = null
        var warmupS: Double? = null
        var fuelLevelStart: Double? = null
        var fuelLevelEnd: Double? = null

        // trims
        val warmStft = Stat()
        val warmLtft = Stat()
        val ltftIdle = Stat()
        val ltftCruise = Stat()

        // voltages
        var adapterBeforeStart: Double? = null
        val runningVoltage = Stat()
        var runningBelow11 = 0
        var runningModuleVoltageMax: Double? = null
        val crankVoltage = Stat()
        var restVoltage: Double? = null

        // fuel estimate
        var prevMafT: Long? = null
        var prevMafV = 0.0
        var prevLambda: Double? = null
        var prevFuelCut = false
        var fuelGrams: Double? = null
        var lambdaMissingMs: Long? = null

        // GPS
        var gpsSeen = false
        var fixT: Long? = null
        var fixLat: Double? = null
        var fixLon: Double? = null
        var fixAcc: Double? = null
        var lastFixT: Long? = null
        var lastLat = 0.0
        var lastLon = 0.0
        var gpsKm: Double? = null

        // wheel distance (Honda wheel block) with vehicle-speed fill
        private class Pending(val mid2: Long, val km: Double)
        var wheelPrevT: Long? = null
        var wheelPrevV = 0.0
        var wheelKm: Double? = null
        var fillKm = 0.0
        val wheelIntervals = ArrayDeque<LongArray>()
        val pendingFill = ArrayDeque<Pending>()

        /** Km of speed intervals still waiting for a wheel sample; read-only, unlike [finishWheel]. */
        val pendingKm: Double get() = pendingFill.sumOf { it.km }

        // car odometer, CVT, converter slip
        var odoStart: Double? = null
        var odoEnd: Double? = null
        var cvtStart: Double? = null
        var cvtEnd: Double? = null
        var atSpeedSince: Long? = null
        var coolantAtSpeedMax: Double? = null
        val speedHistory = ArrayDeque<Pair<Long, Double>>()
        val slipSteady = Stat()
        val slipMoving = Stat()
        val slipMovingValues = ArrayList<Double>()
        var slipMovingLe50 = 0

        /** Raw Honda block samples (`did_xxxx`, no value); they count here, never in [numeric] (nor do decoded or phone samples). */
        var blockReads = 0

        fun add(s: Sample) {
            if (s.source == "GPS") gpsSeen = true
            if (s.key.startsWith("did_")) blockReads++
            val v = s.value ?: return
            val t = s.tMs
            // The crank-watch readings are taken before the trip starts; they never count as trip readings.
            if (s.key == "crank_voltage") {
                crankVoltage.add(v)
                return
            }
            if (s.key == "rest_voltage") {
                if (restVoltage == null) restVoltage = v
                return
            }
            if (s.source != HondaDecoder.SOURCE && s.source != PHONE_SOURCE) numeric++
            latestV[s.key] = v
            latestT[s.key] = t
            when (s.key) {
                "speed" -> speed(t, v)
                "rpm" -> rpm(t, v)
                "coolant_1" -> {
                    stat(s.key).add(v)
                    val since = atSpeedSince
                    if (since != null && t - since >= AT_SPEED_HOLD_MS && latest("speed", t, GAP_MS) != null) {
                        coolantAtSpeedMax = maxOf(coolantAtSpeedMax ?: v, v)
                    }
                    if (coolantStart == null) coolantStart = v
                    coolantEnd = v
                    if (warmupS == null && v >= 80.0) warmupS = (t - startMs) / 1000.0
                }
                "stft_b1" -> {
                    stat(s.key).add(v)
                    if (warm(t)) warmStft.add(v)
                }
                "ltft_b1" -> {
                    stat(s.key).add(v)
                    if (warm(t)) warmLtft.add(v)
                    if (idle(t)) ltftIdle.add(v)
                    latest("speed", t, FRESH_MS)?.let { if (it >= 60.0) ltftCruise.add(v) }
                }
                "adapter_voltage" -> {
                    stat(s.key).add(v)
                    if (!engineStarted) adapterBeforeStart = v
                    val r = latest("rpm", t, FRESH_MS)
                    if (r != null && r > 500.0) {
                        runningVoltage.add(v)
                        if (v < 11.0) runningBelow11++
                    }
                }
                "module_voltage" -> {
                    stat(s.key).add(v)
                    val r = latest("rpm", t, FRESH_MS)
                    if (r != null && r > 500.0) runningModuleVoltageMax = max(runningModuleVoltageMax ?: v, v)
                }
                "fuel_level" -> {
                    if (fuelLevelStart == null) fuelLevelStart = v
                    fuelLevelEnd = v
                }
                "maf_a" -> maf(t, v)
                "wheel_speed_avg" -> wheel(t, v)
                "odometer_car" -> {
                    if (odoStart == null) odoStart = v
                    odoEnd = v
                }
                "cvt_fluid_temp" -> {
                    stat(s.key).add(v)
                    if (cvtStart == null) cvtStart = v
                    cvtEnd = v
                }
                "tc_slip_rpm" -> slip(t, v)
                "gps_lat", "gps_lon", "gps_accuracy_m" -> gps(t, s.key, v)
                else -> stat(s.key).add(v)
            }
        }

        private fun speed(t: Long, v: Double) {
            stat("speed").add(v)
            if (v > 3.0) movingSpeed.add(v)
            val pt = prevSpeedT
            if (pt != null && t - pt in 0..GAP_MS) {
                val dt = t - pt
                distanceKm = (distanceKm ?: 0.0) + prevSpeedV * dt / 3_600_000.0
                classifyFill(pt + t, prevSpeedV * dt / 3_600_000.0)
                movingMs = (movingMs ?: 0L) + if (prevSpeedV > 3.0) dt else 0L
                movingAbove80Ms = (movingAbove80Ms ?: 0L) + if (prevSpeedV > 80.0) dt else 0L
                idleMs = (idleMs ?: 0L) + if (prevSpeedV <= 3.0 && prevSpeedIdle) dt else 0L
            }
            // Since when the car has been at speed without a break (a gap in the speed readings is a break).
            atSpeedSince = if (v < AT_SPEED_KMH) null else atSpeedSince?.takeIf { pt != null && t - pt in 0..GAP_MS } ?: t
            prevSpeedT = t
            prevSpeedV = v
            prevSpeedIdle = idle(t)
            speedHistory.addLast(t to v)
            while (speedHistory.first().first < t - 12_000L) speedHistory.removeFirst()
        }

        /** A vehicle-speed interval (midpoint ×2 = [mid2]) either lies in a wheel interval, is fill, or waits for the next wheel sample. */
        private fun classifyFill(mid2: Long, km: Double) {
            val wp = wheelPrevT
            when {
                wp == null -> fillKm += km
                wheelIntervals.any { mid2 >= 2 * it[0] && mid2 <= 2 * it[1] } -> Unit
                // only a wheel interval ending within WHEEL_GAP_MS of the last wheel sample can still cover it
                mid2 >= 2 * wp && mid2 - 2 * wp <= 2 * WHEEL_GAP_MS -> pendingFill.addLast(Pending(mid2, km))
                else -> fillKm += km
            }
        }

        private fun wheel(t: Long, v: Double) {
            val pt = wheelPrevT
            val valid = pt != null && t - pt in 0..WHEEL_GAP_MS
            wheelKm = wheelKm ?: 0.0
            if (valid && pt != null) {
                wheelKm = wheelKm!! + (wheelPrevV + v) / 2.0 * (t - pt) / 3_600_000.0
                wheelIntervals.addLast(longArrayOf(pt, t))
                if (wheelIntervals.size > 16) wheelIntervals.removeFirst()
            }
            while (pendingFill.isNotEmpty() && pendingFill.first().mid2 <= 2 * t) {
                val p = pendingFill.removeFirst()
                if (!valid) fillKm += p.km
            }
            wheelPrevT = t
            wheelPrevV = v
        }

        /** Speed intervals still waiting for a wheel sample that never came are fill. */
        fun finishWheel() {
            while (pendingFill.isNotEmpty()) fillKm += pendingFill.removeFirst().km
        }

        private fun slip(t: Long, v: Double) {
            val sp = latest("speed", t, SLIP_SPEED_AGE_MS)
            var steady = false
            if (sp != null && sp >= STEADY_MIN_KMH) {
                val target = t - STEADY_LOOKBACK_MS
                val earlier = speedHistory.minByOrNull { abs(it.first - target) }
                steady = earlier != null && abs(earlier.first - target) <= STEADY_LOOKBACK_MS / 2 && abs(sp - earlier.second) <= STEADY_DELTA_KMH
            }
            if (steady) {
                slipSteady.add(v)
            } else {
                slipMoving.add(v)
                slipMovingValues += v
                if (abs(v) <= SLIP_SMALL_RPM) slipMovingLe50++
            }
        }

        private fun median(values: List<Double>): Double? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val m = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[m] else (sorted[m - 1] + sorted[m]) / 2.0
        }

        val slipMovingMedian get() = median(slipMovingValues)

        private fun rpm(t: Long, v: Double) {
            stat("rpm").add(v)
            if (v > 0.0) engineStarted = true
            val pt = prevRpmT
            if (pt != null) {
                val dt = t - pt
                longestGapMs = max(longestGapMs ?: 0L, dt)
                gapCount = (gapCount ?: 0) + if (dt > GAP_MS) 1 else 0
                if (dt > LONG_GAP_MS) longGaps++
                if (dt in 0..GAP_MS) {
                    engineOnMs = (engineOnMs ?: 0L) + if (prevRpmV > 0.0) dt else 0L
                    runningMs = (runningMs ?: 0L) + if (prevRpmV > 500.0) dt else 0L
                    if (prevRpmWarmKnown) warmMs = (warmMs ?: 0L) + if (prevRpmWarm) dt else 0L
                }
            }
            prevRpmT = t
            prevRpmV = v
            prevRpmWarm = warm(t)
            prevRpmWarmKnown = latest("coolant_1", t, WARM_AGE_MS) != null
        }

        private fun maf(t: Long, v: Double) {
            stat("maf_a").add(v)
            val pt = prevMafT
            if (pt != null && t - pt in 0..GAP_MS) {
                val dt = t - pt
                val lambda = prevLambda ?: 1.0
                val gPerS = if (prevFuelCut) 0.0 else prevMafV / (STOICH_AFR * lambda)
                fuelGrams = (fuelGrams ?: 0.0) + gPerS * dt / 1000.0
                lambdaMissingMs = (lambdaMissingMs ?: 0L) + if (prevLambda == null) dt else 0L
            }
            prevMafT = t
            prevMafV = v
            prevLambda = latest("commanded_lambda", t, FRESH_MS)
            prevFuelCut = latest("fuel_system_1_status", t, FRESH_MS) == 4.0 && (prevLambda ?: 1.0) >= 1.0
        }

        private fun gps(t: Long, key: String, v: Double) {
            if (fixT != t) {
                finishFix()
                fixT = t
            }
            when (key) {
                "gps_lat" -> fixLat = v
                "gps_lon" -> fixLon = v
                else -> fixAcc = v
            }
        }

        fun finishFix() {
            val t = fixT
            val lat = fixLat
            val lon = fixLon
            val acc = fixAcc
            fixT = null
            fixLat = null
            fixLon = null
            fixAcc = null
            if (t == null || lat == null || lon == null || acc == null || acc > GPS_MAX_ACCURACY_M) return
            val lt = lastFixT
            if (lt != null && t - lt <= GAP_MS) gpsKm = (gpsKm ?: 0.0) + haversineM(lastLat, lastLon, lat, lon) / 1000.0
            lastFixT = t
            lastLat = lat
            lastLon = lon
        }
    }

    private class Totals(
        val fuelL: Double?,
        val wheelTotal: Double?,
        val coverage: Double?,
        val useWheels: Boolean,
        val tripDistance: Double?,
        val economy: Double?,
    )

    /** Distance, fuel and economy from the accumulator; [fillKm] is the vehicle-speed fill counted so far. */
    private fun totals(a: Acc, fillKm: Double): Totals {
        val fuelL = a.fuelGrams?.let { it / PETROL_G_PER_L * FUEL_CALIBRATION }
        val wheelPart = a.wheelKm
        val wheelTotal = wheelPart?.let { it + fillKm }
        val coverage = if (wheelPart != null && wheelTotal != null && wheelTotal > 0.0) wheelPart / wheelTotal * 100.0 else null
        val useWheels = coverage != null && coverage >= WHEEL_COVERAGE_MIN_PCT
        val tripDistance = if (useWheels) wheelTotal else a.distanceKm
        val economy = if (fuelL != null && tripDistance != null && tripDistance >= 0.5) fuelL / tripDistance * 100 else null
        return Totals(fuelL, wheelTotal, coverage, useWheels, tripDistance, economy)
    }

    /**
     * Running totals of one trip for a live display, computed by the same code as [summarize]. [complete] is false when
     * the samples before the first one fed here (an earlier connection or app run) are missing.
     */
    class Live(val startMs: Long, val complete: Boolean) {
        private val acc = Acc(startMs)

        fun add(s: Sample) = acc.add(s)

        /** Totals so far; speed intervals still waiting for a wheel sample count as fill but stay pending. */
        fun snapshot(): LiveTotals {
            val t = totals(acc, acc.fillKm + acc.pendingKm)
            return LiveTotals(t.tripDistance, t.fuelL, t.economy, complete)
        }
    }

    private val dtcKinds = linkedMapOf("dtc_stored" to "stored", "dtc_pending" to "pending", "dtc_permanent" to "permanent")

    /**
     * Summarizes one trip. [closeReason] is the reason the trip was closed (e.g. `"interrupted"` when it was closed after
     * an app restart); it only feeds the `interrupted` flag.
     */
    fun summarize(
        startMs: Long,
        endMs: Long,
        samples: Sequence<Sample>,
        once: List<OncePerTripRecord>,
        events: List<TripEvent>,
        closeReason: String? = null,
    ): TripSummary {
        val a = Acc(startMs)
        for (s in samples) a.add(s)
        a.finishFix()
        a.finishWheel()

        val durationS = (endMs - startMs) / 1000.0
        val totals = totals(a, a.fillKm)
        val fuelL = totals.fuelL
        val distance = a.distanceKm
        val wheelTotal = totals.wheelTotal
        val coverage = totals.coverage
        val useWheels = totals.useWheels
        val tripDistance = totals.tripDistance
        val engineOnS = a.engineOnMs?.let { it / 1000.0 }
        fun st(key: String) = a.stats[key] ?: Stat()
        fun sec(ms: Long?) = ms?.let { it / 1000.0 }

        val n = LinkedHashMap<String, Double?>()
        n["duration_s"] = durationS
        n["engine_on_s"] = engineOnS
        n["distance_km"] = distance
        n["wheel_distance_km"] = wheelTotal
        n["wheel_distance_coverage_pct"] = coverage
        n["trip_distance_km"] = tripDistance
        n["odometer_start_km"] = a.odoStart
        n["odometer_end_km"] = a.odoEnd
        n["cvt_fluid_temp_start_c"] = a.cvtStart
        n["cvt_fluid_temp_min_c"] = st("cvt_fluid_temp").minOrNull
        n["cvt_fluid_temp_avg_c"] = st("cvt_fluid_temp").avgOrNull
        n["cvt_fluid_temp_max_c"] = st("cvt_fluid_temp").maxOrNull
        n["cvt_fluid_temp_end_c"] = a.cvtEnd
        n["cvt_ratio_min"] = st("cvt_ratio").minOrNull
        n["cvt_ratio_max"] = st("cvt_ratio").maxOrNull
        val slipAny = a.slipSteady.n + a.slipMoving.n > 0
        n["tc_slip_steady_min_rpm"] = a.slipSteady.minOrNull
        n["tc_slip_steady_avg_rpm"] = a.slipSteady.avgOrNull
        n["tc_slip_steady_max_rpm"] = a.slipSteady.maxOrNull
        n["tc_slip_steady_count"] = if (slipAny) a.slipSteady.n.toDouble() else null
        n["tc_slip_moving_min_rpm"] = a.slipMoving.minOrNull
        n["tc_slip_moving_avg_rpm"] = a.slipMoving.avgOrNull
        n["tc_slip_moving_median_rpm"] = a.slipMovingMedian
        n["tc_slip_moving_max_rpm"] = a.slipMoving.maxOrNull
        n["tc_slip_moving_count"] = if (slipAny) a.slipMoving.n.toDouble() else null
        n["tc_slip_moving_le50_count"] = if (slipAny) a.slipMovingLe50.toDouble() else null
        n["gps_distance_km"] = a.gpsKm
        n["moving_s"] = sec(a.movingMs)
        n["idle_s"] = sec(a.idleMs)
        n["speed_min_kmh"] = st("speed").minOrNull
        n["speed_avg_kmh"] = st("speed").avgOrNull
        n["speed_moving_avg_kmh"] = a.movingSpeed.avgOrNull
        n["speed_max_kmh"] = st("speed").maxOrNull
        n["rpm_min"] = st("rpm").minOrNull
        n["rpm_avg"] = st("rpm").avgOrNull
        n["rpm_max"] = st("rpm").maxOrNull
        n["coolant_start_c"] = a.coolantStart
        n["coolant_min_c"] = st("coolant_1").minOrNull
        n["coolant_avg_c"] = st("coolant_1").avgOrNull
        n["coolant_max_c"] = st("coolant_1").maxOrNull
        n["coolant_max_at_speed_c"] = a.coolantAtSpeedMax
        n["coolant_end_c"] = a.coolantEnd
        n["warmup_s"] = a.warmupS
        n["stft_avg"] = st("stft_b1").avgOrNull
        n["ltft_avg"] = st("ltft_b1").avgOrNull
        n["ltft_idle_avg"] = a.ltftIdle.avgOrNull
        n["ltft_cruise_avg"] = a.ltftCruise.avgOrNull
        n["warm_stft_min"] = a.warmStft.minOrNull
        n["warm_stft_avg"] = a.warmStft.avgOrNull
        n["warm_stft_max"] = a.warmStft.maxOrNull
        n["warm_ltft_min"] = a.warmLtft.minOrNull
        n["warm_ltft_avg"] = a.warmLtft.avgOrNull
        n["warm_ltft_max"] = a.warmLtft.maxOrNull
        fun minAvgMax(min: String, avg: String, max: String, key: String) {
            n[min] = st(key).minOrNull
            n[avg] = st(key).avgOrNull
            n[max] = st(key).maxOrNull
        }
        minAvgMax("load_min", "load_avg", "load_max", "engine_load")
        minAvgMax("maf_min_gs", "maf_avg_gs", "maf_max_gs", "maf_a")
        minAvgMax("map_min_kpa", "map_avg_kpa", "map_max_kpa", "map")
        minAvgMax("throttle_min", "throttle_avg", "throttle_max", "throttle")
        n["iat_avg_c"] = st("iat_1").avgOrNull
        n["iat_max_c"] = st("iat_1").maxOrNull
        n["baro_avg_kpa"] = st("baro").avgOrNull
        minAvgMax("module_voltage_min", "module_voltage_avg", "module_voltage_max", "module_voltage")
        minAvgMax("adapter_voltage_min", "adapter_voltage_avg", "adapter_voltage_max", "adapter_voltage")
        n["adapter_voltage_before_start"] = a.adapterBeforeStart
        n["crank_voltage_min"] = a.crankVoltage.minOrNull
        n["rest_voltage"] = a.restVoltage
        n["running_voltage_min"] = a.runningVoltage.minOrNull
        n["running_samples_below_11v"] = if (a.runningVoltage.n > 0) a.runningBelow11.toDouble() else null
        n["running_s"] = sec(a.runningMs)
        n["warm_s"] = sec(a.warmMs)
        n["running_module_voltage_max"] = a.runningModuleVoltageMax
        n["moving_above_80_s"] = sec(a.movingAbove80Ms)
        n["fuel_level_start"] = a.fuelLevelStart
        n["fuel_level_end"] = a.fuelLevelEnd
        n["fuel_used_est_l"] = fuelL
        n["fuel_est_lambda_missing_s"] = sec(a.lambdaMissingMs)
        n["economy_est_l_per_100km"] = totals.economy
        n["catalyst_temp_max_c"] = st("catalyst_temp_b1s1").maxOrNull
        val dtc = dtcSummary(once, closeReason)
        n["dtc_count"] = dtc.count?.toDouble()
        n["values_per_s"] = if (durationS > 0) a.numeric / durationS else null
        n["gap_count"] = a.gapCount?.toDouble()
        n["longest_gap_s"] = sec(a.longestGapMs)

        val learning = events.firstOrNull { it.type == "honda_learning" }?.detail?.takeIf { it == "on" || it == "off" }
        n["honda_block_reads"] = if (learning == "on") a.blockReads.toDouble() else null

        val flags = mutableListOf<String>()
        if (closeReason == "interrupted" || events.any { it.type == "app_restart" }) flags += "interrupted"
        if (engineOnS != null && engineOnS < 60.0) flags += "short trip"
        if (a.longGaps == 1) flags += "1 gap > 30 s" else if (a.longGaps > 1) flags += "${a.longGaps} gaps > 30 s"
        events.filter { it.type == "unlogged_driving" }.forEach { flags += "unlogged driving ${it.detail} km before this trip" }
        if (!a.gpsSeen) flags += "GPS: no fix"

        val tx = LinkedHashMap<String, String?>()
        tx["trip_distance_source"] = if (useWheels) "wheels" else "vehicle speed"
        tx["dtc_codes"] = dtc.codes
        tx["dtc_scan_status"] = dtc.status
        tx["readiness"] = once.filter { it.kind == "readiness" && base(it.code) == "raw" }
            .joinToString("; ") { prefixOf(it.code) + it.value }.ifEmpty { null }
        tx["honda_learning"] = learning
        tx["learning_test"] = learningTest(events)
        tx["flags"] = flags.joinToString("; ").ifEmpty { null }
        return TripSummary(n, tx)
    }

    /** `complete` once the guided test's last step ended in this trip, `partial` for any other marker, null for none. */
    private fun learningTest(events: List<TripEvent>): String? {
        val markers = events.filter { it.type == "learning_marker" }
        return when {
            markers.isEmpty() -> null
            markers.any { it.detail == LEARNING_TEST_COMPLETE_MARKER } -> "complete"
            else -> "partial"
        }
    }

    private class DtcSummary(val codes: String?, val status: String, val count: Int?)

    private fun base(code: String) = code.substringAfterLast(':')
    private fun prefixOf(code: String) = if (':' in code) code.substringBeforeLast(':') + ":" else ""

    private val rawDtc = Regex("^(.*:)?raw(?::([A-Za-z_]+))?$")

    /** Close reasons after which the recorder re-reads stored codes (its trip-end read); any other reason skips it. */
    private val endReadReasons = setOf("engine_off", "no_response", "idle_disconnect")

    /**
     * Trip-start DTC reads as listed; trip-end re-reads only add codes not seen at start. [closeReason] null means
     * unknown (treated as attempted).
     */
    private fun dtcSummary(once: List<OncePerTripRecord>, closeReason: String?): DtcSummary {
        val startAnswered = HashSet<String>()
        var endAnswered = false
        // entry text without the label → (kind label, seen at start)
        val entries = LinkedHashMap<Pair<String, String>, Boolean>()
        val distinct = HashSet<String>()
        for (r in once) {
            val label = dtcKinds[r.kind] ?: continue
            val raw = rawDtc.matchEntire(r.code)
            val atEnd = (raw?.groupValues?.get(2)?.ifEmpty { null } ?: r.value) == "trip_end"
            if (atEnd) endAnswered = true else startAnswered += r.kind
            val entry = when {
                raw != null -> raw.groupValues[1] + "raw " + r.value
                r.code.substringAfterLast(':') == "none" -> null
                else -> r.code.also { distinct += it }
            } ?: continue
            val k = entry to label
            entries[k] = (entries[k] ?: false) || !atEnd
        }
        val attempted = closeReason == null || closeReason in endReadReasons
        val endText = "; trip-end stored read: " + when {
            endAnswered -> "answered"
            attempted -> "no answer"
            else -> "not attempted"
        }
        val which = dtcKinds.keys.filter { it in startAnswered }.joinToString(", ") { dtcKinds.getValue(it) }
        val status = when {
            startAnswered.isEmpty() -> "No scan (ECU did not answer)"
            startAnswered.size == dtcKinds.size -> "Full scan at trip start: $which"
            else -> "Partial scan at trip start: $which"
        } + endText
        if (startAnswered.isEmpty() && !endAnswered) return DtcSummary(null, status, null)
        val codes = entries.entries.joinToString(", ") { (k, atStart) ->
            "${k.first} (${k.second}${if (atStart) "" else ", at trip end"})"
        }
        return DtcSummary(codes.ifEmpty { "none" }, status, distinct.size)
    }

    private fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val h = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * EARTH_RADIUS_M * asin(sqrt(min(1.0, h)))
    }
}

/** Keeps the [TripSummarizer.Live] totals of the current trip across recorder instances (one per connection). */
class LiveTotalsKeeper {
    private var live: TripSummarizer.Live? = null

    @Synchronized
    fun forTrip(startedMs: Long, tripAlreadyOpen: Boolean): TripSummarizer.Live {
        live?.let { if (it.startMs == startedMs) return it }
        return TripSummarizer.Live(startedMs, complete = !tripAlreadyOpen).also { live = it }
    }

    /** Forgets [dropped] (after a failed feed) so a reconnect cannot be handed a half-fed instance. No-op for any other instance. */
    @Synchronized
    fun discard(dropped: TripSummarizer.Live?) {
        if (dropped != null && live === dropped) live = null
    }
}
