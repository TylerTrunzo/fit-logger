package com.fitlogger.obd.export

import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A local date-time written as an Excel serial; [utcOffsetMin] is the trip's stored offset. */
class ExcelDateTime(val epochMs: Long, val utcOffsetMin: Int, /** Show thousandths of a second. */ val millis: Boolean = false)

/** A local calendar date (floor of the local day) written as an Excel serial. */
class ExcelDate(val epochMs: Long, val utcOffsetMin: Int)

/**
 * Streaming .xlsx writer: rows are pulled from a [Sequence] and written straight into the zip, so
 * memory does not depend on row count. The workbook parts that list all sheets are written in [close].
 */
class XlsxWriter(out: OutputStream) : AutoCloseable {
    private val zip = ZipOutputStream(out)
    private val sheetNames = mutableListOf<String>()
    private val used = HashSet<String>()
    private var closed = false
    private var failed = false

    /**
     * Writes [rows] as one or more sheets (header repeated, [maxRows] data rows per sheet) and
     * returns the sheet names written: "Name", "Name 2", ...
     */
    fun sheet(
        name: String,
        header: List<String>,
        rows: Sequence<List<Any?>>,
        maxRows: Int = 1_048_575,
    ): List<String> {
        check(!closed) { "closed" }
        require(maxRows >= 1)
        val base = sanitizeName(name)
        val written = mutableListOf<String>()
        val it = rows.iterator()
        var n = 1
        do {
            var candidate: String
            while (true) {
                val suffix = if (n == 1) "" else " $n"
                candidate = finishName(base, suffix)
                n++
                if (used.add(candidate.lowercase())) break
            }
            try {
                writeSheet(sheetNames.size + 1, header, it, maxRows)
            } catch (e: Throwable) {
                failed = true
                throw e
            }
            sheetNames += candidate
            written += candidate
        } while (it.hasNext())
        return written
    }

    private fun writeSheet(index: Int, header: List<String>, it: Iterator<List<Any?>>, maxRows: Int) {
        zip.putNextEntry(ZipEntry("xl/worksheets/sheet$index.xml"))
        val w = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8), 64 * 1024)
        w.write(XML_DECL)
        w.write("<worksheet xmlns=\"$NS_MAIN\"><sheetViews><sheetView workbookViewId=\"0\">")
        w.write("<pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>")
        w.write("</sheetView></sheetViews><sheetFormatPr defaultRowHeight=\"15\"/><sheetData>")
        w.write("<row r=\"1\">")
        header.forEachIndexed { c, h -> writeText(w, ref(c, 1), h, 1) }
        w.write("</row>")
        var r = 2
        var count = 0
        val sb = StringBuilder()
        while (count < maxRows && it.hasNext()) {
            val row = it.next()
            count++
            w.write("<row r=\"$r\">")
            row.forEachIndexed { c, v -> writeCell(w, sb, ref(c, r), v) }
            w.write("</row>")
            r++
        }
        w.write("</sheetData></worksheet>")
        w.flush() // do not close: that would close the zip
        zip.closeEntry()
    }

    private fun writeCell(w: BufferedWriter, sb: StringBuilder, ref: String, v: Any?) {
        when (v) {
            null -> Unit
            is Boolean -> w.write("<c r=\"$ref\" t=\"b\"><v>${if (v) 1 else 0}</v></c>")
            is ExcelDateTime -> w.write("<c r=\"$ref\" s=\"${if (v.millis) 4 else 2}\"><v>${serial(v.epochMs, v.utcOffsetMin)}</v></c>")
            is ExcelDate -> {
                val day = Math.floorDiv(v.epochMs + v.utcOffsetMin * 60_000L, DAY_MS) + EPOCH_OFFSET_DAYS
                w.write("<c r=\"$ref\" s=\"3\"><v>$day</v></c>")
            }
            is Double -> if (v.isFinite()) w.write("<c r=\"$ref\"><v>$v</v></c>")
            is Float -> if (v.isFinite()) w.write("<c r=\"$ref\"><v>$v</v></c>")
            is Number -> w.write("<c r=\"$ref\"><v>$v</v></c>")
            else -> writeText(w, ref, v.toString(), 0)
        }
    }

    private fun writeText(w: BufferedWriter, ref: String, text: String, style: Int) {
        val s = if (style != 0) " s=\"$style\"" else ""
        w.write("<c r=\"$ref\"$s t=\"inlineStr\"><is><t xml:space=\"preserve\">")
        w.write(escape(text))
        w.write("</t></is></c>")
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (!failed) writeWorkbookParts()
        } finally {
            // a failed export leaves no workbook parts, so the result is never a plausible-looking file
            zip.close()
        }
    }

    private fun writeWorkbookParts() {
        if (sheetNames.isEmpty()) {
            sheetNames += "Sheet1"
            writeSheet(1, emptyList(), emptyList<List<Any?>>().iterator(), 1)
        }
        val n = sheetNames.size
        entry("[Content_Types].xml") {
            append(XML_DECL)
            append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">")
            append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>")
            append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>")
            append("<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>")
            append("<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>")
            for (i in 1..n) {
                append("<Override PartName=\"/xl/worksheets/sheet$i.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>")
            }
            append("</Types>")
        }
        entry("_rels/.rels") {
            append(XML_DECL)
            append("<Relationships xmlns=\"$NS_PKG_REL\"><Relationship Id=\"rId1\" Type=\"$NS_REL/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>")
        }
        entry("xl/workbook.xml") {
            append(XML_DECL)
            append("<workbook xmlns=\"$NS_MAIN\" xmlns:r=\"$NS_REL\"><bookViews><workbookView/></bookViews><sheets>")
            sheetNames.forEachIndexed { i, s ->
                append("<sheet name=\"${escape(s)}\" sheetId=\"${i + 1}\" r:id=\"rId${i + 1}\"/>")
            }
            append("</sheets></workbook>")
        }
        entry("xl/_rels/workbook.xml.rels") {
            append(XML_DECL)
            append("<Relationships xmlns=\"$NS_PKG_REL\">")
            for (i in 1..n) append("<Relationship Id=\"rId$i\" Type=\"$NS_REL/worksheet\" Target=\"worksheets/sheet$i.xml\"/>")
            append("<Relationship Id=\"rId${n + 1}\" Type=\"$NS_REL/styles\" Target=\"styles.xml\"/>")
            append("</Relationships>")
        }
        entry("xl/styles.xml") {
            append(XML_DECL)
            append("<styleSheet xmlns=\"$NS_MAIN\">")
            append("<numFmts count=\"3\"><numFmt numFmtId=\"164\" formatCode=\"yyyy\\-mm\\-dd\\ hh:mm:ss\"/><numFmt numFmtId=\"165\" formatCode=\"yyyy\\-mm\\-dd\"/>")
            append("<numFmt numFmtId=\"166\" formatCode=\"yyyy\\-mm\\-dd\\ hh:mm:ss.000\"/></numFmts>")
            append("<fonts count=\"2\"><font><sz val=\"11\"/><name val=\"Calibri\"/><family val=\"2\"/></font>")
            append("<font><b/><sz val=\"11\"/><name val=\"Calibri\"/><family val=\"2\"/></font></fonts>")
            append("<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill></fills>")
            append("<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>")
            append("<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>")
            append("<cellXfs count=\"5\">")
            append("<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>")
            append("<xf numFmtId=\"0\" fontId=\"1\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyFont=\"1\"/>")
            append("<xf numFmtId=\"164\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>")
            append("<xf numFmtId=\"165\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>")
            append("<xf numFmtId=\"166\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>")
            append("</cellXfs>")
            append("<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>")
            append("</styleSheet>")
        }
        zip.finish()
    }

    private fun entry(name: String, body: StringBuilder.() -> Unit) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(StringBuilder().apply(body).toString().toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private companion object {
        const val XML_DECL = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
        const val NS_MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
        const val NS_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        const val NS_PKG_REL = "http://schemas.openxmlformats.org/package/2006/relationships"
        const val DAY_MS = 86_400_000L
        const val EPOCH_OFFSET_DAYS = 25_569L // 1899-12-30 to 1970-01-01

        fun serial(epochMs: Long, offMin: Int): Double =
            (epochMs + offMin * 60_000L) / DAY_MS.toDouble() + EPOCH_OFFSET_DAYS

        fun ref(col: Int, row: Int): String {
            val sb = StringBuilder()
            var c = col
            do {
                sb.append('A' + c % 26)
                c = c / 26 - 1
            } while (c >= 0)
            return sb.reverse().append(row).toString()
        }

        fun sanitizeName(raw: String): String =
            stripIllegal(raw.map { if (it in "[]:*?/\\") '_' else it }.joinToString("")).trim('\'', ' ')

        /** Truncates base so base+suffix fits 31 chars, with no edge apostrophes/spaces or split surrogate. */
        fun finishName(base: String, suffix: String): String {
            var b = base.take(31 - suffix.length)
            if (b.isNotEmpty() && b.last().isHighSurrogate()) b = b.dropLast(1)
            b = b.trim('\'', ' ')
            return (b.ifEmpty { "Sheet" }) + suffix
        }

        /** Drops characters illegal in XML 1.0 (and control chars); lone surrogates included. */
        fun stripIllegal(s: String): String {
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                when {
                    ch.isHighSurrogate() -> if (i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                        sb.append(ch).append(s[i + 1]); i++
                    }
                    ch.isLowSurrogate() || ch.code < 0x20 || ch.code == 0xFFFE || ch.code == 0xFFFF -> Unit
                    else -> sb.append(ch)
                }
                i++
            }
            return sb.toString()
        }

        /** Escapes for XML text/attributes and drops characters illegal in XML 1.0. */
        fun escape(s: String): String {
            val sb = StringBuilder(s.length + 16)
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                when {
                    ch == '&' -> sb.append("&amp;")
                    ch == '<' -> sb.append("&lt;")
                    ch == '>' -> sb.append("&gt;")
                    ch == '"' -> sb.append("&quot;")
                    ch == '\r' -> sb.append("&#13;")
                    ch == '\t' || ch == '\n' -> sb.append(ch)
                    ch.code < 0x20 -> Unit
                    ch.isHighSurrogate() -> {
                        if (i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                            sb.append(ch).append(s[i + 1])
                            i++
                        }
                    }
                    ch.isLowSurrogate() -> Unit
                    ch.code == 0xFFFE || ch.code == 0xFFFF -> Unit
                    else -> sb.append(ch)
                }
                i++
            }
            return sb.toString()
        }
    }
}
