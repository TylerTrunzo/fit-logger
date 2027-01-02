package com.fitlogger.obd.pids

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DtcMeaningsTest {
    private fun has(code: String, vararg words: String) {
        val m = DtcMeanings.meaning(code)
        assertNotNull(m, code)
        for (w in words) assertTrue(m!!.contains(w, ignoreCase = true), "$code: $m")
    }

    @Test fun knownCodes() {
        has("P0685", "ECM/PCM", "power relay", "control circuit")
        has("P0300", "random", "multiple cylinder", "misfire")
        has("P0420", "catalyst", "efficiency below threshold", "bank 1")
        has("P3400", "cylinder deactivation")
        has("U0100", "lost communication")
    }

    @Test fun makerSpecificCodesHaveNoMeaning() {
        for (c in listOf("P1456", "P3000", "P33FF", "B1000", "B2000", "C1000", "C2000", "U1000", "U2000")) {
            assertNull(DtcMeanings.meaning(c), c)
            assertEquals("$c: no built-in meaning (maker-specific code)", DtcMeanings.label(c))
        }
    }

    @Test fun unknownCodes() {
        assertNull(DtcMeanings.meaning("B3FFF"))
        assertEquals("B3FFF: no built-in meaning", DtcMeanings.label("B3FFF"))
        assertNull(DtcMeanings.meaning("hello"))
        assertEquals("HELLO: no built-in meaning", DtcMeanings.label("hello"))
    }

    @Test fun ignoresCaseAndSpaces() {
        assertEquals(DtcMeanings.meaning("P0420"), DtcMeanings.meaning("  p0420 "))
        assertEquals("P0420: " + DtcMeanings.meaning("P0420"), DtcMeanings.label(" p0420\n"))
    }

    @Test fun labelsEveryCodeNamedInAText() {
        assertEquals(
            listOf(DtcMeanings.label("P0420"), DtcMeanings.label("P1456")),
            DtcMeanings.labelsIn("P0420 (stored), P1456 (pending), P0420 (permanent)"),
        )
        assertEquals(emptyList<String>(), DtcMeanings.labelsIn("none"))
        assertEquals(emptyList<String>(), DtcMeanings.labelsIn("raw 43010420 (stored)"))
    }
}
