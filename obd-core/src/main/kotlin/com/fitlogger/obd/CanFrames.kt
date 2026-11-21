package com.fitlogger.obd

/** One CAN frame: 11-bit [header] plus [data] bytes, including the ISO-TP PCI byte. */
class CanFrame(val header: Int, val data: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is CanFrame && header == other.header && data.contentEquals(other.data)

    override fun hashCode(): Int = 31 * header + data.contentHashCode()

    override fun toString(): String = "CanFrame(%03X, %s)".format(header, data.joinToString("") { "%02X".format(it) })
}

private val CAN_LINE = Regex("^[0-9A-Fa-f]{3}(?:[0-9A-Fa-f]{2})+$")

/** Parses adapter lines (headers on, spaces off); lines that are not a 3-hex-digit header plus whole hex bytes are skipped. */
fun parseCanLines(lines: List<String>): List<CanFrame> = lines.mapNotNull { raw ->
    val line = raw.trim()
    if (!CAN_LINE.matches(line)) return@mapNotNull null
    val data = ByteArray((line.length - 3) / 2) { line.substring(3 + it * 2, 5 + it * 2).toInt(16).toByte() }
    CanFrame(line.substring(0, 3).toInt(16), data)
}

private class Assembly(val expected: Int) {
    val buffer = java.io.ByteArrayOutputStream()
    var nextSeq = 1
}

/**
 * Reassembles ISO-TP messages per header, returning payloads with PCI bytes removed.
 * Incomplete, out-of-sequence, or orphaned messages are dropped.
 */
fun reassemble(frames: List<CanFrame>): Map<Int, ByteArray> {
    val done = LinkedHashMap<Int, ByteArray>()
    val open = HashMap<Int, Assembly>()
    for (f in frames) {
        val d = f.data
        if (d.isEmpty()) continue
        val type = (d[0].toInt() and 0xF0) shr 4
        val low = d[0].toInt() and 0x0F
        when (type) {
            0 -> {
                open.remove(f.header)
                if (low >= 1 && d.size - 1 >= low) done[f.header] = d.copyOfRange(1, 1 + low)
            }
            1 -> {
                done.remove(f.header)
                open.remove(f.header)
                if (d.size < 2) continue
                val len = (low shl 8) or (d[1].toInt() and 0xFF)
                val a = Assembly(len)
                a.buffer.write(d, 2, minOf(d.size - 2, len))
                if (a.buffer.size() >= len) done[f.header] = a.buffer.toByteArray() else open[f.header] = a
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
                    done[f.header] = a.buffer.toByteArray()
                    open.remove(f.header)
                }
            }
        }
    }
    return done
}
