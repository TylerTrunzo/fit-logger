package com.fitlogger.obd

/** One CAN frame: 11-bit or 29-bit [header] plus [data] bytes, including the ISO-TP PCI byte. */
class CanFrame(val header: Int, val data: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is CanFrame && header == other.header && data.contentEquals(other.data)

    override fun hashCode(): Int = 31 * header + data.contentHashCode()

    override fun toString(): String = "CanFrame(%s, %s)".format(headerName(header), data.joinToString("") { "%02X".format(it) })
}

private val CAN11_LINE = Regex("^[0-9A-Fa-f]{3}(?:[0-9A-Fa-f]{2})+$")
private val CAN29_LINE = Regex("^[0-9A-Fa-f]{8}(?:[0-9A-Fa-f]{2})+$")

/** Highest 11-bit CAN ID; anything above is a 29-bit ID. */
private const val MAX_11BIT = 0x7FF

/** `7E8` for 11-bit headers, `18DAF110` for 29-bit ones. */
fun headerName(header: Int): String = if (header in 0..MAX_11BIT) "%03X".format(header) else "%08X".format(header)

/**
 * The adapter command that addresses requests to the ECU answering with [responseHeader]:
 * 11-bit `7E8` → `ATSH7E0`; 29-bit `18DAF1xx` → `ATSHDAxxF1` (priority byte 18 is the adapter default).
 */
fun requestHeaderCommand(responseHeader: Int): String =
    if (responseHeader in 0..MAX_11BIT) "ATSH%03X".format(responseHeader - 8)
    else "ATSHDA%02XF1".format(responseHeader and 0xFF)

/**
 * Parses adapter lines (headers on, spaces off). 11-bit lines are a 3-hex-digit header plus whole bytes (odd
 * length); 29-bit lines are an 8-hex-digit header plus whole bytes (even length). Anything else is skipped.
 */
fun parseCanLines(lines: List<String>): List<CanFrame> = lines.mapNotNull { raw ->
    val line = raw.trim()
    val headerLen = when {
        CAN11_LINE.matches(line) -> 3
        CAN29_LINE.matches(line) -> 8
        else -> return@mapNotNull null
    }
    val data = ByteArray((line.length - headerLen) / 2) { line.substring(headerLen + it * 2, headerLen + 2 + it * 2).toInt(16).toByte() }
    CanFrame(line.substring(0, headerLen).toLong(16).toInt(), data)
}

private class Assembly(val expected: Int) {
    val buffer = java.io.ByteArrayOutputStream()
    var nextSeq = 1
}

/**
 * Walks [frames] and calls [onMessage] for each completed ISO-TP message (PCI bytes removed). [onFirstFrame] is
 * called when a first frame of a multi-frame message arrives for a header. Incomplete, out-of-sequence, or
 * orphaned messages are dropped.
 */
private fun parseIsoTp(
    frames: List<CanFrame>,
    onFirstFrame: (Int) -> Unit,
    onMessage: (Int, ByteArray) -> Unit,
) {
    val open = HashMap<Int, Assembly>()
    for (f in frames) {
        val d = f.data
        if (d.isEmpty()) continue
        val type = (d[0].toInt() and 0xF0) shr 4
        val low = d[0].toInt() and 0x0F
        when (type) {
            0 -> {
                open.remove(f.header)
                if (low >= 1 && d.size - 1 >= low) onMessage(f.header, d.copyOfRange(1, 1 + low))
            }
            1 -> {
                onFirstFrame(f.header)
                open.remove(f.header)
                if (d.size < 2) continue
                val len = (low shl 8) or (d[1].toInt() and 0xFF)
                val a = Assembly(len)
                a.buffer.write(d, 2, minOf(d.size - 2, len))
                if (a.buffer.size() >= len) onMessage(f.header, a.buffer.toByteArray()) else open[f.header] = a
            }
            2 -> {
                val a = open[f.header] ?: continue
                if (low != a.nextSeq) {
                    open.remove(f.header)
                    continue
                }
                a.nextSeq = (a.nextSeq + 1) and 0x0F
                a.buffer.write(d, 1, minOf(d.size - 1, a.expected - a.buffer.size()))
                if (a.buffer.size() >= a.expected) {
                    onMessage(f.header, a.buffer.toByteArray())
                    open.remove(f.header)
                }
            }
        }
    }
}

/**
 * Reassembles ISO-TP messages per header, returning the last completed payload per header with PCI bytes removed.
 * Incomplete, out-of-sequence, or orphaned messages are dropped.
 */
fun reassemble(frames: List<CanFrame>): Map<Int, ByteArray> {
    val done = LinkedHashMap<Int, ByteArray>()
    parseIsoTp(frames, onFirstFrame = { done.remove(it) }, onMessage = { h, p -> done[h] = p })
    return done
}

/**
 * Like [reassemble] but keeps every completed message per header in arrival order (Mode 06 and Mode 09 can
 * answer with several messages).
 */
fun reassembleAll(frames: List<CanFrame>): Map<Int, List<ByteArray>> {
    val done = LinkedHashMap<Int, MutableList<ByteArray>>()
    parseIsoTp(frames, onFirstFrame = {}, onMessage = { h, p -> done.getOrPut(h) { mutableListOf() }.add(p) })
    return done
}
