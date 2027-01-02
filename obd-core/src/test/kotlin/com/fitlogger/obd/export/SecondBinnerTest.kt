package com.fitlogger.obd.export

import com.fitlogger.obd.record.Sample
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SecondBinnerTest {
    private fun s(t: Long, key: String, v: Double?) = Sample(t, "18DAF10E", key, v, if (v == null) "00" else null)

    @Test
    fun binsAverageWithinSecond() {
        val out = SecondBinner.bins(sequenceOf(s(10_100, "rpm", 800.0), s(10_600, "rpm", 900.0)), listOf("rpm")).toList()
        assertEquals(1, out.size)
        assertEquals(10_000L, out[0].first)
        assertEquals(850.0, out[0].second.getValue("rpm"), 1e-9)
    }

    /** The detailed export: the same averaging in bins of a fifth of a second, so nearly every reading keeps its own row. */
    @Test
    fun finerBinsKeepReadingsApart() {
        val out = SecondBinner.bins(
            sequenceOf(s(10_100, "rpm", 800.0), s(10_190, "rpm", 810.0), s(10_450, "rpm", 900.0), s(10_460, "speed", 5.0), s(11_999, "rpm", 700.0)),
            listOf("rpm", "speed"), binMs = 200,
        ).toList()
        assertEquals(listOf(10_000L, 10_400L, 11_800L), out.map { it.first })
        assertEquals(805.0, out[0].second.getValue("rpm"), 1e-9)
        assertNull(out[0].second["speed"])
        assertEquals(mapOf("rpm" to 900.0, "speed" to 5.0), out[1].second)
        // Times before 1970 still fall into the bin that starts at or before them.
        assertEquals(-200L, SecondBinner.bins(sequenceOf(s(-1, "rpm", 1.0)), listOf("rpm"), binMs = 200).single().first)
    }

    @Test
    fun emptySecondIsAbsent() {
        val out = SecondBinner.bins(
            sequenceOf(s(10_100, "rpm", 800.0), s(10_200, "speed", 5.0), s(13_100, "rpm", 700.0), s(13_200, "other", 1.0), s(14_000, "rpm", null)),
            listOf("rpm", "speed"),
        ).toList()
        assertEquals(listOf(10_000L, 13_000L), out.map { it.first })
        assertEquals(5.0, out[0].second["speed"])
        assertNull(out[1].second["speed"])
        assertNull(out[1].second["other"])
    }
}
