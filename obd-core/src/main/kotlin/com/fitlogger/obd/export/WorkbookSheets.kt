package com.fitlogger.obd.export

import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.record.TripSummary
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
    private const val DISTANCE_METHOD = "Speed integration (PID 0D), gaps > 5 s excluded"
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

    fun healthRow(meta: TripMeta, s: TripSummary): List<Any?> {
        val n = s.numbers
        fun num(k: String): Double? = n[k]
        fun dtcStatus(): String? {
            val status = s.texts["dtc_scan_status"]
            val codes = s.texts["dtc_codes"]
            return if (codes != null) (status ?: "") + "; codes: " + codes else status
        }
        return listOf(
            driveId(meta.startMs, meta.utcOffsetMin), ExcelDate(meta.startMs, meta.utcOffsetMin),
            meta.startOdometerKm, meta.endOdometerKm, num("duration_s")?.let { it / 60.0 }, num("distance_km"),
            num("coolant_min_c"), num("coolant_avg_c"), num("coolant_max_c"),
            null, null, null,
            num("rpm_min"), num("rpm_avg"), num("rpm_max"),
            num("speed_min_kmh"), num("speed_avg_kmh"), num("speed_max_kmh"),
            num("adapter_voltage_min"), num("adapter_voltage_avg"), num("adapter_voltage_max"),
            num("running_voltage_min"), num("running_samples_below_11v"),
            num("warm_stft_min"), num("warm_stft_avg"), num("warm_stft_max"),
            num("warm_ltft_min"), num("warm_ltft_avg"), num("warm_ltft_max"),
            null, null, null, null,
            DISTANCE_METHOD, null, s.texts["flags"], meta.sourceFile, dtcStatus(),
            num("maf_min_gs"), num("maf_avg_gs"), num("maf_max_gs"),
            num("map_min_kpa"), num("map_avg_kpa"), num("map_max_kpa"),
            num("load_min"), num("load_avg"), num("load_max"),
            num("throttle_min"), num("throttle_avg"), num("throttle_max"),
        )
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
        val textKeys = setOf("dtc_codes", "dtc_scan_status", "readiness", "flags")
        all.filter { it !in textKeys } to all.filter { it in textKeys }
    }

    /** Lead columns, then every number column (key carries its unit), then every text column. */
    fun summaryHeader(): List<String> = leadColumns + numberKeys.first + numberKeys.second

    fun summaryRow(meta: TripMeta, s: TripSummary): List<Any?> =
        listOf(
            meta.tripId, driveId(meta.startMs, meta.utcOffsetMin),
            localTime(meta.startMs, meta.utcOffsetMin, "yyyy-MM-dd HH:mm:ss"),
            localTime(meta.endMs, meta.utcOffsetMin, "yyyy-MM-dd HH:mm:ss"),
            meta.utcOffsetMin, meta.closeReason, meta.startOdometerKm, meta.endOdometerKm,
        ) + numberKeys.first.map { s.numbers[it] } + numberKeys.second.map { s.texts[it] }

    /**
     * Start = latest reading within 15 min before the trip start (or during its first 5 min); end = earliest reading
     * within 15 min after the trip end. Never extrapolated.
     */
    fun odometerFor(tripStartMs: Long, tripEndMs: Long, readings: List<OdometerReading>): Pair<Double?, Double?> {
        val start = readings.filter { it.tMs in (tripStartMs - 15 * MIN_MS)..(tripStartMs + 5 * MIN_MS) }.maxByOrNull { it.tMs }
        val end = readings.filter { it.tMs in tripEndMs..(tripEndMs + 15 * MIN_MS) }.minByOrNull { it.tMs }
        return start?.km to end?.km
    }
}
