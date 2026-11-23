package com.fitlogger.obd.pids

/** One on-board monitoring test result from a Mode 06 reply (standardized or manufacturer test, raw integers). */
data class Mode06Test(val mid: Int, val tid: Int, val uasid: Int, val value: Int, val min: Int, val max: Int)

/** Parser for Mode 06 (on-board monitoring test results) replies. Read-only; decoding only. */
object Mode06 {
    private const val GROUP_BYTES = 8

    /**
     * Parses a CAN-format reply `46 MID` followed by 8-byte groups `TID UASID VALhi VALlo MINhi MINlo MAXhi MAXlo`
     * (hex, spaces allowed). Returns null if it is not a `46` reply or the length is not 2 + 8n.
     */
    fun parse(hex: String): List<Mode06Test>? {
        val clean = hex.filterNot { it.isWhitespace() }
        if (clean.length % 2 != 0 || !clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        val b = IntArray(clean.length / 2) { clean.substring(2 * it, 2 * it + 2).toInt(16) }
        if (b.size < 2 || b[0] != 0x46 || (b.size - 2) % GROUP_BYTES != 0) return null
        val mid = b[1]
        return (2 until b.size step GROUP_BYTES).map { i ->
            Mode06Test(
                mid = mid,
                tid = b[i],
                uasid = b[i + 1],
                value = b[i + 2] * 256 + b[i + 3],
                min = b[i + 4] * 256 + b[i + 5],
                max = b[i + 6] * 256 + b[i + 7],
            )
        }
    }
}
