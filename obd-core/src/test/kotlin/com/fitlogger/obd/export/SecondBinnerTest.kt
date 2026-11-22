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
