package com.fitlogger.obd.export

import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.pids.Tier
import com.fitlogger.obd.record.TripSummarizer

/** The export's README, as Markdown and as (Section, Item, Detail) rows for a README sheet. */
object Readme {
    private fun rate(t: Tier) = when (t) {
        Tier.FAST -> "every round (~3–10 per s)"
        Tier.MEDIUM -> "every 1 s"
        Tier.SLOW -> "every 15 s"
    }

    private fun pidHex(pid: Int) = "%02X".format(pid)

    private val nonPidKeys = listOf("adapter_voltage", "gps_lat", "gps_lon", "gps_alt_m", "gps_speed_kmh", "gps_bearing_deg", "gps_accuracy_m")

    fun sheetRows(appVersion: String, exportedAtUtc: String, rangeText: String): List<List<String>> {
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
        add("Rules", "Gaps", "A reading that was not received is an empty cell.")
        add("Rules", "Units", "Metric (km, km/h, °C, kPa, g/s, V, %, s); the unit is in the column name.")
        add("Rules", "Timestamps", "Stored as UTC. Local times use the UTC offset stored with each trip, not the phone's current zone. Drive ID is the trip start in that local time.")
        add("Rules", "Odometer", "Entered by the owner only. A trip uses a reading within 15 min before its start (or in its first 5 min) and within 15 min after its end; otherwise the cell is empty. Never extrapolated.")
        add("Rules", "Fuel estimate", "fuel_used_est_l and economy_est_l_per_100km are estimates from MAF, commanded lambda and fuel-cut status. Check them against full-to-full fill-ups before relying on them.")
        add("Sheets", "OBD Vehicle Health", "One row per trip, columns match the master workbook. CVT min/avg/max C and the Steady TC gap columns (and TC gap sample count) are blank until Phase 2. Assessment is blank: the app does not interpret.")
        add("Sheets", "OBD Metrics", "One row per channel per trip, columns match the master workbook. Normalized values equal raw values (metric source).")
        add("Sheets", "Trip Summary", "One row per trip with every summary column below.")
        add("Sheets", "All Readings", "Per-second readings: trip_id, drive_id, time_local, then one column per channel (key and unit in the name, GPS included). Continues on All Readings 2, 3... past Excel's row limit.")
        add("Sheets", "Codes & Tests", "Once-per-trip reads: stored, pending and permanent DTCs, readiness, Mode 06 tests and Mode 09 info, as received.")
        add("Sheets", "Events", "Trip and connection events. Events between trips have no trip_id; their local time uses the offset of the nearest exported trip (utc_offset_min column).")
        add("Sheets", "Odometer", "Odometer readings the owner entered (km, and the unit they were typed in), for the master workbook's Settings.")
        add("Sheets", "README", "This sheet.")
        for (p in PidCatalog.all) for (c in p.channels) {
            add("Channels", c.key, "${c.label}; unit ${c.unit}; PID ${pidHex(p.pid)}; tier ${p.tier} (${rate(p.tier)}); formula ${p.formula}")
        }
        add("Raw readings", "pid_xx (lowercase hex, e.g. pid_0c)", "An undecodable reply for that PID: the value is empty and the raw data bytes are stored as hex in the raw column. PIDs 41 and 9F are always stored this way (raw only).")
        add("Raw readings", "mode01_raw", "A Mode 01 reply that could not be split or matched to its PID (multi-PID reply or single reply): value empty, the whole reply stored as hex in the raw column.")
        for (k in nonPidKeys) {
            val c = PidCatalog.channel(k) ?: continue
            val how = if (k == "adapter_voltage") "adapter ATRV read every 15 s" else "phone GPS"
            add("Channels", c.key, "${c.label}; unit ${c.unit}; $how")
        }
        for ((k, doc) in TripSummarizer.columnDocs) add("Summary columns", k, doc)
        return r
    }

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
