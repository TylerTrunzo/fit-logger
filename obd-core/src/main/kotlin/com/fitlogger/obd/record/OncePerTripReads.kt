package com.fitlogger.obd.record

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.EcuInfo
import com.fitlogger.obd.headerName
import com.fitlogger.obd.honda.BlockId
import com.fitlogger.obd.pids.decodeDtcs
import com.fitlogger.obd.record.Recorder.Companion.hex

// Once-per-trip reads of the trip recorder: readiness, DTCs, Mode 06, Mode 09 and Honda identification.

private fun Recorder.once(kind: String, code: String, value: String) = sink.oncePerTrip(OncePerTripRecord(clock(), kind, code, value))

private fun Recorder.prefix(ecu: EcuInfo, report: DiscoveryReport) =
    if (report.ecus.size > 1) headerName(ecu.responseHeader) + ":" else ""

/** Readiness, DTCs, Mode 06 and Mode 09 for every ECU. Returns the codes found (stored, pending, permanent). */
internal suspend fun Recorder.onceReads(report: DiscoveryReport): List<String> {
    val codes = LinkedHashSet<String>()
    for (ecu in report.ecus) {
        val pre = prefix(ecu, report)
        if (0x01 in ecu.mode01Pids) {
            val p = request(ecu, "0101")
            if (p != null && p.size >= 3 && p[0] == 0x41.toByte() && p[1] == 0x01.toByte()) {
                val a = p[2].toInt() and 0xFF
                once("readiness", pre + "mil", if (a and 0x80 != 0) "1" else "0")
                once("readiness", pre + "dtc_count", (a and 0x7F).toString())
                once("readiness", pre + "raw", hex(p.copyOfRange(2, p.size)))
            }
        }
        codes += dtcRead(ecu, report, "03", "dtc_stored", "trip_start")
        codes += dtcRead(ecu, report, "07", "dtc_pending", "trip_start")
        codes += dtcRead(ecu, report, "0A", "dtc_permanent", "trip_start")
        for (mid in ecu.mode06Mids.sorted()) {
            requestAll(ecu, "06%02X".format(mid))?.forEach { once("mode06", pre + "%02X".format(mid), hex(it)) }
        }
        for (pid in ecu.mode09Pids.sorted()) {
            requestAll(ecu, "09%02X".format(pid))?.forEach { m ->
                once("mode09", pre + "%02X".format(pid), hex(m))
                if (pid == 0x02) parseVin(m)?.let { once("mode09", pre + "vin", it) }
            }
        }
    }
    return codes.toList()
}

/** One `honda_id` record per identification block that answers: code `<module>:<DID>` (`0E:F110`), value = data hex. */
internal suspend fun Recorder.hondaIdReads(ids: List<BlockId>) {
    for (id in ids) readBlock(id)?.let { once("honda_id", "%s:%04X".format(id.module, id.did), hex(it)) }
}

/**
 * One record per code, one `none` record, or one `raw:<when>` record (value = the reply hex) if the reply is malformed.
 * [value] says when (`trip_start` / `trip_end`); a raw record carries it in its code instead.
 */
internal suspend fun Recorder.dtcRead(ecu: EcuInfo, report: DiscoveryReport, cmd: String, kind: String, value: String): List<String> {
    val p = request(ecu, cmd) ?: return emptyList()
    val pre = prefix(ecu, report)
    val codes = decodeDtcs(p)
    when {
        codes == null -> once(kind, pre + "raw:" + value, hex(p))
        codes.isEmpty() -> once(kind, pre + "none", value)
        else -> codes.forEach { once(kind, pre + it, value) }
    }
    return codes.orEmpty()
}

private fun parseVin(p: ByteArray): String? {
    if (p.size < 20 || p[0] != 0x49.toByte() || p[1] != 0x02.toByte()) return null
    val s = String(p, p.size - 17, 17, Charsets.ISO_8859_1)
    return s.takeIf { t -> t.all { it.code in 0x20..0x7E } }
}
