package com.fitlogger.obd.export

import com.fitlogger.obd.fuel.FillUp
import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.record.TripSummary
import com.fitlogger.obd.warn.Warning
import com.fitlogger.obd.weather.WeatherHour
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** An odometer value the owner typed in. [km] is metric; [enteredUnit] is what they entered it in. */
data class OdometerReading(val tMs: Long, val utcOffsetMin: Int, val km: Double, val enteredUnit: String)

data class TripMeta(
    val tripId: Long,
    val startMs: Long,
    val endMs: Long,
    val utcOffsetMin: Int,
    val closeReason: String,
    val startOdometerKm: Double?,
    val endOdometerKm: Double?,
    val sourceFile: String,
)

private fun localTime(ms: Long, offsetMin: Int, pattern: String): String =
    DateTimeFormatter.ofPattern(pattern).format(Instant.ofEpochMilli(ms).atOffset(ZoneOffset.ofTotalSeconds(offsetMin * 60)))

/** The workbook's Drive ID: trip start in the trip's own local time, `yyyy-MM-dd HH-mm-ss`. */
fun driveId(startMs: Long, utcOffsetMin: Int): String = localTime(startMs, utcOffsetMin, "yyyy-MM-dd HH-mm-ss")

object WorkbookSheets {
    private const val METHOD_SPEED = "Speed integration (PID 0D), gaps > 5 s excluded"
    private const val METHOD_WHEELS = "Wheel speeds (VSA 4004), PID 0D speed in gaps"
    private const val MIN_MS = 60_000L

    val healthHeader: List<String> = listOf(
        "Drive ID", "Date", "Start odometer km", "End odometer km", "Session elapsed min", "Trip distance km",
        "Coolant min C", "Coolant avg C", "Coolant max C", "CVT min C", "CVT avg C", "CVT max C",
        "RPM min", "RPM avg", "RPM max", "Speed min km/h", "Speed avg km/h", "Speed max km/h",
        "OBD voltage min", "OBD voltage avg", "OBD voltage max", "Running voltage min", "Running samples <11V",
        "Warm STFT min %", "Warm STFT avg %", "Warm STFT max %", "Warm LTFT min %", "Warm LTFT avg %", "Warm LTFT max %",
        "Steady TC gap min rpm", "Steady TC gap avg rpm", "Steady TC gap max rpm", "TC gap sample count",
        "Distance method", "Assessment", "Flags / anomalies", "Canonical source", "DTC scan status",
        "MAF min g/s", "MAF avg g/s", "MAF max g/s", "MAP min kPa", "MAP avg kPa", "MAP max kPa",
        "Load min %", "Load avg %", "Load max %", "Throttle min %", "Throttle avg %", "Throttle max %",
    )

    fun healthRow(meta: TripMeta, s: TripSummary, c: TripContext): List<Any?> {
        val n = s.numbers
        fun num(k: String): Double? = n[k]
        fun dtcStatus(): String? {
            val status = s.texts["dtc_scan_status"]
            val codes = s.texts["dtc_codes"]
            return if (codes != null) (status ?: "") + "; codes: " + codes else status
        }
        return listOf(
            driveId(meta.startMs, meta.utcOffsetMin), ExcelDate(meta.startMs, meta.utcOffsetMin),
            num("odometer_start_km") ?: meta.startOdometerKm, num("odometer_end_km") ?: meta.endOdometerKm,
            num("duration_s")?.let { it / 60.0 }, num("trip_distance_km") ?: num("distance_km"),
            num("coolant_min_c"), num("coolant_avg_c"), num("coolant_max_c"),
            num("cvt_fluid_temp_min_c"), num("cvt_fluid_temp_avg_c"), num("cvt_fluid_temp_max_c"),
            num("rpm_min"), num("rpm_avg"), num("rpm_max"),
            num("speed_min_kmh"), num("speed_avg_kmh"), num("speed_max_kmh"),
            num("adapter_voltage_min"), num("adapter_voltage_avg"), num("adapter_voltage_max"),
            num("running_voltage_min"), num("running_samples_below_11v"),
            num("warm_stft_min"), num("warm_stft_avg"), num("warm_stft_max"),
            num("warm_ltft_min"), num("warm_ltft_avg"), num("warm_ltft_max"),
            num("tc_slip_steady_min_rpm"), num("tc_slip_steady_avg_rpm"), num("tc_slip_steady_max_rpm"), num("tc_slip_steady_count"),
            if (s.texts["trip_distance_source"] == "wheels") METHOD_WHEELS else METHOD_SPEED, null, flagsWithWarnings(s.texts["flags"], c.warnings), meta.sourceFile, dtcStatus(),
            num("maf_min_gs"), num("maf_avg_gs"), num("maf_max_gs"),
            num("map_min_kpa"), num("map_avg_kpa"), num("map_max_kpa"),
            num("load_min"), num("load_avg"), num("load_max"),
            num("throttle_min"), num("throttle_avg"), num("throttle_max"),
        )
    }

    /** The existing flags, then `warnings: ` and the trip's warning details; unchanged when there are no warnings. */
    private fun flagsWithWarnings(flags: String?, warnings: List<Warning>): String? {
        if (warnings.isEmpty()) return flags
        val text = "warnings: " + warnings.joinToString(" | ") { it.detail }
        return if (flags.isNullOrEmpty()) text else "$flags; $text"
    }

    val metricsHeader: List<String> = listOf(
        "Drive ID", "PID", "Source unit", "Sample count", "Raw minimum", "Raw average", "Raw maximum", "First value",
        "Last value", "Time-span coverage", "Largest gap sec", "Normalized minimum", "Normalized average",
        "Normalized maximum", "Normalization",
    )

    fun metricsRows(meta: TripMeta, stats: List<ChannelStat>): List<List<Any?>> = stats.map { st ->
        val ch = PidCatalog.channel(st.key)
        listOf(
            driveId(meta.startMs, meta.utcOffsetMin), ch?.label ?: st.key, ch?.unit ?: "", st.count, st.min, st.avg, st.max,
            st.first, st.last, st.coverage, st.largestGapS, st.min, st.avg, st.max, "None (metric source)",
        )
    }

    private val leadColumns = listOf(
        "trip_id", "drive_id", "start_local", "end_local", "utc_offset_min", "close_reason", "start_odometer_km", "end_odometer_km",
    )
    private val numberKeys = TripSummarizer.columnDocs.keys.toList().let { all ->
        all.filter { it !in TripSummarizer.textKeys } to all.filter { it in TripSummarizer.textKeys }
    }

    /** Trip Summary columns after the summary ones, and `trip_context.csv`'s columns after trip_id and drive_id. */
    val contextColumns: List<String> = listOf(
        "weather_start_temp_c", "weather_start_humidity_pct", "weather_start_precip_mm", "weather_start_code",
        "weather_end_temp_c", "weather_end_humidity_pct", "weather_end_precip_mm", "weather_end_code",
        "weather_provider", "tags", "note", "warning_count",
    )

    /** What each [contextColumns] entry holds, for the README. */
    val contextColumnDocs: Map<String, String> = linkedMapOf(
        "weather_start_temp_c" to "°C; Open-Meteo model value for the hour of the trip start at its location rounded to about 1 km (external data, not measured by the car); empty when not fetched",
        "weather_start_humidity_pct" to "%; same source and hour as weather_start_temp_c",
        "weather_start_precip_mm" to "mm; precipitation in that hour, same source",
        "weather_start_code" to "WMO weather code of that hour, same source",
        "weather_end_temp_c" to "°C; same as weather_start_temp_c for the hour of the trip end",
        "weather_end_humidity_pct" to "%; same source and hour as weather_end_temp_c",
        "weather_end_precip_mm" to "mm; precipitation in that hour, same source",
        "weather_end_code" to "WMO weather code of that hour, same source",
        "weather_provider" to "Where the weather came from (Open-Meteo); empty when there is none",
        "tags" to "Tags the owner put on the trip, separated by ;",
        "note" to "The note the owner wrote for the trip",
        "warning_count" to "Number of warnings (live and after-trip) recorded for the trip; see the Warnings sheet",
    )

    private fun weatherCells(w: WeatherHour?): List<Any?> = listOf(w?.temperatureC, w?.humidityPct, w?.precipitationMm, w?.weatherCode)

    /** The [contextColumns] values of one trip. */
    fun contextCells(c: TripContext): List<Any?> =
        weatherCells(c.weatherStart) + weatherCells(c.weatherEnd) +
            listOf(c.weatherProvider, c.tags.joinToString(";").ifEmpty { null }, c.note, c.warnings.size)

    /** Lead columns, then every number column (key carries its unit), then every text column, then [contextColumns]. */
    fun summaryHeader(): List<String> = leadColumns + numberKeys.first + numberKeys.second + contextColumns

    fun summaryRow(meta: TripMeta, s: TripSummary, c: TripContext): List<Any?> =
        listOf(
            meta.tripId, driveId(meta.startMs, meta.utcOffsetMin),
            localTime(meta.startMs, meta.utcOffsetMin, "yyyy-MM-dd HH:mm:ss"),
            localTime(meta.endMs, meta.utcOffsetMin, "yyyy-MM-dd HH:mm:ss"),
            meta.utcOffsetMin, meta.closeReason, meta.startOdometerKm, meta.endOdometerKm,
        ) + numberKeys.first.map { s.numbers[it] } + numberKeys.second.map { s.texts[it] } + contextCells(c)

    val warningsHeader: List<String> = listOf("trip_id", "drive_id", "time_local", "rule", "kind", "value", "threshold", "detail")

    /** One Warnings row; [time] is the warning's local time in the caller's format (an Excel date or text). */
    fun warningRow(meta: TripMeta, w: Warning, time: Any?): List<Any?> = listOf(
        meta.tripId, driveId(meta.startMs, meta.utcOffsetMin), time, w.rule, if (w.live) "live" else "after_trip", w.value, w.threshold, w.detail,
    )

    /** `trip_context.csv`'s columns. */
    val tripContextHeader: List<String> = listOf("trip_id", "drive_id") + contextColumns

    fun tripContextRow(meta: TripMeta, c: TripContext): List<Any?> =
        listOf<Any?>(meta.tripId, driveId(meta.startMs, meta.utcOffsetMin)) + contextCells(c)

    /** Drive profile rule (design §8): coolant that never reached this, or a trip shorter than [SHORT_TRIP_S], is a short warm-up. */
    const val WARM_COOLANT_C = 70.0
    const val SHORT_TRIP_S = 600.0
    /** Share of moving time above 80 km/h: at least this is Highway, below [URBAN_SHARE] is Urban, else Mixed. */
    const val HIGHWAY_SHARE = 0.5
    const val URBAN_SHARE = 0.15
    private const val LITRES_PER_US_GALLON = 3.785411784

    val driveContextHeader: List<String> = listOf(
        "Drive ID", "Drive profile", "Coolant end C", "CVT end C", "Module voltage min V", "Module voltage avg V",
        "Module voltage max V", "Moving TC median gap rpm", "Moving TC sample count", "Moving samples <=50 rpm",
        "Scanner fuel used US gal", "Notes / source",
    )

    /** One of the master workbook's list values: Short warm-up, Urban, Highway, Mixed, Unknown. Derived from the trip's own data only. */
    fun driveProfile(s: TripSummary): String {
        val moving = s.numbers["moving_s"]
        if (moving == null || moving <= 0.0) return "Unknown"
        val coolantMax = s.numbers["coolant_max_c"]
        val duration = s.numbers["duration_s"]
        if ((coolantMax != null && coolantMax < WARM_COOLANT_C) || (duration != null && duration < SHORT_TRIP_S)) return "Short warm-up"
        val share = (s.numbers["moving_above_80_s"] ?: return "Unknown") / moving
        return when {
            share >= HIGHWAY_SHARE -> "Highway"
            share < URBAN_SHARE -> "Urban"
            else -> "Mixed"
        }
    }

    /** CVT and torque-converter columns are blank for trips without Honda data. */
    fun driveContextRow(meta: TripMeta, s: TripSummary, c: TripContext, appVersion: String): List<Any?> {
        fun num(k: String): Double? = s.numbers[k]
        val notes = listOfNotNull(
            c.tags.joinToString(";").ifEmpty { null }, c.note,
            if (num("cvt_fluid_temp_end_c") != null || num("cvt_fluid_temp_max_c") != null) "CVT temperature unconfirmed" else null,
            "Fit Logger $appVersion, trip ${meta.tripId}",
        )
        return listOf(
            driveId(meta.startMs, meta.utcOffsetMin), driveProfile(s), num("coolant_end_c"), num("cvt_fluid_temp_end_c"),
            num("module_voltage_min"), num("module_voltage_avg"), num("module_voltage_max"),
            num("tc_slip_moving_median_rpm"), num("tc_slip_moving_count"), num("tc_slip_moving_le50_count"), num("fuel_used_est_l")?.let { it / LITRES_PER_US_GALLON }, notes.joinToString("; "),
        )
    }

    /**
     * Start = latest reading within 15 min before the trip start (or during its first 5 min, never past the trip end); end = earliest reading
     * within 15 min after the trip end. Never extrapolated.
     */
    fun odometerFor(tripStartMs: Long, tripEndMs: Long, readings: List<OdometerReading>): Pair<Double?, Double?> {
        val start = readings.filter { it.tMs in (tripStartMs - 15 * MIN_MS)..(minOf(tripStartMs + 5 * MIN_MS, tripEndMs)) }.maxByOrNull { it.tMs }
        val end = readings.filter { it.tMs in tripEndMs..(tripEndMs + 15 * MIN_MS) }.minByOrNull { it.tMs }
        return start?.km to end?.km
    }

    val fuelUpsHeader: List<String> = listOf(
        "time_local", "litres", "total_price", "full", "odometer_km", "odometer_source", "economy_l_per_100km", "note",
    )

    /** One Fuel-ups row; [local] is the fill-up's local time in the caller's format. [economy] is null when it cannot be worked out. */
    fun fuelUpRow(f: FillUp, economy: Double?, local: Any): List<Any?> =
        listOf(local, f.litres, f.totalPrice, f.full, f.odometerKm, f.odometerSource, economy, f.note)
}
