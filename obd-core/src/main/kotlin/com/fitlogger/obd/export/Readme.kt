package com.fitlogger.obd.export

import com.fitlogger.obd.honda.HondaDecoder
import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.pids.Tier
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.warn.LiveAlerts
import com.fitlogger.obd.warn.WarningRules

/** The export's README, as Markdown and as (Section, Item, Detail) rows for a README sheet. */
object Readme {
    private fun rate(t: Tier) = when (t) {
        Tier.FAST -> "every round (about 3 per s on this car; more with Faster recording on)"
        Tier.MEDIUM -> "every 1 s"
        Tier.SLOW -> "every 15 s"
    }

    private fun pidHex(pid: Int) = "%02X".format(pid)

    /** How a non-PID channel is made: adapter voltage, phone GPS, or one of the phone's own sensors. */
    internal fun nonPidHow(key: String): String = when (key) {
        "adapter_voltage" -> "adapter ATRV read every 15 s"
        "crank_voltage" -> "adapter ATRV, read back-to-back while waiting for the engine; the last 5 s before the engine was seen running; the per-trip CSV keeps every reading (All Readings averages per second, which smooths the dip)"
        "rest_voltage" -> "median adapter ATRV more than 3 s before the engine started"
        "phone_accel_x", "phone_accel_y", "phone_accel_z" ->
            "phone sensor (accelerometer), phone axes not car axes, includes gravity; mean of each second"
        "phone_gyro_x", "phone_gyro_y", "phone_gyro_z" ->
            "phone sensor (gyroscope), phone axes not car axes; mean of each second"
        "phone_lin_accel_max" ->
            "phone sensor (linear acceleration, gravity removed), phone axes not car axes; largest vector magnitude within each second"
        "phone_pressure" -> "phone sensor (barometer); mean of each second"
        "phone_battery_pct", "phone_battery_temp" -> "phone battery reading, every 15 s"
        "phone_charging" -> "phone battery reading, every 15 s; 1 = plugged in, 0 = not"
        "phone_thermal" -> "phone thermal status from Android, every 15 s; 0 none, 1 light, 2 moderate, 3 severe, 4 critical, 5 emergency, 6 shutdown"
        else -> "phone GPS"
    }

    /**
     * [binMs]: the length of one All Readings row, 1000 for the normal workbook; shorter for the detailed one, which
     * then gets a row saying so.
     */
    fun sheetRows(appVersion: String, exportedAtUtc: String, rangeText: String, binMs: Long = 1000L): List<List<String>> {
        val r = ArrayList<List<String>>()
        fun add(section: String, item: String, detail: String) { r += listOf(section, item, detail) }
        add("Export", "App version", appVersion)
        add("Export", "Exported at (UTC)", exportedAtUtc)
        add("Export", "Trips", rangeText)
        add("Vehicle", "Car", "2019 Honda Fit EX CVT")
        add("Vehicle", "Adapter", "OBDLink MX+ (Bluetooth Classic)")
        add("Vehicle", "Protocol", "ISO 15765-4 CAN 29-bit 500 kbps")
        add("Vehicle", "Engine ECU response header", "18DAF10E")
        add("Rules", "Per-second readings", "Numeric readings are averaged within each UTC second. A channel with no reading in a second is an empty cell, never 0 or a repeated value; seconds with no reading at all are omitted.")
        if (binMs < 1000L) {
            add("Rules", "Detailed export", "This workbook was exported with \"More detail\": All Readings has a row per ${binText(binMs)} instead of per second (up to ${1000 / binMs} rows a second), and time_local is the start of that ${binText(binMs)}, shown with thousandths of a second (a reading's exact time is in the Full zip's per-trip CSV). Readings are averaged only within that ${binText(binMs)}, so nearly every reading keeps its own row. A row holds only the channels read in that moment: the engine's main readings come about 3 times a second, most others once a second or less, so most cells of a row are empty. That is not a gap in the recording. The other sheets are the same as in the normal export.")
        }
        add("Rules", "Gaps", "A reading that was not received is an empty cell.")
        add("Rules", "Units", "Metric (km, km/h, °C, kPa, g/s, V, %, s); the unit is in the column name.")
        add("Rules", "Timestamps", "Stored as UTC. Local times use the UTC offset stored with each trip, not the phone's current zone. Drive ID is the trip start in that local time.")
        add("Rules", "Odometer", "The car's own odometer reading (read from the instrument cluster during trips) is used first, the owner's typed reading as fallback. A typed reading is used only if it is within 15 min before its start (or in its first 5 min) and within 15 min after its end; otherwise the cell is empty. Never extrapolated.")
        add("Rules", "Fuel estimate", "fuel_used_est_l and economy_est_l_per_100km are estimates from MAF, commanded lambda and fuel-cut status, raised by 10 % since v0.5.9: without that they read 9.5 % below the pump over six full-to-full tanks (6 to 11 % each); with it each of those tanks is within 4 %. Still an estimate.")
        add("Sheets", "OBD Vehicle Health", "One row per trip, columns match the master workbook. Flags / anomalies ends with \"; warnings: \" and the trip's warning details when it has any. Start and End odometer km are the car's own reading when the app read it, else the odometer the owner typed. Trip distance km is the wheel distance when the wheel speeds covered at least 90 % of the trip, else the vehicle-speed distance; Distance method says which. CVT min/avg/max C and the Steady TC gap columns (and TC gap sample count) are blank when the trip has no Honda data. Assessment is blank: the app does not interpret.")
        add("Sheets", "Drive Context", "One row per trip, the master workbook's DriveContextTable columns. CVT end C and the Moving TC columns are blank when the trip has no Honda data. Scanner fuel used US gal is fuel_used_est_l converted to US gallons (the only non-metric value in the export) and is an estimate. Notes / source is the owner's tags and note, then the app version and trip id.")
        add("Sheets", "Warnings", "One row per warning: trip_id, drive_id, time_local, rule, kind (live = raised during the drive, after_trip = worked out when the trip closed), value, threshold, detail. Rules and thresholds are under Warning rules.")
        add("Sheets", "OBD Metrics", "One row per channel per trip, columns match the master workbook. Normalized values equal raw values (metric source).")
        add("Sheets", "Trip Summary", "One row per trip with every summary column below, then the weather, tags, note and warning count columns.")
        add("Sheets", "All Readings", "Per-second readings: trip_id, drive_id, time_local, then one column per channel (key and unit in the name, GPS included). Continues on All Readings 2, 3... past Excel's row limit.")
        add("Sheets", "Codes & Tests", "Once-per-trip reads: stored, pending and permanent DTCs, readiness, Mode 06 tests and Mode 09 info, as received. The meaning column (last) is filled for trouble codes only; meanings are generic SAE descriptions from the app's built-in table, not read from the car, and maker-specific codes have none.")
        add("Sheets", "Events", "Trip and connection events. Events between trips have no trip_id; their local time uses the offset of the nearest exported trip (utc_offset_min column).")
        add("Sheets", "Odometer", "Odometer readings the owner entered (km, and the unit they were typed in), for the master workbook's Settings.")
        add("Sheets", "Fuel-ups", "Every fill-up the owner entered (not limited to the exported trips); the zip also has it as fuel_ups.csv. Columns: time_local, litres, total_price, full, odometer_km, odometer_source (car, typed or none), economy_l_per_100km and note. Economy is real full-to-full: litres since the previous full fill divided by the distance between the two odometer readings, shown on the full fill that closes the tank; empty for the first full fill, partial fills, a missing odometer or a tank under 50 km.")
        add("Sheets", "README", "This sheet.")
        add("Weather", "Source", "Weather is external model data from Open-Meteo (open-meteo.com), looked up for the trip's start and end hour at its start and end location rounded to about 1 km. It is not measured by the car or the app. Empty when weather is switched off, there was no location or the lookup failed.")
        add("Owner entries", "Tags and notes", "Tags and notes are entered by the owner in the app; the app never adds them. Tags are separated by ; in the tags column.")
        add("Warning rules", "Purpose", "Warnings are derived from the readings by fixed rules, not read from the car. A rule whose input is missing produces nothing.")
        add("Warning rules", "Warning: ltft", "After trip: average warm long-term fuel trim outside ±${WarningRules.LTFT_LIMIT_PCT} % with at least ${WarningRules.LTFT_MIN_WARM_S} s warm running.")
        add("Warning rules", "Warning: charging", "After trip: at least ${WarningRules.CHARGING_MIN_RUNNING_S} s of engine running and module voltage never above ${WarningRules.CHARGING_MAX_V} V. Live: module voltage below ${LiveAlerts.LOW_V} V for ${LiveAlerts.LOW_V_HOLD_MS / 1000} s with rpm above ${LiveAlerts.RUNNING_RPM}.")
        add("Warning rules", "Warning: coolant", "After trip, two checks. At any speed: maximum coolant above ${WarningRules.COOLANT_FIXED_C} °C. At speed: coolant_max_at_speed_c (the maximum once the car had stayed at ${TripSummarizer.AT_SPEED_KMH} km/h or more for ${TripSummarizer.AT_SPEED_HOLD_MS / 1000} s) above the median of that figure over the last ${WarningRules.COOLANT_HISTORY} warm trips (each warm for at least ${WarningRules.WARM_TRIP_S} s) plus ${WarningRules.COOLANT_MARGIN_C} °C, once ${WarningRules.COOLANT_LEARN_TRIPS} such trips exist. Until v0.5.9 the trip's overall maximum was compared instead, which raised this warning in traffic jams: at a crawl the radiator fan lets coolant swing up to about 96 °C by design. Live: coolant at or above ${LiveAlerts.OVERHEAT_C} °C for ${LiveAlerts.OVERHEAT_HOLD_MS / 1000} s.")
        add("Warning rules", "Warning: cvt", "Since v0.6.0, needs the Honda readings. After trip: maximum CVT fluid temperature above ${WarningRules.CVT_LIMIT_C} °C. Live: CVT fluid at or above ${LiveAlerts.CVT_HOT_C} °C for ${LiveAlerts.CVT_HOT_HOLD_MS / 1000} s. Both limits are the app's own, not Honda's: they sit well above the ${WarningRules.CVT_USUAL_MAX_C} °C this car's fluid has reached in slow traffic (95 to 96 °C on motorway climbs), so a warning means hotter than anything recorded before.")
        add("Warning rules", "Warning: dtc", "A trouble code in the trip's stored, pending or permanent codes that the previous trip did not have (after trip), or the check-engine light turning on (live).")
        add("Warning rules", "Warning: misfire", "After trip: the Mode 06 misfire count of one cylinder rose over three trips in a row and is at least ${WarningRules.MISFIRE_MARGIN} above every other cylinder.")
        add("Drive profile", "Rule", "Drive profile (Drive Context sheet) is worked out from the trip's own data: Unknown when there is no speed data (moving_s empty or 0); Short warm-up when coolant never reached ${WorkbookSheets.WARM_COOLANT_C.toInt()} °C or the trip lasted under ${(WorkbookSheets.SHORT_TRIP_S / 60).toInt()} min; otherwise by the share of moving time above 80 km/h (moving_above_80_s / moving_s): ${(WorkbookSheets.HIGHWAY_SHARE * 100).toInt()} % or more is Highway, under ${(WorkbookSheets.URBAN_SHARE * 100).toInt()} % is Urban, anything between is Mixed. The owner's tags do not change it.")
        for (p in PidCatalog.all) for (c in p.channels) {
            add("Channels", c.key, "${c.label}; unit ${c.unit}; PID ${pidHex(p.pid)}; tier ${p.tier} (${rate(p.tier)}); formula ${p.formula}")
        }
        add("Decoded channels", "Source", "Source decoded: readings worked out from the raw Honda blocks (did_xxxx) of the same trip with the formulas below; byte numbers start at 0 after the 62 DD DD reply header. Trips recorded before v0.5.0 are decoded the same way when exported. A reading that cannot be worked out is empty, never 0.")
        add("Decoded channels", "Wheel speed factor", "The wheel speed factor 1.60 (km/h per count) was measured against GPS; the wheel distance is checked against GPS and vehicle speed the same way.")
        add("Decoded channels", "CVT fluid temperature", "cvt_fluid_temp is the CVT fluid temperature. How it was checked: it reads within a few degrees of the coolant temperature after the car stood overnight, it warms more slowly than the coolant and settles at 72-84 °C on the motorway, and it is coded like the proven coolant and intake air bytes beside it. It was never compared with a thermometer, so treat the hottest readings as accurate to a few degrees.")
        for (c in HondaDecoder.channels) {
            add("Decoded channels", c.key, "${c.label}; unit ${c.unit}; ${c.how}; ${if (c.confirmed) "confirmed" else "unconfirmed"}")
        }
        add("Raw readings", "pid_xx (lowercase hex, e.g. pid_0c)", "An undecodable reply for that PID: the value is empty and the raw data bytes are stored as hex in the raw column. PIDs 41 and 9F are always stored this way (raw only).")
        add("Raw readings", "mode01_raw", "A Mode 01 reply that could not be split or matched to its PID (multi-PID reply or single reply): value empty, the whole reply stored as hex in the raw column.")
        add("Raw readings", "did_xxxx (4 lowercase hex digits, e.g. did_f110)", "A raw Honda data block read with Mode 22 (data identifier XXXX) during a trip while Honda learning is on (did_7022, the car's odometer, is recorded on every trip even with Honda learning off). It is undecoded: the value is empty and the block's data bytes (after the 62 XX XX reply header) are stored as upper-case hex in the raw column. Never a decoded value. They appear in the per-trip CSVs and the database file, not in the per-second sheets (they have no value).")
        add("Raw readings", "Source 18DAF10E", "The engine/CVT computer (the engine ECU's response header). Its did_ blocks come from this module.")
        add("Raw readings", "Source 18DAF128", "The stability control (VSA) module. Its did_ blocks come from this module.")
        add("Events", "quick_replies", "Only on trips recorded with Settings > Faster recording on, written when the trip ends: how many requests were sent with a reply-line count, how many answers were dropped, how many counted requests got no answer, how many requests went back to plain for being slower, and the average time of a counted and of a plain answer. With the setting on the app adds one digit to a request it has already seen answered whole: the number of lines that answer had, so the adapter stops waiting once it has them. The digit goes to the adapter only; the car is asked exactly the same. quick_reply_dropped: a counted answer was not one complete answer to its own request (usually longer than counted); it was dropped, never stored, and that request is asked plainly again. quick_reply_failed: a counted request got no answer twice and is asked plainly from then on. quick_replies_off: three answers were dropped, three requests failed that way, or the adapter did not accept a line count at all, so the rest of that connection asked without counts. quick_reply_slower: a request whose counted answer took longer than its plain one twice in a row is asked plainly from then on (written for the first five such requests only).")
        add("Events", "low_storage", "Written at a trip start when the phone had little free space left (the detail says how much). The owner also got a notification.")
        add("Raw readings", "honda_learning event", "Events sheet and events.csv: written right after trip_start, detail on or off: whether this trip read Honda blocks. The trip summary's honda_learning column repeats it.")
        add("Raw readings", "learning_marker events", "Events sheet and events.csv: written by the guided parked test (Live → Learning test) on the trip it ran in, at the moment each step started or ended, so block bytes can be matched to known changes (A/C on, fan speed, headlights, selector position, held rpm...). Detail is <step>:start, <step>:end, <step>:skipped (the owner skipped it, e.g. no seat heater) or aborted:moving (the car moved and the test stopped). Rev steps end with the measured average rpm, e.g. rev_2000:end rpm=2010. The trip summary's learning_test column says complete or partial.")
        add("Raw readings", "honda_id records", "Codes & Tests, kind honda_id: once per trip, the Honda identification blocks that answered; code is module:DID (e.g. 0E:F110), value is the data bytes as hex, undecoded.")
        add("Raw readings", "poll_stat for blocks", "The database's poll_stat table counts block requests (answered and unanswered) under pid = 0x220000 | DID, e.g. DID 2610 is pid 0x222610. Negative or missing replies are only counted there, never stored as samples.")
        for (k in PidCatalog.nonPidKeys) {
            val c = PidCatalog.channel(k) ?: continue
            add("Channels", c.key, "${c.label}; unit ${c.unit}; ${nonPidHow(k)}")
        }
        for ((k, doc) in TripSummarizer.columnDocs) add("Summary columns", k, doc)
        for ((k, doc) in WorkbookSheets.contextColumnDocs) add("Summary columns", k, doc)
        return r
    }

    private fun binText(binMs: Long) = if (binMs == 200L) "fifth of a second" else "$binMs ms"

    fun markdown(appVersion: String, exportedAtUtc: String, rangeText: String): String {
        val sb = StringBuilder("# OBD trip export\n")
        var section = ""
        for ((s, item, detail) in sheetRows(appVersion, exportedAtUtc, rangeText)) {
            if (s != section) {
                section = s
                sb.append("\n## ").append(s).append("\n\n")
            }
            sb.append("- **").append(item).append("**: ").append(detail).append('\n')
        }
        return sb.toString()
    }
}
