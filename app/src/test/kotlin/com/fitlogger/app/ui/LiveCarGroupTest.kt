package com.fitlogger.app.ui

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue

class LiveCarGroupTest {
    private val now = 1_000_000L
    private fun rows(latest: Map<String, Pair<Double, Long>>, imperial: Boolean = false) =
        carRows(latest, now, imperial).toMap()

    @Test
    fun selectorLetters() {
        val names = listOf(0.0 to "P", 1.0 to "R", 2.0 to "N", 3.0 to "D", 4.0 to "L", 7.0 to "-")
        for ((code, letter) in names) {
            assertEquals(letter, rows(mapOf("selector" to (code to now)))["Gear selector"], "code $code")
        }
    }

    @Test
    fun staleValueDashed() {
        val r = rows(mapOf("cvt_ratio" to (2.5 to now - 10_001), "wheel_speed_avg" to (50.0 to now - 10_000)))
        assertEquals("-", r["CVT ratio"])
        assertEquals("50.0 km/h", r["Wheel speed"])
    }

    @Test
    fun odometerUsesSixMinuteLimit() {
        assertEquals("12345.6 km", rows(mapOf("odometer_car" to (12345.6 to now - 359_000)))["Car odometer"])
        assertEquals("-", rows(mapOf("odometer_car" to (12345.6 to now - 361_000)))["Car odometer"])
    }

    @Test
    fun missingIsDashed() {
        assertEquals(6, carRows(emptyMap(), now, false).size)
        assertEquals(setOf("-"), carRows(emptyMap(), now, false).map { it.second }.toSet())
    }

    @Test
    fun cvtLabel() {
        val label = carRows(emptyMap(), now, false).map { it.first }.single { it.contains("fluid") }
        assertEquals("CVT fluid temperature", label)
        assertEquals("100.0 °F", rows(mapOf("cvt_fluid_temp" to (37.7778 to now)), imperial = true)["CVT fluid temperature"])
    }

    @Test
    fun ratioTwoDecimals() {
        assertEquals("2.35", rows(mapOf("cvt_ratio" to (2.3456 to now)))["CVT ratio"])
        assertEquals("120 rpm", rows(mapOf("tc_slip_rpm" to (120.0 to now)))["Torque converter slip"])
    }

    @Test
    fun allValuesMarksReadingsNotYetProvenOnThisCar() {
        assertEquals("Range (dashboard) (unconfirmed)", liveValueLabel("range_car"))
        assertEquals("Fuel in the tank", liveValueLabel("fuel_tank"))
        assertEquals("Outside air temperature", liveValueLabel("outside_temp_cluster"))
        for (key in listOf("ac_pressure", "air_fuel_ratio", "brake_pressure")) {
            assertTrue(liveValueLabel(key).endsWith(" (unconfirmed)"), key)
        }
        // Proven decodes, standard readings and unknown keys keep their plain name.
        assertEquals("CVT fluid temperature", liveValueLabel("cvt_fluid_temp"))
        assertEquals("A/C compressor on", liveValueLabel("ac_clutch"))
        assertFalse(liveValueLabel("rpm").contains("unconfirmed"))
        assertEquals("did_7010", liveValueLabel("did_7010"))
    }
}
