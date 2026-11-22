package com.fitlogger.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OdometerTest {
    @Test fun thousandsComma() = assertEquals(123456.0, odometerKm("123,456", "km"))
    @Test fun plain() = assertEquals(123456.0, odometerKm("123456", "km"))
    @Test fun thousandsAndDecimal() = assertEquals(1234.5, odometerKm("1,234.5", "km"))
    @Test fun decimalComma() = assertEquals(12.5, odometerKm("12,5", "km"))
    @Test fun zeroRejected() = assertNull(odometerKm("0", "km"))
    @Test fun negativeRejected() = assertNull(odometerKm("-5", "km"))
    @Test fun lettersRejected() = assertNull(odometerKm("abc", "km"))
    @Test fun hugeRejected() {
        assertNull(odometerKm("1e308", "km"))
        assertNull(odometerKm("2000001", "km"))
        assertNull(odometerKm("1" + "0".repeat(400), "km"))
    }
    @Test fun badCommaRejected() = assertNull(odometerKm("1,23,4", "km"))
    @Test fun milesConverted() = assertEquals(160.9344, odometerKm("100", "mi")!!, 1e-9)
    @Test fun milesBoundAppliesToKm() = assertNull(odometerKm("1300000", "mi"))
}
