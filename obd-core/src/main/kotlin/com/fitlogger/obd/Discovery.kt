package com.fitlogger.obd

import kotlinx.serialization.Serializable

@Serializable
data class EcuInfo(
    val responseHeader: Int,
    val mode01Pids: Set<Int>,
    val mode06Mids: Set<Int>,
    val mode09Pids: Set<Int>,
)

@Serializable
data class DiscoveryReport(
    val adapterInfo: Map<String, String>,
    val ecus: List<EcuInfo>,
    val vin: String?,
    val multiPidSupported: Boolean,
    val meanResponseMs: Double?,
)

/** Asks the car what it supports. Never throws on adapter-level failures; a dead transport's IOException propagates. */
object Discovery {
    private const val PROBE_TIMEOUT_MS = 500L
    private const val AUTO_SEARCH_TIMEOUT_MS = 20_000L
    private const val MONITOR_MS = 3_000L
    private const val LATE_MONITOR_MS = 2_000L
    private const val SLOW_TIMEOUT_MS = 4_000L
    private val INIT = listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATSP6")
    private val INFO = listOf("ATI", "STDI", "ATDPN", "ATRV")

    suspend fun run(session: ElmSession, clock: () -> Long): DiscoveryReport {
        val times = mutableListOf<Long>()

        suspend fun obd(cmd: String, timeoutMs: Long = 2000): ElmResponse {
            val t0 = clock()
            val r = session.command(cmd, timeoutMs)
            if (r is ElmResponse.Lines) times += clock() - t0
            return r
        }

        fun payloads(r: ElmResponse): Map<Int, ByteArray> =
            if (r is ElmResponse.Lines) reassemble(parseCanLines(r.lines)) else emptyMap()

        session.command("ATZ", 3000)
        INIT.forEach { session.command(it) }
        val info = LinkedHashMap<String, String>()
        INFO.forEach { info[it] = session.command(it).raw }

        // Functional broadcast, then physical probes for headers that did not answer.
        val found = sortedSetOf<Int>()
        session.command("ATSH7DF")
        payloads(obd("0100")).forEach { (h, p) -> if (isReply(p, 0x41, 0x00)) found += h }
        for (req in 0x7E0..0x7E7) {
            if (req + 8 in found) continue
            session.command("ATSH%03X".format(req))
            payloads(obd("0100", PROBE_TIMEOUT_MS)).forEach { (h, p) -> if (h == req + 8 && isReply(p, 0x41, 0x00)) found += h }
        }

        // Nothing on 11-bit CAN. Some cars (e.g. the owner's 2019 Honda Fit, per Car Scanner) use 29-bit CAN IDs:
        // functional requests go to 18DB33F1 and ECUs answer from 18DAF1xx. Try 500 kbps, then 250 kbps.
        if (found.isEmpty()) {
            for (protocol in listOf("7", "9")) {
                session.command("ATSP$protocol")
                session.command("ATSHDB33F1")
                payloads(obd("0100")).forEach { (h, p) -> if (h > 0x7FF && isReply(p, 0x41, 0x00)) found += h }
                if (found.isNotEmpty()) {
                    info["PROTOCOL"] = "ATSP$protocol"
                    break
                }
            }
            if (found.isEmpty()) session.command("ATSP6")
        }

        // Nothing answered within the adapter's default ~100-200 ms reply window. A car whose replies come later
        // looks exactly like this (bus fine, no CAN errors, NO DATA). First listen right after a request to catch
        // a late reply, then retry with adaptive timing off and the longest reply timeout (ATSTFF, about 1 s).
        // These timing settings stay in effect for the rest of the session if they work.
        if (found.isEmpty()) {
            session.command("ATCSM1") // silent monitoring: never acknowledge frames
            session.command("ATSH7DF")
            obd("0100")
            info["LATE_REPLY_MONITOR"] = session.monitor(LATE_MONITOR_MS)
            session.command("ATAT0")
            session.command("ATSTFF")
            payloads(obd("0100", SLOW_TIMEOUT_MS)).forEach { (h, p) -> if (isReply(p, 0x41, 0x00)) found += h }
            info["SLOW_TIMING"] = if (found.isEmpty()) "no reply" else "replied: " + found.joinToString { headerName(it) }
        }

        // Nothing answered on CAN 11-bit/500k: let the adapter search every protocol itself, and record what it picked.
        if (found.isEmpty()) {
            // ATD restores the default header too (a leftover 11-bit header would break the 29-bit part of the search).
            session.command("ATD")
            listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATSP0").forEach { session.command(it) }
            payloads(obd("0100", AUTO_SEARCH_TIMEOUT_MS)).forEach { (h, p) -> if (isReply(p, 0x41, 0x00)) found += h }
            info["ATDPN_AUTO"] = session.command("ATDPN").raw
        }

        // Still nothing: record read-only bus diagnostics so the transcript shows whether the adapter
        // can hear the car's CAN bus at all, its CAN error counters, and its stored settings.
        if (found.isEmpty()) {
            session.command("ATSP6")
            info["MONITOR_CAN11"] = session.monitor(MONITOR_MS)
            info["ATCS"] = session.command("ATCS").raw
            info["ATPPS"] = session.command("ATPPS").raw
        }

        suspend fun walk(header: Int, mode: Int, reply: Int): Set<Int> {
            val out = LinkedHashSet<Int>()
            var base = 0x00
            while (base <= 0xE0) {
                val p = payloads(obd("%02X%02X".format(mode, base)))[header]
                if (p == null || !isReply(p, reply, base)) break
                val bits = p.copyOfRange(2, 6)
                out += decodeSupportedBitmap(base, bits)
                if (base + 0x20 !in out) break
                base += 0x20
            }
            return out.filterTo(LinkedHashSet()) { it % 0x20 != 0 }
        }

        val ecus = found.map { resp ->
            session.command(requestHeaderCommand(resp))
            EcuInfo(resp, walk(resp, 0x01, 0x41), walk(resp, 0x06, 0x46), walk(resp, 0x09, 0x49))
        }

        var vin: String? = null
        for (e in ecus) {
            session.command(requestHeaderCommand(e.responseHeader))
            vin = parseVin(payloads(obd("0902"))[e.responseHeader])
            if (vin != null) break
        }

        var multi = false
        val first = ecus.firstOrNull()
        if (first != null && 0x0C in first.mode01Pids && 0x0D in first.mode01Pids) {
            session.command(requestHeaderCommand(first.responseHeader))
            val p = payloads(obd("010C0D"))[first.responseHeader]
            multi = p != null && p.size == 6 && p[0] == 0x41.toByte() && p[1] == 0x0C.toByte() && p[4] == 0x0D.toByte()
        }

        return DiscoveryReport(info, ecus, vin, multi, times.takeIf { it.isNotEmpty() }?.average())
    }

    private fun isReply(p: ByteArray, mode: Int, id: Int) =
        p.size >= 6 && p[0] == mode.toByte() && p[1] == id.toByte()

    private fun parseVin(p: ByteArray?): String? {
        if (p == null || p.size < 20 || p[0] != 0x49.toByte() || p[1] != 0x02.toByte()) return null
        val s = String(p, p.size - 17, 17, Charsets.ISO_8859_1)
        return s.takeIf { t -> t.all { it.code in 0x20..0x7E } }
    }
}
