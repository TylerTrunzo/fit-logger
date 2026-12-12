package com.fitlogger.app.data

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull

class CarOdometerTest {
    @Test
    fun decodesTheKnownPayload() {
        assertEquals(138983.0, carOdometerKm("EC0000000000021EE700"))
    }

    @Test
    fun badHexIsNull() {
        assertNull(carOdometerKm("ZZ"))
        assertNull(carOdometerKm("ECA"))
        assertNull(carOdometerKm(""))
    }
}
