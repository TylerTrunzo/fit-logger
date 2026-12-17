package com.fitlogger.app.ui

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals

class UnitsTest {
    @Test fun partsSplitNumberAndUnit() {
        assertEquals("62.1" to "mph", Units.parts("speed", 100.0, true))
        assertEquals("5.0" to "L/100 km", Units.parts("economy_est_l_per_100km", 5.0, false))
        assertEquals("-" to "mpg", Units.parts("economy_est_l_per_100km", 0.0, true))
    }
    @Test fun mph() = assertEquals("62.1 mph", Units.display("speed", 100.0, true))
    @Test fun fahrenheit() = assertEquals("194.0 °F", Units.display("coolant_1", 90.0, true))
    @Test fun mpg() = assertEquals("47.0 mpg", Units.display("economy_est_l_per_100km", 5.0, true))
    @Test fun rpmNoDecimals() = assertEquals("801 rpm", Units.display("rpm", 801.25, true))

    @Test fun metricUnchanged() {
        assertEquals("100.0 km/h", Units.display("speed", 100.0, false))
        assertEquals("5.0 L/100 km", Units.display("economy_est_l_per_100km", 5.0, false))
    }

    @Test fun summarySuffixes() {
        assertEquals("62.1 mph", Units.display("speed_max_kmh", 100.0, true))
        assertEquals("6.2 mi", Units.display("distance_km", 10.0, true))
        assertEquals("14.5 psi", Units.display("map_avg_kpa", 100.0, true))
        assertEquals("1.0 gal", Units.display("fuel_used_est_l", 3.785411784, true))
        assertEquals("12.3 g/s", Units.display("maf_avg_gs", 12.34, true))
        assertEquals("125.0 s", Units.display("duration_s", 125.0, true))
        assertEquals("12.6 V", Units.display("module_voltage_avg", 12.6, true))
        assertEquals("1500 rpm", Units.display("rpm_avg", 1500.2, true))
        assertEquals("-3 %", Units.display("warm_ltft_avg", -3.2, true))
    }

    @Test fun percentNoDecimals() {
        assertEquals("13 %", Units.display("stft_b1", 12.9, true))
        assertEquals("45 %", Units.display("fuel_level_end", 45.2, false))
    }

    @Test fun unknownKeyIsPlainNumber() = assertEquals("3.0", Units.display("mystery", 3.0, true))
}
