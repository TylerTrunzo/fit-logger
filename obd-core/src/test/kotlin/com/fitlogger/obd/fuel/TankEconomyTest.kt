package com.fitlogger.obd.fuel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TankEconomyTest {
    private fun fill(id: Long, t: Long, litres: Double, full: Boolean, odo: Double?) =
        FillUp(id, t, 0, litres, null, full, odo, if (odo == null) "none" else "typed", null)

    @Test
    fun fullToFull() {
        val e = TankEconomy.economies(listOf(fill(1, 1, 30.0, true, 1000.0), fill(2, 2, 40.0, true, 1600.0)))
        assertEquals(6.6667, e.getValue(2)!!, 0.001)
    }

    @Test
    fun partialsAddedToClosingFull() {
        val e = TankEconomy.economies(
            listOf(fill(1, 1, 30.0, true, 1000.0), fill(2, 2, 10.0, false, 1200.0), fill(3, 3, 30.0, true, 1600.0)),
        )
        assertEquals(6.6667, e.getValue(3)!!, 0.001)
        assertNull(e.getValue(2))
    }

    @Test
    fun firstFullIsNull() {
        assertNull(TankEconomy.economies(listOf(fill(1, 1, 30.0, true, 1000.0))).getValue(1))
    }

    @Test
    fun missingOdometerIsNull() {
        val a = TankEconomy.economies(listOf(fill(1, 1, 30.0, true, null), fill(2, 2, 40.0, true, 1600.0)))
        assertNull(a.getValue(2))
        val b = TankEconomy.economies(listOf(fill(1, 1, 30.0, true, 1000.0), fill(2, 2, 40.0, true, null)))
        assertNull(b.getValue(2))
    }

    @Test
    fun under50kmIsNull() {
        val e = TankEconomy.economies(listOf(fill(1, 1, 30.0, true, 1000.0), fill(2, 2, 5.0, true, 1049.0)))
        assertNull(e.getValue(2))
        val ok = TankEconomy.economies(listOf(fill(1, 1, 30.0, true, 1000.0), fill(2, 2, 5.0, true, 1050.0)))
        assertEquals(10.0, ok.getValue(2)!!, 1e-9)
    }

    @Test
    fun partialsBeforeAnyFullAreIgnored() {
        val e = TankEconomy.economies(
            listOf(fill(1, 1, 99.0, false, 500.0), fill(2, 2, 30.0, true, 1000.0), fill(3, 3, 40.0, true, 1600.0)),
        )
        assertNull(e.getValue(2))
        assertEquals(6.6667, e.getValue(3)!!, 0.001)
    }

    @Test
    fun unsortedInputSorted() {
        val e = TankEconomy.economies(listOf(fill(2, 2, 40.0, true, 1600.0), fill(1, 1, 30.0, true, 1000.0)))
        assertEquals(6.6667, e.getValue(2)!!, 0.001)
        assertNull(e.getValue(1))
    }

    @Test
    fun deletingMiddleFullMergesTanks() {
        val all = listOf(fill(1, 1, 30.0, true, 1000.0), fill(2, 2, 20.0, true, 1300.0), fill(3, 3, 20.0, true, 1600.0))
        val e = TankEconomy.economies(all)
        assertEquals(6.6667, e.getValue(2)!!, 0.001)
        assertEquals(6.6667, e.getValue(3)!!, 0.001)
        val merged = TankEconomy.economies(all.filter { it.id != 2L })
        assertEquals(3.3333, merged.getValue(3)!!, 0.001)
    }

    @Test
    fun zeroDistanceNeverDivides() {
        val e = TankEconomy.economies(listOf(fill(1, 1, 30.0, true, 1000.0), fill(2, 2, 40.0, true, 1000.0)))
        assertNull(e.getValue(2))
    }

    @Test
    fun tankForWaitingClosedNoFillUps() {
        val fills = listOf(fill(1, 100, 30.0, true, 1000.0), fill(2, 200, 40.0, true, 1600.0))
        assertEquals(TankResult.NoFillUps, TankEconomy.tankFor(50, fills))
        assertEquals(TankResult.NoFillUps, TankEconomy.tankFor(50, emptyList()))
        val closed = TankEconomy.tankFor(150, fills) as TankResult.Closed
        assertEquals(6.6667, closed.lPer100km!!, 0.001)
        assertEquals(TankResult.Waiting, TankEconomy.tankFor(250, fills))
        // a partial after the trip does not close the tank
        assertEquals(TankResult.Waiting, TankEconomy.tankFor(250, fills + fill(3, 300, 5.0, false, 1700.0)))
    }
}
