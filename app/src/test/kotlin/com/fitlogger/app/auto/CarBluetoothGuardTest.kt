package com.fitlogger.app.auto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CarBluetoothGuardTest {
    @Test
    fun sameAddressDetected() {
        assertTrue(carIsAdapter("00:04:3E:AA:BB:CC", "00:04:3E:AA:BB:CC"))
        assertFalse(carIsAdapter("00:04:3E:AA:BB:CC", "11:22:33:44:55:66"))
    }

    @Test
    fun caseInsensitive() {
        assertTrue(carIsAdapter("00:04:3e:aa:bb:cc", "00:04:3E:AA:BB:CC"))
    }

    @Test
    fun emptyIsNotConflict() {
        assertFalse(carIsAdapter(null, null))
        assertFalse(carIsAdapter("", ""))
        assertFalse(carIsAdapter("00:04:3E:AA:BB:CC", null))
        assertFalse(carIsAdapter("00:04:3E:AA:BB:CC", ""))
        assertFalse(carIsAdapter(null, "00:04:3E:AA:BB:CC"))
    }

    @Test
    fun adapterHiddenFromChoices() {
        val bonded = listOf("00:04:3E:AA:BB:CC", "11:22:33:44:55:66")
        assertEquals(listOf("11:22:33:44:55:66"), carChoices(bonded, "00:04:3e:aa:bb:cc"))
        assertEquals(bonded, carChoices(bonded, null))
        assertEquals(bonded, carChoices(bonded, ""))
    }

    @Test
    fun adapterEventsIgnored() {
        assertFalse(acceptCarEvent("00:04:3E:AA:BB:CC", car = "00:04:3E:AA:BB:CC", adapter = "00:04:3E:AA:BB:CC"))
        assertTrue(acceptCarEvent("11:22:33:44:55:66", car = "11:22:33:44:55:66", adapter = "00:04:3E:AA:BB:CC"))
        assertFalse(acceptCarEvent("22:22:33:44:55:66", car = "11:22:33:44:55:66", adapter = "00:04:3E:AA:BB:CC"))
        assertFalse(acceptCarEvent("11:22:33:44:55:66", car = null, adapter = null))
        assertTrue(acceptCarEvent("11:22:33:44:55:66", car = "11:22:33:44:55:66", adapter = null))
    }
}
