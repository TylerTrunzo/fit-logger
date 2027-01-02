package com.fitlogger.obd

/** Which set of diagnostic services a session may request. Adapter (AT/ST) commands are shared by both. */
enum class GuardProfile { TRIP, SCAN }

/**
 * The single read-only gate between the app and the car. A command passes only if its characters are safe and it is
 * either an exact, adapter-configuring AT/ST command or a read-only OBD/UDS request of an allowed shape.
 * Anything else (including AT/ST commands that could put arbitrary bytes on the bus, such as `STPX`) is refused.
 */
object CommandGuard {
    private val SAFE_CHARS: Set<Char> = (('0'..'9') + ('A'..'Z') + ('a'..'z') + " ?<>.,=:".toList()).toSet()

    /** Adapter commands that only configure or query the adapter, matched whole (spaces removed, upper case). */
    private val ADAPTER_COMMANDS: List<Regex> = listOf(
        "ATZ", "ATD", "ATE0", "ATL0", "ATS0", "ATH1", "ATAT[012]", "ATST[0-9A-F]{2}", "ATSP[0-9]", "ATDPN",
        "ATSH(?:[0-9A-F]{3}|[0-9A-F]{6})", "ATCS", "ATCSM1", "ATRV", "ATI", "ATPPS", "ATMA", "STDI",
        "ATCRA(?:[0-9A-F]{3}|[0-9A-F]{8})?",
    ).map { Regex(it) }

    private val TRIP_SERVICES = setOf(0x01, 0x03, 0x06, 0x07, 0x09, 0x0A, 0x22)
    private val SCAN_SERVICES = TRIP_SERVICES + setOf(0x02, 0x19, 0x1A, 0x21, 0x22, 0x24)

    fun allowed(cmd: String, profile: GuardProfile): Boolean {
        if (!cmd.all { it in SAFE_CHARS }) return false
        val n = cmd.replace(" ", "").uppercase()
        if (n.isEmpty()) return false
        if (n.startsWith("AT") || n.startsWith("ST")) return ADAPTER_COMMANDS.any { it.matches(n) }
        if (!n.all { it in '0'..'9' || it in 'A'..'F' }) return false
        if (n.length % 2 != 0) return withLineCount(n, profile)
        return request(n, profile)
    }

    /**
     * A Mode 01 or Mode 22 request followed by one hex digit 1 to F. The digit is for the adapter and never reaches
     * the car: it is the number of reply lines to wait for, so the adapter answers as soon as it has them instead of
     * waiting for replies that do not come. The request in front of it must pass on its own.
     */
    private fun withLineCount(n: String, profile: GuardProfile): Boolean {
        val request = n.dropLast(1)
        if (n.last() == '0' || request.length < 4) return false
        return request.take(2) in LINE_COUNT_SERVICES && request(request, profile)
    }

    private val LINE_COUNT_SERVICES = setOf("01", "22")

    private fun request(n: String, profile: GuardProfile): Boolean {
        val bytes = n.chunked(2).map { it.toInt(16) }
        val service = bytes[0]
        val services = if (profile == GuardProfile.SCAN) SCAN_SERVICES else TRIP_SERVICES
        if (service !in services) return false
        val args = bytes.size - 1
        return when (service) {
            0x01 -> args in 1..6
            0x06, 0x09, 0x21, 0x1A -> args == 1
            0x03, 0x07, 0x0A -> args == 0
            0x02, 0x22, 0x24 -> args == 2
            0x19 -> args in 1..6 && bytes[1] in 0x01..0x7F
            else -> false
        }
    }
}
