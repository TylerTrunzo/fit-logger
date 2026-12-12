package com.fitlogger.app.ui

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull

class FillUpLogicTest {
    @Test
    fun amountLitresAndGallons() {
        assertEquals(40.0, parseAmountLitres("40", false))
        assertEquals(39.747, parseAmountLitres("10.5", true)!!, 0.001)
        assertNull(parseAmountLitres("0", false))
        assertNull(parseAmountLitres("-1", false))
        assertNull(parseAmountLitres("abc", false))
        assertNull(parseAmountLitres("150", false))
        assertEquals(40.5, parseAmountLitres("40,5", false))
    }

    @Test
    fun priceBlankIsNull() {
        assertNull(parsePrice(""))
        assertNull(parsePrice("  "))
        assertEquals(52.3, parsePrice("52.30"))
        assertEquals(52.3, parsePrice("52,3"))
        assertNull(parsePrice("abc"))
        assertNull(parsePrice("-5"))
    }

    @Test
    fun odometerLineMinutesAndNone() {
        val now = 10_000_000L
        assertNull(odometerLine(null, now))
        assertEquals(
            "139,427 km, read 3 min ago from the car",
            odometerLine(now - 3 * 60_000L to 139427.2, now),
        )
        assertEquals("139,427 km, read just now from the car", odometerLine(now - 20_000L to 139427.2, now))
    }
}

class ChooseOdometerTest {
    @Test
    fun unchangedEditKeepsStoredCarValue() {
        assertEquals(100.0 to "car", chooseOdometer(100.0, 200L to 150.0, 90.0))
    }

    @Test
    fun changedTimeUsesNewCarReadingElseTypedElseNone() {
        assertEquals(150.0 to "car", chooseOdometer(null, 200L to 150.0, 90.0))
        assertEquals(90.0 to "typed", chooseOdometer(null, null, 90.0))
        assertEquals(null to "none", chooseOdometer(null, null, null))
    }
}
