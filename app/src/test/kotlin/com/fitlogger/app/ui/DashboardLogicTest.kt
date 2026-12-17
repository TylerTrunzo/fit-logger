package com.fitlogger.app.ui

import com.fitlogger.obd.record.LiveTotals
import com.fitlogger.obd.record.RecorderStatus
import com.fitlogger.obd.record.TripSummary
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DashboardLogicTest {
    private val now = 10_000_000L
    private val dash = "–"

    private fun latest(vararg kv: Pair<String, Double>, ageMs: Long = 0) =
        kv.associate { (k, v) -> k to (v to now - ageMs) }

    private val normal = latest("coolant_1" to 90.0, "module_voltage" to 14.1, "cvt_fluid_temp" to 80.0,
        "fuel_level" to 62.4, "rpm" to 1500.0, "mil_on" to 0.0)

    private fun rec(
        l: Map<String, Pair<Double, Long>> = normal,
        dtcs: List<String> = emptyList(),
        live: LiveTotals? = LiveTotals(12.0, 1.0, 8.5, true),
        startedMs: Long = now - 7 * 60_000,
    ) = RecorderStatus.Recording(startedMs, 10.0, l, dtcs, false, live)

    private fun view(
        r: RecorderStatus? = rec(),
        paused: Boolean = false,
        imperial: Boolean = false,
        batteryLow: Boolean = false,
        lastTrip: TripSummary? = null,
    ) = dashView(r, paused, now, imperial, batteryLow, lastTrip)

    private fun trip(vararg kv: Pair<String, Double?>) = TripSummary(LinkedHashMap(kv.toMap()), LinkedHashMap())

    @Test
    fun allOk() {
        val v = view()
        assertEquals(DashLevel.OK, v.level)
        assertEquals("CAR OK", v.statusText)
        assertEquals(Units.display("economy_est_l_per_100km", 8.5, false), v.headline)
        assertEquals("this trip (estimate)", v.headlineLabel)
        assertEquals("90.0 °C", v.coolant)
        assertEquals("14.1 V", v.battery)
    }

    @Test
    fun milOnAndStale() {
        val on = view(rec(normal + latest("mil_on" to 1.0)))
        assertEquals(DashLevel.ALERT, on.level)
        assertEquals("CHECK ENGINE LIGHT ON", on.statusText)
        val old = view(rec(normal + latest("mil_on" to 1.0, ageMs = 60_001)))
        assertEquals("CAR OK", old.statusText)
    }

    @Test
    fun troubleCodes() {
        assertEquals("TROUBLE CODE P0420 +1 more", view(rec(dtcs = listOf("P0420", "P0171"))).statusText)
        assertEquals("TROUBLE CODE P0420", view(rec(dtcs = listOf("P0420"))).statusText)
    }

    @Test
    fun hotCoolant() {
        val r = rec(normal + latest("coolant_1" to 108.0))
        assertEquals("ENGINE HOT 108.0 °C", view(r).statusText)
        assertEquals("ENGINE HOT 226.4 °F", view(r, imperial = true).statusText)
        assertEquals("CAR OK", view(rec(normal + latest("coolant_1" to 107.9))).statusText)
    }

    @Test
    fun staleCoolantNoAlert() {
        val v = view(rec(normal + latest("coolant_1" to 115.0, ageMs = 11_000)))
        assertEquals("CAR OK", v.statusText)
        assertEquals(dash, v.coolant)
    }

    @Test
    fun milBeatsHot() {
        val v = view(rec(normal + latest("mil_on" to 1.0, "coolant_1" to 115.0)))
        assertEquals("CHECK ENGINE LIGHT ON", v.statusText)
    }

    @Test
    fun batteryLowText() {
        val v = view(rec(normal + latest("module_voltage" to 12.1)), batteryLow = true)
        assertEquals(DashLevel.ALERT, v.level)
        assertEquals("BATTERY NOT CHARGING 12.1 V", v.statusText)
    }

    @Test
    fun cvtNeverAlerts() {
        val v = view(rec(normal + latest("cvt_fluid_temp" to 130.0)))
        assertEquals("CAR OK", v.statusText)
        assertEquals("130.0 °C", v.cvt)
    }

    @Test
    fun batteryWatchTiming() {
        val w = BatteryWatch()
        // sample times track "now"; build maps relative to the evaluation instant
        fun at(t: Long, volts: Double = 12.2, rpm: Double = 800.0, vAge: Long = 0) =
            w.update(mapOf("module_voltage" to (volts to t - vAge), "rpm" to (rpm to t)), t)
        assertFalse(at(0))
        assertFalse(at(59_000))
        assertTrue(at(60_000))
    }

    @Test
    fun batteryWatchResets() {
        val w = BatteryWatch()
        fun at(t: Long, volts: Double = 12.2, rpm: Double = 800.0, vAge: Long = 0) =
            w.update(mapOf("module_voltage" to (volts to t - vAge), "rpm" to (rpm to t)), t)
        at(0); at(50_000)
        assertFalse(at(55_000, rpm = 400.0))     // cranking/idle-off resets
        assertFalse(at(100_000))                 // timer restarted here
        assertTrue(at(160_000))
        assertFalse(at(161_000, volts = 12.6))   // healthy reading resets
        assertFalse(at(200_000))
        assertFalse(at(230_000, vAge = 10_001))  // stale voltage resets
        assertFalse(at(259_000))
        assertFalse(at(260_000 + 58_000))
        assertTrue(at(260_000 + 59_000))
        w.reset()
        assertFalse(at(400_000))
    }

    @Test
    fun sinceReconnectLabel() {
        val v = view(rec(live = LiveTotals(1.0, 0.1, 7.0, false)))
        assertEquals("since reconnect (estimate)", v.headlineLabel)
    }

    @Test
    fun missingEconomy() {
        assertEquals(dash, view(rec(live = LiveTotals(0.2, 0.0, null, true))).headline)
        val none = view(rec(live = null))
        assertEquals(dash, none.headline)
        assertEquals(dash, none.distance)
    }

    @Test
    fun imperialUnits() {
        val v = view(rec(live = LiveTotals(16.09344, 1.0, 10.0, true)), imperial = true)
        assertEquals("23.5 mpg", v.headline)
        assertEquals("10.0 mi", v.distance)
        assertEquals("194.0 °F", v.coolant)
    }

    @Test
    fun elapsedTime() {
        assertEquals("1:05", view(rec(startedMs = now - 65 * 60_000)).time)
        assertEquals("0:07", view(rec(startedMs = now - 7 * 60_000)).time)
    }

    @Test
    fun tank() {
        assertEquals("62 %", view().tank)
        assertEquals(dash, view(rec(normal + latest("fuel_level" to 62.4, ageMs = 61_000))).tank)
    }

    @Test
    fun offlineStatuses() {
        for (r in listOf(null, RecorderStatus.Ended("x"))) {
            val v = view(r)
            assertEquals(DashLevel.OFFLINE, v.level)
            assertEquals("Not connected", v.statusText)
        }
        assertEquals("Connecting", view(RecorderStatus.Connecting).statusText)
        assertEquals("Waiting for engine", view(RecorderStatus.Waiting(1L)).statusText)
        val p = view(rec(), paused = true)
        assertEquals("Logging paused", p.statusText)
        assertEquals(DashLevel.OFFLINE, p.level)
    }

    @Test
    fun lastTripAndNone() {
        val t = trip("economy_est_l_per_100km" to 7.0, "trip_distance_km" to 20.0, "duration_s" to 1800.0)
        val v = view(null, lastTrip = t)
        assertEquals(Units.display("economy_est_l_per_100km", 7.0, false), v.headline)
        assertEquals("last trip (estimate)", v.headlineLabel)
        assertEquals("20.0 km", v.distance)
        assertEquals("0:30", v.time)
        assertEquals(listOf(dash, dash, dash, dash), listOf(v.coolant, v.battery, v.cvt, v.tank))
        val n = view(null)
        assertEquals(dash, n.headline)
        assertEquals("No trips yet", n.headlineLabel)
    }
}
