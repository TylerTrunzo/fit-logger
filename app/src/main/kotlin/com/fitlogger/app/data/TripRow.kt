package com.fitlogger.app.data

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.headerName
import kotlinx.serialization.json.Json

/** Builds the stored trip row from a discovery report (pure, so it is unit-tested without a database). */
object TripRow {
    fun from(startMs: Long, utcOffsetMin: Int, zoneId: String, report: DiscoveryReport, appVersion: String): TripEntity {
        val info = report.adapterInfo
        return TripEntity(
            startMs = startMs,
            endMs = null,
            utcOffsetMin = utcOffsetMin,
            zoneId = zoneId,
            closeReason = null,
            vin = report.vin,
            // ATDPN is read right after ATSP6 is set; the protocol discovery actually settled on wins when recorded.
            protocol = info["PROTOCOL"] ?: info["ATDPN_AUTO"] ?: info["ATDPN"],
            adapterId = info["STDI"],
            adapterFirmware = info["ATI"],
            supportedPids = supportedPids(report),
            discoveryJson = Json.encodeToString(DiscoveryReport.serializer(), report),
            appVersion = appVersion,
            shortTrip = false,
        )
    }

    fun supportedPids(report: DiscoveryReport): String = report.ecus.joinToString("; ") { e ->
        headerName(e.responseHeader) + ":" + e.mode01Pids.sorted().joinToString(",") { "%02X".format(it) }
    }
}
