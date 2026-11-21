package com.fitlogger.obd.pids

private const val LETTERS = "PCBU"

/**
 * Decodes a Mode 03 / 07 / 0A reply (`43|47|4A NN` then 2 bytes per code) into codes such as `P0301`.
 * The `0000` padding entries are skipped. Returns null if the reply is malformed.
 */
fun decodeDtcs(payload: ByteArray): List<String>? {
    if (payload.size < 2) return null
    val mode = payload[0].toInt() and 0xFF
    if (mode != 0x43 && mode != 0x47 && mode != 0x4A) return null
    val count = payload[1].toInt() and 0xFF
    if (payload.size != 2 + 2 * count) return null
    val out = ArrayList<String>()
    for (k in 0 until count) {
        val hi = payload[2 + 2 * k].toInt() and 0xFF
        val lo = payload[3 + 2 * k].toInt() and 0xFF
        if (hi == 0 && lo == 0) continue
        val letter = LETTERS[hi shr 6]
        val digit = (hi shr 4) and 0x3
        out.add("%c%d%01X%02X".format(letter, digit, hi and 0x0F, lo))
    }
    return out
}
