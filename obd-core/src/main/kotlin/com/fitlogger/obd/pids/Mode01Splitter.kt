package com.fitlogger.obd.pids

/** Learns a PID's data length from a single-PID reply `41 PP data…`; null if [singlePidPayload] is not a `41` reply. */
fun learnLength(singlePidPayload: ByteArray): Int? =
    if (singlePidPayload.size >= 2 && singlePidPayload[0] == 0x41.toByte()) singlePidPayload.size - 2 else null

/**
 * Splits a multi-PID Mode 01 reply `41 PP data PP data…` into data per PID using the known [lengths].
 * Returns null if it is not a `41` reply, any PID's length is unknown, or the bytes do not line up exactly
 * (trailing or missing bytes mean the lengths are misaligned).
 */
fun splitMode01(payload: ByteArray, lengths: Map<Int, Int>): Map<Int, ByteArray>? {
    if (payload.size < 2 || payload[0] != 0x41.toByte()) return null
    val out = LinkedHashMap<Int, ByteArray>()
    var i = 1
    while (i < payload.size) {
        val pid = payload[i].toInt() and 0xFF
        val len = lengths[pid] ?: return null
        val end = i + 1 + len
        if (end > payload.size) return null
        out[pid] = payload.copyOfRange(i + 1, end)
        i = end
    }
    return out
}
