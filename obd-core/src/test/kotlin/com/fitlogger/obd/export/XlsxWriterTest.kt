package com.fitlogger.obd.export

import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DateUtil
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue

class XlsxWriterTest {
    private fun write(block: (XlsxWriter) -> Unit): XSSFWorkbook {
        val bos = ByteArrayOutputStream()
        XlsxWriter(bos).use(block)
        return XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
    }

    @Test
    fun poiReadsSheetsAndValues() {
        val epoch = 1_700_000_000_000L // 2023-11-14T22:13:20Z
        val wb = write { w ->
            w.sheet("Trips", listOf("id", "name", "gap", "when"), sequenceOf(listOf(1.5, "=SUM(A1)", null, ExcelDateTime(epoch, 60))))
            w.sheet("Days", listOf("d"), sequenceOf(listOf(ExcelDate(epoch, 60))))
        }
        assertEquals(listOf("Trips", "Days"), (0 until wb.numberOfSheets).map { wb.getSheetName(it) })
        val s = wb.getSheet("Trips")
        assertEquals("id", s.getRow(0).getCell(0).stringCellValue)
        assertTrue(wb.getFontAt(s.getRow(0).getCell(0).cellStyle.fontIndex).bold)
        assertEquals(1, s.paneInformation.horizontalSplitPosition.toInt())
        val r = s.getRow(1)
        assertEquals(1.5, r.getCell(0).numericCellValue)
        assertEquals(CellType.STRING, r.getCell(1).cellType)
        assertEquals("=SUM(A1)", r.getCell(1).stringCellValue)
        assertNull(r.getCell(2))
        val dc = r.getCell(3)
        assertEquals(CellType.NUMERIC, dc.cellType)
        assertTrue(DateUtil.isCellDateFormatted(dc))
        val ldt = dc.localDateTimeCellValue
        assertEquals("2023-11-14T23:13:20", ldt.toString())
        val d = wb.getSheet("Days").getRow(1).getCell(0)
        assertTrue(DateUtil.isCellDateFormatted(d))
        assertEquals("2023-11-14", d.localDateTimeCellValue.toLocalDate().toString())
        assertEquals(0.0, d.numericCellValue % 1.0)
    }

    @Test
    fun rowLimitSplitsSheet() {
        val bos = ByteArrayOutputStream()
        val names = XlsxWriter(bos).use { it.sheet("Data", listOf("n"), (1..7).asSequence().map { i -> listOf(i) }, maxRows = 3) }
        assertEquals(listOf("Data", "Data 2", "Data 3"), names)
        val wb = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
        val counts = names.map { wb.getSheet(it).lastRowNum }
        assertEquals(listOf(3, 3, 1), counts)
        names.forEach { assertEquals("n", wb.getSheet(it).getRow(0).getCell(0).stringCellValue) }
        assertEquals(7.0, wb.getSheet("Data 3").getRow(1).getCell(0).numericCellValue)
    }

    @Test
    fun illegalXmlCharsDropped() {
        val wb = write { it.sheet("S", listOf("h"), sequenceOf(listOf("a\u0000b\u0008c&<>\"d￾e"))) }
        assertEquals("abc&<>\"de", wb.getSheet("S").getRow(1).getCell(0).stringCellValue)
    }

    @Test
    fun sheetNameSanitized() {
        val long = "A".repeat(40)
        val bos = ByteArrayOutputStream()
        val names = XlsxWriter(bos).use {
            val a = it.sheet("a[b]c:d*e?f/g\\h", listOf("x"), emptySequence())
            val b = it.sheet(long, listOf("x"), (1..2).asSequence().map { i -> listOf(i) }, maxRows = 1)
            val c = it.sheet(long.lowercase(), listOf("x"), emptySequence())
            a + b + c
        }
        assertEquals("a b c d e f g h".replace(" ", "_"), names[0])
        assertTrue(names.all { it.length <= 31 })
        assertEquals(names.size, names.map { it.lowercase() }.toSet().size)
        assertTrue(names[2].endsWith(" 2"))
        XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
    }

    @Test
    fun nameCutEndingInApostropheIsClean() {
        val bos = ByteArrayOutputStream()
        val raw = "A".repeat(30) + "'" + "tail"
        val names = XlsxWriter(bos).use { it.sheet(raw, listOf("x"), emptySequence()) }
        assertEquals("A".repeat(30), names[0])
        val wb = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
        assertEquals(names[0], wb.getSheetName(0))
    }

    @Test
    fun nameCutSplittingSurrogatePairMatchesWritten() {
        val bos = ByteArrayOutputStream()
        val raw = "A".repeat(30) + "\uD83D\uDE00zz"
        val names = XlsxWriter(bos).use { it.sheet(raw, listOf("x"), emptySequence()) }
        assertEquals("A".repeat(30), names[0])
        val wb = XSSFWorkbook(ByteArrayInputStream(bos.toByteArray()))
        assertEquals(names[0], wb.getSheetName(0))
    }

    @Test
    fun throwingRowsPropagateAndProduceNoWorkbook() {
        var closedFlag = false
        val bos = object : ByteArrayOutputStream() {
            override fun close() { closedFlag = true; super.close() }
        }
        val rows = sequence<List<Any?>> { yield(listOf(1)); throw IllegalStateException("boom") }
        val w = XlsxWriter(bos)
        val ex = org.junit.jupiter.api.assertThrows<IllegalStateException> { w.sheet("S", listOf("x"), rows) }
        assertEquals("boom", ex.message)
        w.close()
        assertTrue(closedFlag)
        val names = java.util.zip.ZipInputStream(ByteArrayInputStream(bos.toByteArray())).use { z ->
            generateSequence { z.nextEntry }.map { it.name }.toList()
        }
        assertTrue("xl/workbook.xml" !in names && "[Content_Types].xml" !in names)
    }
}
