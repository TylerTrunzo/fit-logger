package com.fitlogger.obd

/** Decodes a 4-byte supported-ID bitmap: bit 7 of A is `base + 1`, bit 0 of D is `base + 32`. */
fun decodeSupportedBitmap(base: Int, bytes: ByteArray): Set<Int> {
    require(bytes.size == 4) { "bitmap must be 4 bytes, was ${bytes.size}" }
    val out = LinkedHashSet<Int>()
    for (i in 0 until 32) {
        val b = bytes[i / 8].toInt() and 0xFF
        if (b and (0x80 shr (i % 8)) != 0) out += base + i + 1
    }
    return out
}
