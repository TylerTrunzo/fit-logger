package com.fitlogger.obd.export

import java.math.BigDecimal

/** RFC 4180 CSV lines. Files are UTF-8 with CRLF line ends (the caller appends [EOL]). */
object Csv {
    const val EOL = "\r\n"

    /** One record without the line terminator. */
    fun line(values: List<Any?>): String = values.joinToString(",") { cell(it) }

    private fun cell(v: Any?): String = when (v) {
        null -> ""
        is Boolean -> v.toString()
        is Double -> if (v.isFinite()) plain(v.toString()) else ""
        is Float -> if (v.isFinite()) plain(v.toString()) else ""
        is Number -> plain(v.toString())
        else -> text(v.toString())
    }

    /** Numbers use plain notation (no exponent) and are never prefixed. */
    private fun plain(s: String): String =
        if (s.contains('e') || s.contains('E')) BigDecimal(s).stripTrailingZeros().toPlainString() else s

    private fun text(s: String): String {
        val safe = if (s.isNotEmpty() && s[0] in "=+-@") "'$s" else s
        return if (safe.any { it == ',' || it == '"' || it == '\r' || it == '\n' }) {
            "\"" + safe.replace("\"", "\"\"") + "\""
        } else {
            safe
        }
    }
}
