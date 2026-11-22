package com.fitlogger.obd.export

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals

class CsvTest {
    @Test
    fun csvQuotes() {
        assertEquals("a,\"b,c\",\"say \"\"hi\"\"\",\"x\ny\",,1.5,true", Csv.line(listOf("a", "b,c", "say \"hi\"", "x\ny", null, 1.5, true)))
    }

    @Test
    fun csvFormulaTextEscaped() {
        assertEquals("'=SUM(A1)", Csv.line(listOf("=SUM(A1)")))
        assertEquals("'+1,'@x,'-y", Csv.line(listOf("+1", "@x", "-y")))
    }

    @Test
    fun csvNegativeNumberNotEscaped() {
        assertEquals("-3.5,-2", Csv.line(listOf(-3.5, -2)))
    }

    @Test
    fun csvNoExponentAndNonFinite() {
        assertEquals("0.00001,,", Csv.line(listOf(1.0E-5, Double.NaN, Double.POSITIVE_INFINITY)))
    }
}
