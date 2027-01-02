package com.fitlogger.obd.warn

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

class LiveAlertsTest {
    private fun snap(now: Long, vararg kv: Pair<String, Double>): Map<String, Pair<Double, Long>> =
        kv.associate { (k, v) -> k to (v to now) }

    /** Feeds one fresh reading set per second from [fromS] to [toS] inclusive; returns every warning raised. */
    private fun run(
        alerts: LiveAlerts, fromS: Int, toS: Int, vararg kv: Pair<String, Double>,
    ): List<Warning> = (fromS..toS).flatMap { s -> alerts.update(snap(s * 1000L, *kv), s * 1000L) }

    @Test fun overheatAfterTwentySeconds() {
        val a = LiveAlerts(previousMilOn = false)
        assertTrue(run(a, 0, 19, "coolant_1" to 114.0).isEmpty())
        val w = a.update(snap(20_000, "coolant_1" to 114.0), 20_000)
        assertEquals(1, w.size)
        assertEquals("coolant", w[0].rule)
        assertTrue(w[0].live)
        assertEquals(20_000L, w[0].tMs)
        assertEquals(114.0, w[0].value)
        assertEquals(113.0, w[0].threshold)
        assertEquals("Coolant 114 °C (limit 113 °C)", w[0].detail)
    }

    @Test fun cvtFluidHotForTwentySeconds() {
        val a = LiveAlerts(previousMilOn = false)
        assertTrue(run(a, 0, 60, "cvt_fluid_temp" to 119.0).isEmpty(), "under the limit")
        assertTrue(run(a, 61, 80, "cvt_fluid_temp" to 121.0).isEmpty())
        val w = a.update(snap(81_000, "cvt_fluid_temp" to 121.0), 81_000)
        assertEquals(1, w.size)
        assertEquals("cvt", w[0].rule)
        assertTrue(w[0].live)
        assertEquals(121.0, w[0].value)
        assertEquals(120.0, w[0].threshold)
        assertEquals("CVT fluid 121 °C (the app's own limit 120 °C)", w[0].detail)
        assertTrue(run(a, 82, 300, "cvt_fluid_temp" to 125.0).isEmpty(), "once per trip")
    }

    @Test fun cvtFluidHoldResetsWhenItCoolsOrTheReadingStops() {
        val a = LiveAlerts(previousMilOn = false)
        assertTrue(run(a, 0, 15, "cvt_fluid_temp" to 122.0).isEmpty())
        assertTrue(run(a, 16, 17, "cvt_fluid_temp" to 110.0).isEmpty())
        assertTrue(run(a, 18, 36, "cvt_fluid_temp" to 122.0).isEmpty())
        // The reading goes stale (Honda readings off, or the block stopped answering): the hold starts over.
        val stale = snap(36_000, "cvt_fluid_temp" to 122.0)
        assertTrue(a.update(stale, 50_000).isEmpty())
        assertTrue(run(a, 51, 70, "cvt_fluid_temp" to 122.0).isEmpty())
        assertEquals(1, run(a, 71, 72, "cvt_fluid_temp" to 122.0).size)
    }

    @Test fun overheatOnlyOnce() {
        val a = LiveAlerts(previousMilOn = false)
        val all = run(a, 0, 120, "coolant_1" to 115.0)
        assertEquals(1, all.count { it.rule == "coolant" })
    }

    @Test fun overheatHoldResetsWhenCoolantDrops() {
        val a = LiveAlerts(previousMilOn = false)
        assertTrue(run(a, 0, 15, "coolant_1" to 114.0).isEmpty())
        assertTrue(run(a, 16, 17, "coolant_1" to 100.0).isEmpty())
        assertTrue(run(a, 18, 36, "coolant_1" to 114.0).isEmpty())
        assertEquals(1, run(a, 37, 38, "coolant_1" to 114.0).size)
    }

    @Test fun lowVoltageSixtySeconds() {
        val a = LiveAlerts(previousMilOn = false)
        assertTrue(run(a, 0, 59, "module_voltage" to 12.2, "rpm" to 1500.0).isEmpty())
        val w = a.update(snap(60_000, "module_voltage" to 12.2, "rpm" to 1500.0), 60_000)
        assertEquals(1, w.size)
        assertEquals("charging", w[0].rule)
        assertTrue(w[0].live)
        assertEquals(12.2, w[0].value)
        assertEquals(12.4, w[0].threshold)
        assertEquals("Voltage below 12.4 V for 60 s with the engine running", w[0].detail)
        assertTrue(run(a, 61, 200, "module_voltage" to 12.2, "rpm" to 1500.0).isEmpty())
    }

    @Test fun brieflyLowVoltageNoAlert() {
        val a = LiveAlerts(previousMilOn = false)
        val all = run(a, 0, 40, "module_voltage" to 12.2, "rpm" to 1500.0) +
            run(a, 41, 200, "module_voltage" to 13.8, "rpm" to 1500.0)
        assertTrue(all.isEmpty())
    }

    @Test fun lowVoltageEngineOffNoAlert() {
        val a = LiveAlerts(previousMilOn = false)
        assertTrue(run(a, 0, 200, "module_voltage" to 12.0, "rpm" to 0.0).isEmpty())
    }

    @Test fun staleReadingResetsHold() {
        val a = LiveAlerts(previousMilOn = false)
        assertTrue(run(a, 0, 50, "module_voltage" to 12.2, "rpm" to 1500.0).isEmpty())
        // Readings stop updating: the values stay at the t=50 s timestamp while time moves on.
        val stale = snap(50_000, "module_voltage" to 12.2, "rpm" to 1500.0)
        assertTrue(a.update(stale, 56_000).isEmpty())
        assertTrue(a.update(stale, 70_000).isEmpty())
        // Fresh again: the hold restarts from here, not from t=0.
        assertTrue(run(a, 71, 120, "module_voltage" to 12.2, "rpm" to 1500.0).isEmpty())
        assertEquals(1, run(a, 131, 131, "module_voltage" to 12.2, "rpm" to 1500.0).size)
    }

    @Test fun milTurnsOn() {
        val a = LiveAlerts(previousMilOn = false)
        assertTrue(a.update(snap(1000, "mil_on" to 0.0), 1000).isEmpty())
        val w = a.update(snap(2000, "mil_on" to 1.0), 2000)
        assertEquals(1, w.size)
        assertEquals("dtc", w[0].rule)
        assertTrue(w[0].live)
        assertEquals("Check-engine light came on", w[0].detail)
        assertTrue(a.update(snap(3000, "mil_on" to 1.0), 3000).isEmpty())
    }

    @Test fun milAlreadyOnLastTripNoAlert() {
        val a = LiveAlerts(previousMilOn = true)
        assertTrue(a.update(snap(1000, "mil_on" to 1.0), 1000).isEmpty())
    }

    @Test fun milOnFirstEverTripAlerts() {
        val a = LiveAlerts(previousMilOn = null)
        assertEquals(1, a.update(snap(1000, "mil_on" to 1.0), 1000).size)
    }
}
