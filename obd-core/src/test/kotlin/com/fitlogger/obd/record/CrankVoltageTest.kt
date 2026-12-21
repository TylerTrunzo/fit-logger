package com.fitlogger.obd.record

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CrankVoltageTest {
    private fun r(t: Long, v: Double) = VoltReading(t, v)

    @Test fun median() {
        assertEquals(2.0, CrankVoltage.median(listOf(3.0, 1.0, 2.0)))
        assertEquals(2.5, CrankVoltage.median(listOf(4.0, 1.0, 2.0, 3.0)))
        assertEquals(7.0, CrankVoltage.median(listOf(7.0)))
    }

    @Test fun watchedLongEnough() {
        assertEquals(true, CrankVoltage.watchedLongEnough(5_000, 10_000))
        assertEquals(false, CrankVoltage.watchedLongEnough(5_001, 10_000))
    }

    @Test fun noReadingsIsNull() = assertNull(CrankVoltage.of(emptyList(), 10_000))

    @Test fun crankWindowRestAndMin() {
        val readings = listOf(
            r(1_000, 12.7), r(3_000, 12.5), r(6_000, 12.6), r(6_999, 12.4), // older than 3 s before 10 000
            r(7_500, 12.6), r(9_000, 9.8), r(9_900, 11.0),
        )
        val c = CrankVoltage.of(readings, 10_000)!!
        assertEquals(listOf(r(6_000, 12.6), r(6_999, 12.4), r(7_500, 12.6), r(9_000, 9.8), r(9_900, 11.0)), c.crank)
        assertEquals(r(6_999, 12.55), c.rest.copy(volts = Math.round(c.rest.volts * 100) / 100.0))
        assertEquals(9.8, c.min)
        assertEquals("rest 12.6 V, min 9.8 V", c.detail)
    }

    @Test fun restFallsBackToOldestReading() {
        val c = CrankVoltage.of(listOf(r(8_000, 12.3), r(9_000, 10.24)), 10_000)!!
        assertEquals(r(8_000, 12.3), c.rest)
        assertEquals("rest 12.3 V, min 10.2 V", c.detail)
    }

    @Test fun noReadingInTheCrankWindow() {
        val c = CrankVoltage.of(listOf(r(1_000, 12.5), r(2_000, 12.5)), 10_000)!!
        assertEquals(emptyList<VoltReading>(), c.crank)
        assertNull(c.min)
        assertEquals("rest 12.5 V, no reading in the last 5 s", c.detail)
    }
}
