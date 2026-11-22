package com.fitlogger.obd.export

import com.fitlogger.obd.record.Sample
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ChannelStatsTest {
    private fun s(t: Long, key: String, v: Double?) = Sample(t, "18DAF10E", key, v, null)

    @Test
    fun statsLargestGap() {
        val st = ChannelStats.compute(
            sequenceOf(s(0, "rpm", 800.0), s(1_000, "rpm", 1000.0), s(4_000, "rpm", 600.0), s(5_000, "rpm", null), s(9_000, "zzz", 1.0)),
            0, 10_000,
        )
        val r = st.first { it.key == "rpm" }
        assertEquals(3, r.count)
        assertEquals(600.0, r.min)
        assertEquals(1000.0, r.max)
        assertEquals(800.0, r.avg, 1e-9)
        assertEquals(800.0, r.first)
        assertEquals(600.0, r.last)
        assertEquals(3.0, r.largestGapS, 1e-9)
        assertEquals(0.4, r.coverage, 1e-9)
        val z = st.first { it.key == "zzz" }
        assertEquals(0.0, z.largestGapS)
        assertEquals(0.0, z.coverage)
        assertEquals(listOf("rpm", "zzz"), st.map { it.key })
    }
}
