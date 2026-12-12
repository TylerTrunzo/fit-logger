package com.fitlogger.app.ui

import com.fitlogger.obd.fuel.TankResult
import com.fitlogger.obd.record.TripSummary
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TripHeaderTest {
    private val none = null to null

    private fun summary(nums: Map<String, Double?>, texts: Map<String, String?> = emptyMap()) =
        TripSummary(LinkedHashMap(nums), LinkedHashMap(texts))

    private val full = summary(
        mapOf(
            "economy_est_l_per_100km" to 5.0, "fuel_used_est_l" to 0.5, "trip_distance_km" to 10.0,
            "odometer_start_km" to 1000.0, "odometer_end_km" to 1010.0,
            "cvt_fluid_temp_start_c" to 40.0, "cvt_fluid_temp_end_c" to 70.0, "cvt_fluid_temp_max_c" to 75.0,
            "speed_moving_avg_kmh" to 30.0, "idle_s" to 125.0,
        ),
        mapOf("trip_distance_source" to "wheels"),
    )

    @Test fun cvtSummaryKeysAreLabelledUnconfirmed() {
        assertEquals("cvt_fluid_temp_max_c (unconfirmed)", summaryKeyLabel("cvt_fluid_temp_max_c"))
        assertEquals("cvt_ratio_min", summaryKeyLabel("cvt_ratio_min"))
    }

    @Test fun fullTripRowsInOrder() {
        val rows = headerRows(full, TankResult.Closed(6.0), none, false, 2)
        assertEquals(
            listOf("Fuel (estimate)", "Tank (real)", "Distance", "Odometer", "CVT fluid", "Avg speed", "Warnings"),
            rows.map { it.first },
        )
        val m = rows.toMap()
        assertEquals("5.0 L/100 km · 0.5 L used", m["Fuel (estimate)"])
        assertEquals("6.0 L/100 km", m["Tank (real)"])
        assertEquals("10.0 km (wheels)", m["Distance"])
        assertEquals("1000.0 km → 1010.0 km", m["Odometer"])
        assertEquals("30.0 km/h · idle 2 min", m["Avg speed"])
        assertEquals("2", m["Warnings"])
        assertEquals("none", headerRows(full, TankResult.NoFillUps, none, false, 0).toMap()["Warnings"])
    }

    @Test fun tripWithoutHondaDataHasNoCvtOrCarOdometer() {
        val s = summary(mapOf("economy_est_l_per_100km" to 5.0, "distance_km" to 8.0, "odometer_start_km" to null, "cvt_fluid_temp_start_c" to null))
        val rows = headerRows(s, TankResult.NoFillUps, none, false)
        assertEquals(listOf("Fuel (estimate)", "Distance"), rows.map { it.first })
        assertEquals("8.0 km", rows.toMap()["Distance"])
        assertTrue(headerRows(null, TankResult.NoFillUps, none, false).isEmpty())
    }

    @Test fun typedOdometerFallbackLabelled() {
        val s = summary(mapOf("trip_distance_km" to 5.0))
        val odo = headerRows(s, TankResult.NoFillUps, 2000.0 to 2005.0, false).toMap()["Odometer"]
        assertEquals("2000.0 km → 2005.0 km (typed)", odo)
        // The car's own reading wins over typed.
        assertEquals("1000.0 km → 1010.0 km", headerRows(full, TankResult.NoFillUps, 2000.0 to 2005.0, false).toMap()["Odometer"])
    }

    @Test fun tankStates() {
        val s = summary(mapOf("trip_distance_km" to 5.0))
        fun tank(t: TankResult) = headerRows(s, t, none, false).toMap()["Tank (real)"]
        assertEquals("6.0 L/100 km", tank(TankResult.Closed(6.0)))
        assertEquals("not enough data", tank(TankResult.Closed(null)))
        assertEquals("waiting for the next full fill-up", tank(TankResult.Waiting))
        assertEquals(null, tank(TankResult.NoFillUps))
    }

    @Test fun cvtRowSaysUnconfirmed() {
        val v = headerRows(full, TankResult.NoFillUps, none, false).toMap()["CVT fluid"]!!
        assertEquals("40.0 °C → 70.0 °C, max 75.0 °C (unconfirmed)", v)
        assertTrue(v.endsWith("(unconfirmed)"))
    }

    @Test fun imperialUnits() {
        val m = headerRows(full, TankResult.Closed(6.0), none, true).toMap()
        assertEquals("47.0 mpg · 0.1 gal used", m["Fuel (estimate)"])
        assertEquals("39.2 mpg", m["Tank (real)"])
        assertEquals("6.2 mi (wheels)", m["Distance"])
        assertEquals("104.0 °F → 158.0 °F, max 167.0 °F (unconfirmed)", m["CVT fluid"])
        assertTrue(m["Avg speed"]!!.startsWith("18.6 mph"))
        assertFalse(m.values.any { it.contains("km") })
    }

    @Test fun loadFailureIsShownNotHidden() {
        val s = summary(mapOf("trip_distance_km" to 5.0))
        val m = headerRows(s, TankResult.NoFillUps, none, false, loadFailed = true).toMap()
        assertEquals("could not load", m["Tank (real)"])
        assertEquals("could not load typed odometer", m["Odometer"])
        // The car's own odometer is still shown.
        assertEquals("1000.0 km → 1010.0 km", headerRows(full, TankResult.NoFillUps, none, false, loadFailed = true).toMap()["Odometer"])
    }
}
