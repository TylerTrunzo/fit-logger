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
        lastTripLoaded: Boolean = true,
    ) = dashView(r, paused, now, imperial, batteryLow, lastTrip, lastTripLoaded)

    private fun trip(vararg kv: Pair<String, Double?>) = TripSummary(LinkedHashMap(kv.toMap()), LinkedHashMap())

    @Test
    fun allOk() {
        val v = view()
        assertEquals(DashLevel.OK, v.level)
        assertEquals("CAR OK", v.statusText)
        assertEquals("8.5", v.headline)
        assertEquals("L/100 km this trip (estimate)", v.headlineLabel)
        assertEquals("90.0", v.coolant)
        assertEquals("1500", v.rpm)
        assertEquals("80.0", v.cvt)
        assertEquals(listOf("RPM", "Distance km", "Time h:min", "Coolant °C", "CVT °C"),
            listOf(v.rpmLabel, v.distanceLabel, v.timeLabel, v.coolantLabel, v.cvtLabel))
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
        assertEquals("130.0", v.cvt)
    }

    // The screen updates about once a second; tests step every 5 s so no step looks like a background gap.
    private fun BatteryWatch.run(from: Long, to: Long, volts: Double = 12.2, rpm: Double = 800.0, vAge: Long = 0): Boolean {
        var t = from
        var r = false
        while (t <= to) {
            r = update(mapOf("module_voltage" to (volts to t - vAge), "rpm" to (rpm to t)), t)
            t += 5_000
        }
        return r
    }

    @Test
    fun batteryWatchTiming() {
        val w = BatteryWatch()
        assertFalse(w.run(0, 55_000))
        assertTrue(w.run(60_000, 60_000))
    }

    @Test
    fun batteryWatchResets() {
        val w = BatteryWatch()
        w.run(0, 50_000)
        assertFalse(w.run(55_000, 55_000, rpm = 400.0)) // cranking/idle-off resets
        assertFalse(w.run(60_000, 100_000))             // timer restarted at 60 s
        assertFalse(w.run(105_000, 115_000))
        assertTrue(w.run(120_000, 120_000))
        assertFalse(w.run(125_000, 125_000, volts = 12.6)) // healthy reading resets
        assertFalse(w.run(130_000, 180_000))
        assertFalse(w.run(185_000, 185_000, vAge = 10_001)) // stale voltage resets
        assertFalse(w.run(190_000, 240_000))
        assertTrue(w.run(245_000, 250_000))
        w.reset()
        assertFalse(w.run(400_000, 400_000))
    }

    @Test
    fun batteryWatchResetsAfterBackgroundGap() {
        val w = BatteryWatch()
        w.run(0, 55_000)
        assertFalse(w.run(70_000, 70_000)) // 15 s since the last update: hold time starts over, no instant alert
        assertFalse(w.run(75_000, 120_000))
        assertTrue(w.run(130_000, 130_000))
    }

    @Test
    fun sinceReconnectLabel() {
        val v = view(rec(live = LiveTotals(1.0, 0.1, 7.0, false)))
        assertEquals("L/100 km since reconnect (estimate)", v.headlineLabel)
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
        assertEquals("23.5", v.headline)
        assertEquals("mpg this trip (estimate)", v.headlineLabel)
        assertEquals("10.0", v.distance)
        assertEquals("Distance mi", v.distanceLabel)
        assertEquals("194.0", v.coolant)
        assertEquals("Coolant °F", v.coolantLabel)
        assertEquals("CVT °F", v.cvtLabel)
        assertEquals("RPM", v.rpmLabel)
    }

    @Test
    fun elapsedTime() {
        assertEquals("1:05", view(rec(startedMs = now - 65 * 60_000)).time)
        assertEquals("0:07", view(rec(startedMs = now - 7 * 60_000)).time)
    }

    @Test
    fun rpm() {
        assertEquals("1500", view().rpm)
        assertEquals("2346", view(rec(normal + latest("rpm" to 2345.6))).rpm)
        assertEquals(dash, view(rec(normal + latest("rpm" to 1500.0, ageMs = 10_001))).rpm)
        assertEquals(dash, view(rec(normal - "rpm")).rpm)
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
        assertEquals("7.0", v.headline)
        assertEquals("L/100 km last trip (estimate)", v.headlineLabel)
        assertEquals("20.0", v.distance)
        assertEquals("0:30", v.time)
        assertEquals(listOf(dash, dash, dash), listOf(v.coolant, v.cvt, v.rpm))
        val n = view(null)
        assertEquals(dash, n.headline)
        assertEquals("No trips yet", n.headlineLabel)
    }

    @Test
    fun loadingLastTripShowsEmptyLabel() {
        val v = view(null, lastTripLoaded = false)
        assertEquals(dash, v.headline)
        assertEquals("", v.headlineLabel)
    }

    @Test
    fun zeroEconomyStaysDash() {
        val v = view(rec(live = LiveTotals(1.0, 0.1, 0.0, true)), imperial = true)
        assertEquals(dash, v.headline)
    }
}
