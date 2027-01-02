package com.fitlogger.obd.record

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TripSummarizerTest {
    private val ecu = "18DAF10E"

    /** Builds time-ordered synthetic samples; [at] is in seconds. */
    private class Samples {
        val list = mutableListOf<Sample>()
        fun at(sec: Double, key: String, v: Double?, source: String = "18DAF10E") {
            list += Sample((sec * 1000).toLong(), source, key, v, if (v == null) "FF" else null)
        }
    }

    private fun build(block: Samples.() -> Unit) = Samples().apply(block).list

    private fun summarize(
        samples: List<Sample>,
        endSec: Double = 200.0,
        once: List<OncePerTripRecord> = emptyList(),
        events: List<TripEvent> = emptyList(),
        closeReason: String? = null,
    ) = TripSummarizer.summarize(0, (endSec * 1000).toLong(), samples.asSequence(), once, events, closeReason)

    /** Steps of [stepSec] from [fromSec] (inclusive) to [toSec] (inclusive). */
    private fun steps(fromSec: Double, toSec: Double, stepSec: Double = 0.5): List<Double> {
        val n = Math.round((toSec - fromSec) / stepSec).toInt()
        return (0..n).map { fromSec + it * stepSec }
    }

    /**
     * coolant_max_at_speed_c: the hottest coolant reading taken once the car had been at 40 km/h or more for two
     * minutes without a break. A slow crawl, and the first two minutes after it, do not count.
     */
    @Test fun coolantMaxAtSpeedLeavesOutCrawlingAndTheTwoMinutesAfterIt() {
        val s = build {
            // 0–300 s: crawling at 10 km/h, coolant swinging up to 96.
            for (t in steps(0.0, 300.0, 1.0)) { at(t, "speed", 10.0); at(t + 0.1, "coolant_1", if (t < 200) 90.0 else 96.0) }
            // 301–420 s: back at 90 km/h, coolant still 95 for the first two minutes.
            for (t in steps(301.0, 420.0, 1.0)) { at(t, "speed", 90.0); at(t + 0.1, "coolant_1", 95.0) }
            // 421–600 s: two minutes at speed have passed; 85, with one reading of 87.
            for (t in steps(421.0, 600.0, 1.0)) { at(t, "speed", 90.0); at(t + 0.1, "coolant_1", if (t == 500.0) 87.0 else 85.0) }
            // 601–660 s: one dip to 30 km/h restarts the two minutes, so this 99 is left out.
            at(601.0, "speed", 30.0)
            for (t in steps(602.0, 660.0, 1.0)) { at(t, "speed", 90.0); at(t + 0.1, "coolant_1", 99.0) }
        }
        val n = summarize(s, endSec = 660.0).numbers
        assertEquals(99.0, n["coolant_max_c"])
        assertEquals(87.0, n["coolant_max_at_speed_c"])
    }

    @Test fun coolantMaxAtSpeedIsEmptyWithoutTimeAtSpeedOrWithoutFreshSpeed() {
        val crawl = build { for (t in steps(0.0, 400.0, 1.0)) { at(t, "speed", 20.0); at(t + 0.1, "coolant_1", 95.0) } }
        assertEquals(null, summarize(crawl, endSec = 400.0).numbers["coolant_max_at_speed_c"])
        // Speed readings stop for 10 s: the car may have slowed meanwhile, so the two minutes start over.
        val gap = build {
            for (t in steps(0.0, 100.0, 1.0)) at(t, "speed", 90.0)
            for (t in steps(110.0, 260.0, 1.0)) { at(t, "speed", 90.0); at(t + 0.1, "coolant_1", if (t < 230) 94.0 else 91.0) }
            // A coolant reading with no speed reading in the last 5 s does not count either.
            at(270.0, "coolant_1", 97.0)
        }
        val n = summarize(gap, endSec = 270.0).numbers
        assertEquals(97.0, n["coolant_max_c"])
        assertEquals(91.0, n["coolant_max_at_speed_c"], "only readings from 230 s on, with a fresh speed")
    }

    @Test fun blockReadsCounted() {
        val s = build {
            at(1.0, "rpm", 800.0)
            at(2.0, "did_1234", null, "18DAF10E")
            at(3.0, "did_1234", null, "18DAF10E")
            at(3.5, "did_0abc", null, "18DAF128")
            at(4.0, "pid_41", null)
        }
        val r = summarize(s, events = listOf(TripEvent(0, "honda_learning", "on")))
        assertEquals(3.0, r.numbers["honda_block_reads"])
        assertEquals("on", r.texts["honda_learning"])
        assertEquals(0.0, summarize(build { at(1.0, "rpm", 800.0) }, events = listOf(TripEvent(0, "honda_learning", "on"))).numbers["honda_block_reads"])
    }

    @Test fun valuesPerSecondIgnoresDecodedValues() {
        val s = build {
            at(1.0, "rpm", 800.0)
            at(2.0, "rpm", 800.0)
            at(1.0, "cvt_ratio", 2.0, "decoded")
            at(2.0, "cvt_ratio", 2.0, "decoded")
        }
        assertEquals(2.0 / 200.0, summarize(s).numbers["values_per_s"]!!, 1e-9)
    }

    @Test fun valuesPerSecondIgnoresPhoneSensorValues() {
        val s = build {
            at(1.0, "rpm", 800.0)
            at(2.0, "rpm", 800.0)
            at(1.0, "phone_accel_x", 0.3, "PHONE")
            at(1.0, "phone_pressure", 101.3, "PHONE")
            at(2.0, "phone_battery_pct", 80.0, "PHONE")
        }
        val r = summarize(s)
        assertEquals(2.0 / 200.0, r.numbers["values_per_s"]!!, 1e-9)
        assertEquals(summarize(build { at(1.0, "rpm", 800.0); at(2.0, "rpm", 800.0) }).numbers, r.numbers)
    }

    @Test fun learningTextFromEvent() {
        val r = summarize(build { at(1.0, "rpm", 800.0) }, events = listOf(TripEvent(0, "honda_learning", "off")))
        assertEquals("off", r.texts["honda_learning"])
        assertEquals(null, r.numbers["honda_block_reads"], "learning off: unknown, never 0")
    }

    @Test fun learningTestSummary() {
        val rpm = build { at(1.0, "rpm", 800.0) }
        fun marker(t: Long, d: String) = TripEvent(t, "learning_marker", d)
        assertNull(summarize(rpm).texts["learning_test"])
        assertTrue("learning_test" in summarize(rpm).texts && "learning_test" in TripSummarizer.textKeys)
        val partial = listOf(marker(1, "baseline:start"), marker(2, "baseline:end"), marker(3, "ac_on:start"), marker(4, "aborted:moving"))
        assertEquals("partial", summarize(rpm, events = partial).texts["learning_test"])
        assertEquals("partial", summarize(rpm, events = listOf(marker(1, "final_idle:start"), marker(2, "final_idle:skipped"))).texts["learning_test"])
        val complete = partial + listOf(marker(5, "baseline:start"), marker(6, "final_idle:start"), marker(7, "final_idle:end"))
        assertEquals("complete", summarize(rpm, events = complete).texts["learning_test"])
        assertNull(summarize(rpm, events = listOf(TripEvent(1, "note", "final_idle:end"))).texts["learning_test"], "only markers count")
    }

    @Test fun noLearningEventGivesNulls() {
        val r = summarize(build { at(1.0, "rpm", 800.0); at(2.0, "did_1234", null) })
        assertEquals(null, r.texts["honda_learning"])
        assertEquals(null, r.numbers["honda_block_reads"])
        assertTrue("honda_block_reads" in r.numbers && "honda_learning" in r.texts)
    }

    @Test fun distanceIntegratesSpeed() {
        val s = build { steps(0.0, 100.0).forEach { at(it, "speed", 36.0) } }
        assertEquals(1.0, summarize(s).numbers["distance_km"]!!, 0.01)
    }

    @Test fun gapNotIntegrated() {
        val s = build {
            steps(0.0, 50.0).forEach { at(it, "speed", 36.0) }
            steps(70.0, 120.0).forEach { at(it, "speed", 36.0) } // 20 s gap between 50 and 70
        }
        assertEquals(1.0, summarize(s).numbers["distance_km"]!!, 0.01)
    }

    @Test fun warmupNullWhenNeverWarm() {
        val s = build { steps(0.0, 60.0, 1.0).forEach { at(it, "coolant_1", 40.0 + it / 2) } } // max 70 °C
        val n = summarize(s).numbers
        assertNull(n["warmup_s"])
        assertEquals(40.0, n["coolant_start_c"])
        assertEquals(70.0, n["coolant_end_c"])
    }

    @Test fun warmupReached() {
        val s = build { steps(0.0, 100.0, 1.0).forEach { at(it, "coolant_1", 40.0 + it / 2) } } // 80 °C at 80 s
        assertEquals(80.0, summarize(s).numbers["warmup_s"]!!, 1e-9)
    }

    @Test fun idleVsMoving() {
        val s = build {
            steps(0.0, 30.0).forEach { at(it, "rpm", 800.0); at(it, "speed", 0.0) }
            steps(30.5, 90.0).forEach { at(it, "rpm", 2000.0); at(it, "speed", 50.0) }
        }
        val n = summarize(s).numbers
        assertEquals(30.5, n["idle_s"]!!, 0.01) // the 30.0 → 30.5 interval starts at speed 0
        assertEquals(59.5, n["moving_s"]!!, 0.01)
        assertEquals(50.0, n["speed_moving_avg_kmh"]!!, 1e-9)
        assertEquals(0.0, n["speed_min_kmh"])
        assertEquals(50.0, n["speed_max_kmh"])
        assertEquals(90.0, n["engine_on_s"]!!, 0.01)
    }

    private fun fuelTrip(status: Double, lambda: Double) = build {
        steps(0.0, 147.0).forEach {
            at(it, "fuel_system_1_status", status)
            at(it, "commanded_lambda", lambda)
            at(it, "maf_a", 10.0)
        }
    }

    @Test fun fuelFromMaf() {
        // 147 s at 10 g/s of air = 100 g of fuel = 0.1342 L, raised by the pump calibration (x 1.10).
        val n = summarize(fuelTrip(2.0, 1.0)).numbers
        assertEquals(0.1342 * TripSummarizer.FUEL_CALIBRATION, n["fuel_used_est_l"]!!, 0.0005)
        assertEquals(1.10, TripSummarizer.FUEL_CALIBRATION)
        assertEquals(0.0, n["fuel_est_lambda_missing_s"])
    }

    @Test fun fuelCutIsZero() = assertEquals(0.0, summarize(fuelTrip(4.0, 1.0)).numbers["fuel_used_est_l"]!!, 1e-9)

    @Test fun enrichmentUsesLambda() =
        assertEquals(0.1579 * 1.10, summarize(fuelTrip(4.0, 0.85)).numbers["fuel_used_est_l"]!!, 0.0005)

    @Test fun fuelLambdaMissingCounted() {
        val s = build { steps(0.0, 147.0).forEach { at(it, "fuel_system_1_status", 2.0); at(it, "maf_a", 10.0) } }
        val n = summarize(s).numbers
        assertEquals(0.1342 * 1.10, n["fuel_used_est_l"]!!, 0.0005)
        assertEquals(147.0, n["fuel_est_lambda_missing_s"]!!, 0.01)
    }

    @Test fun warmTrimsOnlyWhenWarm() {
        val s = build {
            steps(0.0, 20.0, 1.0).forEach {
                at(it, "coolant_1", if (it <= 9.0) 65.0 else 75.0)
                at(it, "rpm", 800.0)
                at(it, "stft_b1", if (it <= 9.0) -5.0 else 1.0)
            }
        }
        val n = summarize(s).numbers
        assertEquals(1.0, n["warm_stft_avg"]!!, 1e-9)
        assertEquals(1.0, n["warm_stft_min"])
        assertEquals(1.0, n["warm_stft_max"])
        assertEquals((-5.0 * 10 + 1.0 * 11) / 21, n["stft_avg"]!!, 1e-9)
    }

    @Test fun warmNeedsFreshCoolant() {
        val s = build {
            at(0.0, "coolant_1", 75.0)
            steps(0.0, 11.0).forEach { at(it, "rpm", 800.0) }
            at(11.0, "stft_b1", 2.0) // coolant last read 11 s ago
        }
        val n = summarize(s).numbers
        assertNull(n["warm_stft_avg"])
        assertEquals(2.0, n["stft_avg"])
    }

    @Test fun runningVoltage() {
        val s = build {
            at(0.0, "rpm", 0.0)
            at(0.5, "adapter_voltage", 12.4, "ADAPTER")
            at(1.0, "rpm", 800.0)
            at(1.5, "adapter_voltage", 14.1, "ADAPTER")
            at(2.0, "rpm", 800.0)
            at(2.5, "adapter_voltage", 10.8, "ADAPTER")
        }
        val n = summarize(s).numbers
        assertEquals(10.8, n["running_voltage_min"])
        assertEquals(1.0, n["running_samples_below_11v"])
        assertEquals(12.4, n["adapter_voltage_before_start"])
        assertEquals(10.8, n["adapter_voltage_min"])
        assertEquals(14.1, n["adapter_voltage_max"])
    }

    @Test fun crankAndRestVoltage() {
        val base = build {
            at(0.0, "adapter_voltage", 12.6, "ADAPTER")
            at(1.0, "rpm", 0.0)
            at(2.0, "rpm", 800.0)
            at(2.5, "adapter_voltage", 14.1, "ADAPTER")
            at(3.0, "rpm", 800.0)
        }
        val crank = build {
            at(-6.0, "rest_voltage", 12.6, "ADAPTER")
            at(-5.0, "crank_voltage", 12.6, "ADAPTER")
            at(-4.0, "crank_voltage", 9.8, "ADAPTER")
            at(-3.0, "crank_voltage", 11.9, "ADAPTER")
        }
        val without = summarize(base).numbers
        val with = summarize(crank + base).numbers
        assertEquals(9.8, with["crank_voltage_min"])
        assertEquals(12.6, with["rest_voltage"])
        assertNull(without["crank_voltage_min"])
        assertNull(without["rest_voltage"])
        for (k in listOf(
            "adapter_voltage_min", "adapter_voltage_avg", "adapter_voltage_max", "adapter_voltage_before_start",
            "running_voltage_min", "running_samples_below_11v", "values_per_s",
        )) assertEquals(without[k], with[k], k)
        assertEquals(12.6, with["adapter_voltage_before_start"])
        assertEquals(14.1, with["running_voltage_min"])
    }

    @Test fun economyNullUnderHalfKm() {
        val s = build {
            steps(0.0, 40.0).forEach { at(it, "speed", 36.0); at(it, "maf_a", 10.0) } // 0.4 km
        }
        val n = summarize(s).numbers
        assertEquals(0.4, n["distance_km"]!!, 0.01)
        assertTrue(n["fuel_used_est_l"]!! > 0)
        assertNull(n["economy_est_l_per_100km"])
    }

    @Test fun economyComputed() {
        val s = build { steps(0.0, 100.0).forEach { at(it, "speed", 36.0); at(it, "maf_a", 14.7) } } // 1 km, 100 g
        assertEquals(100.0 / 745 * 100 * 1.10, summarize(s).numbers["economy_est_l_per_100km"]!!, 0.01)
    }

    @Test fun absentChannelIsNull() {
        val s = build {
            steps(0.0, 10.0).forEach { at(it, "rpm", 800.0) }
            at(5.0, "maf_a", null) // raw only: ignored
        }
        val r = summarize(s)
        for (k in listOf(
            "distance_km", "gps_distance_km", "speed_avg_kmh", "maf_avg_gs", "fuel_used_est_l", "coolant_start_c",
            "warmup_s", "dtc_count", "catalyst_temp_max_c", "running_voltage_min", "running_samples_below_11v",
            "adapter_voltage_before_start", "economy_est_l_per_100km", "fuel_est_lambda_missing_s", "moving_s",
            "crank_voltage_min", "rest_voltage",
        )) assertNull(r.numbers[k], k)
        assertEquals(800.0, r.numbers["rpm_avg"])
        assertNull(r.texts["dtc_codes"])
        assertNull(r.texts["readiness"])
        assertEquals("No scan (ECU did not answer); trip-end stored read: no answer", r.texts["dtc_scan_status"])
        assertEquals(21.0 / 200.0, r.numbers["values_per_s"]!!, 1e-9)
    }

    @Test fun dtcTexts() {
        val once = listOf(
            OncePerTripRecord(1, "readiness", "mil", "1"),
            OncePerTripRecord(1, "readiness", "dtc_count", "1"),
            OncePerTripRecord(1, "readiness", "raw", "81076500"),
            OncePerTripRecord(2, "dtc_stored", "P0301", "trip_start"),
            OncePerTripRecord(3, "dtc_pending", "P0301", "trip_start"),
            OncePerTripRecord(3, "dtc_pending", "P0420", "trip_start"),
            OncePerTripRecord(4, "dtc_permanent", "none", "trip_start"),
        )
        val r = summarize(emptyList(), once = once)
        assertEquals("P0301 (stored), P0301 (pending), P0420 (pending)", r.texts["dtc_codes"])
        assertEquals("Full scan at trip start: stored, pending, permanent; trip-end stored read: no answer", r.texts["dtc_scan_status"])
        assertEquals("81076500", r.texts["readiness"])
        assertEquals(2.0, r.numbers["dtc_count"])
    }

    @Test fun dtcNoneAndPartialScan() {
        val once = listOf(
            OncePerTripRecord(2, "dtc_stored", "none", "trip_start"),
            OncePerTripRecord(3, "dtc_pending", "none", "trip_start"),
        )
        val r = summarize(emptyList(), once = once)
        assertEquals("none", r.texts["dtc_codes"])
        assertEquals("Partial scan at trip start: stored, pending; trip-end stored read: no answer", r.texts["dtc_scan_status"])
        assertEquals(0.0, r.numbers["dtc_count"])
    }

    private fun startScan(stored: String) = listOf(
        OncePerTripRecord(2, "dtc_stored", stored, "trip_start"),
        OncePerTripRecord(3, "dtc_pending", "none", "trip_start"),
        OncePerTripRecord(4, "dtc_permanent", "none", "trip_start"),
    )

    @Test fun dtcSeenAtStartAndEndListedOnce() {
        val r = summarize(emptyList(), once = startScan("P0301") + OncePerTripRecord(9, "dtc_stored", "P0301", "trip_end"))
        assertEquals("P0301 (stored)", r.texts["dtc_codes"])
        assertEquals(1.0, r.numbers["dtc_count"])
        assertEquals("Full scan at trip start: stored, pending, permanent; trip-end stored read: answered", r.texts["dtc_scan_status"])
    }

    @Test fun dtcOnlyAtEndMarked() {
        val r = summarize(emptyList(), once = startScan("P0301") + listOf(
            OncePerTripRecord(9, "dtc_stored", "P0301", "trip_end"),
            OncePerTripRecord(9, "dtc_stored", "P0420", "trip_end"),
        ))
        assertEquals("P0301 (stored), P0420 (stored, at trip end)", r.texts["dtc_codes"])
        assertEquals(2.0, r.numbers["dtc_count"])
    }

    @Test fun endReadNotAttemptedWhenTheTripDidNotEndByTheEngine() {
        for (reason in listOf("interrupted", "stopped", "paused", "link_lost", "error")) {
            val r = summarize(emptyList(), once = startScan("none"), closeReason = reason)
            assertEquals(
                "Full scan at trip start: stored, pending, permanent; trip-end stored read: not attempted",
                r.texts["dtc_scan_status"],
                reason,
            )
        }
    }

    @Test fun endReadNoAnswerOnlyWhenItWasAttempted() {
        for (reason in listOf("engine_off", "no_response", "idle_disconnect")) {
            val r = summarize(emptyList(), once = startScan("none"), closeReason = reason)
            assertEquals(
                "Full scan at trip start: stored, pending, permanent; trip-end stored read: no answer",
                r.texts["dtc_scan_status"],
                reason,
            )
        }
        // A trip-end record means it answered, whatever the close reason.
        val r = summarize(emptyList(), once = startScan("none") + OncePerTripRecord(9, "dtc_stored", "none", "trip_end"), closeReason = "stopped")
        assertEquals("Full scan at trip start: stored, pending, permanent; trip-end stored read: answered", r.texts["dtc_scan_status"])
    }

    @Test fun onlyEndReadAnsweredIsNoScan() {
        val r = summarize(emptyList(), once = listOf(OncePerTripRecord(9, "dtc_stored", "none", "trip_end")))
        val status = r.texts["dtc_scan_status"]!!
        assertTrue(status.startsWith("No scan"), status)
        assertTrue("Partial scan" !in status, status)
        assertEquals("No scan (ECU did not answer); trip-end stored read: answered", status)
        assertEquals("none", r.texts["dtc_codes"])
        assertEquals(0.0, r.numbers["dtc_count"])
    }

    @Test fun rawDtcKeepsPhase() {
        val r = summarize(emptyList(), once = listOf(
            OncePerTripRecord(2, "dtc_stored", "raw:trip_start", "43FF"),
            OncePerTripRecord(9, "dtc_stored", "18DAF10E:raw:trip_end", "43EE"),
        ))
        assertEquals("raw 43FF (stored), 18DAF10E:raw 43EE (stored, at trip end)", r.texts["dtc_codes"])
        assertEquals(0.0, r.numbers["dtc_count"])
        assertEquals("Partial scan at trip start: stored; trip-end stored read: answered", r.texts["dtc_scan_status"])
    }

    @Test fun flags() {
        val s = build {
            steps(0.0, 20.0).forEach { at(it, "rpm", 800.0) }
            steps(60.0, 70.0).forEach { at(it, "rpm", 800.0) } // one 40 s gap
        }
        val r = summarize(s, events = listOf(TripEvent(0, "unlogged_driving", "12.5")))
        assertEquals("short trip; 1 gap > 30 s; unlogged driving 12.5 km before this trip; GPS: no fix", r.texts["flags"])
        assertEquals(1.0, r.numbers["gap_count"])
        assertEquals(40.0, r.numbers["longest_gap_s"]!!, 1e-9)
        assertEquals(30.0, r.numbers["engine_on_s"]!!, 0.01)
    }

    @Test fun interruptedFromAppRestart() {
        val r = summarize(gpsAndEngine(), events = listOf(TripEvent(5, "app_restart", "")))
        assertEquals("interrupted", r.texts["flags"])
    }

    @Test fun interruptedFromCloseReason() {
        assertEquals("interrupted", summarize(gpsAndEngine(), closeReason = "interrupted").texts["flags"])
        assertNull(summarize(gpsAndEngine(), closeReason = "engine_off").texts["flags"])
    }

    private fun gpsAndEngine() = (gpsTrip() + longEngine()).sortedBy { it.tMs }

    private fun longEngine() = build { steps(0.0, 100.0).forEach { at(it, "rpm", 800.0) } }

    /** Due north along a meridian: 0.0001° latitude ≈ 11.12 m per second, accuracy 5 m (one 40 m fix ignored). */
    private fun gpsTrip() = build {
        steps(0.0, 100.0, 1.0).forEach {
            at(it, "gps_lat", 45.0 + it * 0.0001, "GPS")
            at(it, "gps_lon", 20.0, "GPS")
            at(it, "gps_accuracy_m", if (it == 50.0) 40.0 else 5.0, "GPS")
        }
    }

    @Test fun gpsDistance() {
        val n = summarize(gpsTrip()).numbers
        assertEquals(1.112, n["gps_distance_km"]!!, 0.005)
    }

    @Test fun gpsGapSkipped() {
        // 40..49 s missing and the 50 s fix is inaccurate → 39 → 51 s (12 s) is skipped; 39 + 49 one-second steps remain
        val s = gpsTrip().filter { it.tMs !in 40_000L..49_000L }
        assertEquals(1.112 * 88 / 100, summarize(s).numbers["gps_distance_km"]!!, 0.005)
    }

    @Test fun plainStatistics() {
        val s = build {
            at(0.0, "engine_load", 10.0); at(1.0, "engine_load", 20.0); at(2.0, "engine_load", 60.0)
            at(0.0, "iat_1", 20.0); at(1.0, "iat_1", 30.0)
            at(0.0, "catalyst_temp_b1s1", 400.0); at(1.0, "catalyst_temp_b1s1", 650.0)
            at(0.0, "fuel_level", 80.0); at(2.0, "fuel_level", 78.0)
        }
        val n = summarize(s).numbers
        assertEquals(10.0, n["load_min"]); assertEquals(30.0, n["load_avg"]); assertEquals(60.0, n["load_max"])
        assertEquals(25.0, n["iat_avg_c"]); assertEquals(30.0, n["iat_max_c"])
        assertEquals(650.0, n["catalyst_temp_max_c"])
        assertEquals(80.0, n["fuel_level_start"]); assertEquals(78.0, n["fuel_level_end"])
        assertEquals(200.0, n["duration_s"])
    }

    @Test fun warmAndRunningSeconds() {
        val s = build {
            steps(0.0, 20.0, 1.0).forEach {
                at(it, "coolant_1", 75.0)
                at(it, "rpm", if (it < 5.0) 0.0 else 800.0)
            }
        }
        val n = summarize(s).numbers
        assertEquals(15.0, n["running_s"]!!, 1e-9) // rpm > 500 from 5 s to 20 s
        assertEquals(15.0, n["warm_s"]!!, 1e-9)
    }

    @Test fun warmSecondsExcludeColdIntervals() {
        val s = build {
            steps(0.0, 20.0, 1.0).forEach {
                at(it, "coolant_1", if (it < 10.0) 60.0 else 75.0)
                at(it, "rpm", 800.0)
            }
        }
        val n = summarize(s).numbers
        assertEquals(20.0, n["running_s"]!!, 1e-9)
        assertEquals(10.0, n["warm_s"]!!, 1e-9) // warm from t = 10 s to 20 s
    }

    @Test fun runningVoltageMaxIgnoresEngineOff() {
        val s = build {
            at(0.0, "rpm", 0.0)
            at(0.5, "module_voltage", 14.4)
            at(1.0, "rpm", 800.0)
            at(1.5, "module_voltage", 13.9)
        }
        val n = summarize(s).numbers
        assertEquals(13.9, n["running_module_voltage_max"])
        assertEquals(14.4, n["module_voltage_max"])
    }

    @Test fun movingAbove80Seconds() {
        val s = build {
            steps(0.0, 10.0, 1.0).forEach { at(it, "speed", 100.0) }
            steps(11.0, 20.0, 1.0).forEach { at(it, "speed", 80.0) } // exactly 80 does not count
            at(40.0, "speed", 120.0) // 20 s gap: not counted
            at(41.0, "speed", 120.0)
        }
        // 0..10 (10 s) + the 10->11 interval starts at 100 (1 s) + 40->41 (1 s)
        assertEquals(12.0, summarize(s).numbers["moving_above_80_s"]!!, 1e-9)
    }

    @Test fun warmSecondsNullWithoutCoolantAndRunningNullWithoutRpm() {
        val rpmOnly = summarize(build { steps(0.0, 10.0, 1.0).forEach { at(it, "rpm", 800.0) } }).numbers
        assertNull(rpmOnly["warm_s"])
        assertEquals(10.0, rpmOnly["running_s"]!!, 1e-9)
        val coolantOnly = summarize(build { steps(0.0, 10.0, 1.0).forEach { at(it, "coolant_1", 80.0) } }).numbers
        assertNull(coolantOnly["running_s"])
        assertNull(coolantOnly["warm_s"])
    }

    @Test fun newKeysNullWithoutInput() {
        val s = build { steps(0.0, 10.0).forEach { at(it, "coolant_1", 80.0) } }
        val n = summarize(s).numbers
        for (k in listOf("warm_s", "running_s", "running_module_voltage_max", "moving_above_80_s")) {
            assertTrue(k in n, k)
            assertNull(n[k], k)
        }
    }

    @Test fun everyColumnDocumented() {
        val r = summarize(gpsAndEngine())
        assertEquals(TripSummarizer.columnDocs.keys.toList(), (r.numbers.keys + r.texts.keys).toList())
        for (k in r.numbers.keys + r.texts.keys) assertTrue(TripSummarizer.columnDocs[k]!!.isNotBlank(), k)
        assertTrue("fuel_est_lambda_missing_s" in r.numbers)
    }

    private fun Samples.dec(sec: Double, key: String, v: Double) = at(sec, key, v, "decoded")
    private val newNumberKeys = listOf(
        "wheel_distance_km", "wheel_distance_coverage_pct", "odometer_start_km", "odometer_end_km",
        "cvt_fluid_temp_start_c", "cvt_fluid_temp_min_c", "cvt_fluid_temp_avg_c", "cvt_fluid_temp_max_c", "cvt_fluid_temp_end_c",
        "cvt_ratio_min", "cvt_ratio_max", "tc_slip_steady_min_rpm", "tc_slip_steady_avg_rpm", "tc_slip_steady_max_rpm",
        "tc_slip_steady_count", "tc_slip_moving_min_rpm", "tc_slip_moving_avg_rpm", "tc_slip_moving_median_rpm",
        "tc_slip_moving_max_rpm", "tc_slip_moving_count", "tc_slip_moving_le50_count",
    )

    @Test fun wheelDistanceTrapezoidUpTo10s() {
        val r = summarize(build { dec(0.0, "wheel_speed_avg", 72.0); dec(6.0, "wheel_speed_avg", 72.0); dec(12.0, "wheel_speed_avg", 72.0) })
        assertEquals(0.24, r.numbers["wheel_distance_km"]!!, 1e-9)
        val gap = summarize(build { dec(0.0, "wheel_speed_avg", 72.0); dec(6.0, "wheel_speed_avg", 72.0); dec(17.0, "wheel_speed_avg", 72.0) })
        assertEquals(0.12, gap.numbers["wheel_distance_km"]!!, 1e-9, "11 s gap adds nothing from wheels")
    }

    @Test fun wheelGapsFilledFromVehicleSpeed() {
        val r = summarize(build {
            for (t in 0..120) {
                at(t.toDouble(), "speed", 70.0)
                if (t <= 60 && t % 5 == 0) dec(t.toDouble(), "wheel_speed_avg", 72.0)
            }
        })
        val fill = 70.0 * 60 / 3600
        assertEquals(1.2 + fill, r.numbers["wheel_distance_km"]!!, 1e-9)
        assertEquals(1.2 / (1.2 + fill) * 100, r.numbers["wheel_distance_coverage_pct"]!!, 1e-9)
        assertEquals(50.7, r.numbers["wheel_distance_coverage_pct"]!!, 0.05)
        assertEquals(r.numbers["distance_km"], r.numbers["trip_distance_km"])
        assertEquals("vehicle speed", r.texts["trip_distance_source"])
    }

    @Test fun tripDistanceUsesWheelsAt90Percent() {
        val r = summarize(build {
            for (t in 0..600) {
                at(t.toDouble(), "speed", 60.0)
                at(t.toDouble(), "maf_a", 10.0)
                if (t % 5 == 0 && t <= 580) dec(t.toDouble(), "wheel_speed_avg", 63.0)
            }
        })
        assertEquals("wheels", r.texts["trip_distance_source"])
        val wheels = r.numbers["wheel_distance_km"]!!
        assertTrue(r.numbers["wheel_distance_coverage_pct"]!! >= 90.0)
        assertEquals(wheels, r.numbers["trip_distance_km"]!!, 1e-12)
        assertEquals(r.numbers["fuel_used_est_l"]!! / wheels * 100, r.numbers["economy_est_l_per_100km"]!!, 1e-9)
    }

    @Test fun noHondaDataLeavesNewKeysNull() {
        val r = summarize(build { steps(0.0, 100.0, 1.0).forEach { at(it, "speed", 50.0); at(it, "rpm", 2000.0) } })
        newNumberKeys.forEach { assertNull(r.numbers[it], it) }
        assertEquals("vehicle speed", r.texts["trip_distance_source"])
        assertEquals(r.numbers["distance_km"], r.numbers["trip_distance_km"])
        assertTrue(newNumberKeys.all { it in r.numbers } && "trip_distance_km" in r.numbers)
        assertEquals(5, TripSummarizer.VERSION)
    }

    @Test fun odometerFirstAndLast() {
        val r = summarize(build { dec(1.0, "odometer_car", 41000.0); dec(50.0, "odometer_car", 41000.0); dec(90.0, "odometer_car", 41012.0) })
        assertEquals(41000.0, r.numbers["odometer_start_km"])
        assertEquals(41012.0, r.numbers["odometer_end_km"])
    }

    @Test fun cvtTemperatureStats() {
        val r = summarize(build { dec(1.0, "cvt_fluid_temp", 30.0); dec(2.0, "cvt_fluid_temp", 50.0); dec(3.0, "cvt_fluid_temp", 40.0) })
        assertEquals(30.0, r.numbers["cvt_fluid_temp_start_c"])
        assertEquals(30.0, r.numbers["cvt_fluid_temp_min_c"])
        assertEquals(40.0, r.numbers["cvt_fluid_temp_avg_c"])
        assertEquals(50.0, r.numbers["cvt_fluid_temp_max_c"])
        assertEquals(40.0, r.numbers["cvt_fluid_temp_end_c"])
        assertFalse(TripSummarizer.columnDocs.getValue("cvt_fluid_temp_avg_c").contains("UNCONFIRMED"))
    }

    @Test fun ratioMinMax() {
        val r = summarize(build { dec(1.0, "cvt_ratio", 2.4); dec(2.0, "cvt_ratio", 0.5); dec(3.0, "cvt_ratio", 1.1) })
        assertEquals(0.5, r.numbers["cvt_ratio_min"])
        assertEquals(2.4, r.numbers["cvt_ratio_max"])
    }

    @Test fun slipSteadyVersusMoving() {
        val r = summarize(build {
            for (t in 0..20) { at(t.toDouble(), "speed", 80.0 + (t % 2)) ; if (t >= 6 && t % 3 == 0) dec(t + 0.1, "tc_slip_rpm", 10.0) }
            for (t in 21..50) { at(t.toDouble(), "speed", 40.0 + (t - 21)); if (t % 3 == 0) dec(t + 0.1, "tc_slip_rpm", 200.0) }
        })
        assertEquals(5.0, r.numbers["tc_slip_steady_count"])
        assertEquals(10.0, r.numbers["tc_slip_steady_avg_rpm"])
        assertEquals(10.0, r.numbers["tc_slip_steady_min_rpm"])
        assertEquals(10.0, r.numbers["tc_slip_steady_max_rpm"])
        assertEquals(10.0, r.numbers["tc_slip_moving_count"], "accelerating 40 to 69 km/h is moving; the first 5 s lack a speed reference")
        assertEquals(200.0, r.numbers["tc_slip_moving_avg_rpm"])
    }

    @Test fun slipMedianAndLe50() {
        val r = summarize(build {
            for (t in 0..10) at(t.toDouble(), "speed", 20.0 + t * 3)
            listOf(10.0, -40.0, 300.0, 50.0, 51.0).forEachIndexed { i, v -> dec(2.0 + i, "tc_slip_rpm", v) }
        })
        assertEquals(5.0, r.numbers["tc_slip_moving_count"])
        assertEquals(3.0, r.numbers["tc_slip_moving_le50_count"])
        assertEquals(50.0, r.numbers["tc_slip_moving_median_rpm"])
        assertEquals(-40.0, r.numbers["tc_slip_moving_min_rpm"])
        assertEquals(300.0, r.numbers["tc_slip_moving_max_rpm"])
        assertEquals(0.0, r.numbers["tc_slip_steady_count"])
        assertNull(r.numbers["tc_slip_steady_avg_rpm"])
        val even = summarize(build { for (t in 0..5) at(t.toDouble(), "speed", 10.0); dec(1.0, "tc_slip_rpm", 1.0); dec(2.0, "tc_slip_rpm", 5.0) })
        assertEquals(3.0, even.numbers["tc_slip_moving_median_rpm"])
    }

    @Test fun negativeTimeStepIgnored() {
        val r = summarize(build {
            at(10.0, "speed", 72.0); at(12.0, "speed", 72.0); at(8.0, "speed", 72.0)
            at(10.0, "maf_a", 10.0); at(9.0, "maf_a", 10.0)
            dec(10.0, "wheel_speed_avg", 72.0); dec(5.0, "wheel_speed_avg", 72.0)
        })
        assertEquals(72.0 * 2 / 3600, r.numbers["distance_km"]!!, 1e-9)
        assertNull(r.numbers["fuel_used_est_l"])
        assertEquals(0.0, r.numbers["wheel_distance_coverage_pct"]!!, 1e-12, "no wheel km from a backwards step")
    }

    @Test fun oneGapWordedSingular() {
        val one = summarize(build { at(1.0, "rpm", 800.0); at(40.0, "rpm", 800.0) }).texts["flags"]!!
        assertTrue("1 gap > 30 s" in one && "1 gaps" !in one)
        val two = summarize(build { at(1.0, "rpm", 800.0); at(40.0, "rpm", 800.0); at(80.0, "rpm", 800.0) }).texts["flags"]!!
        assertTrue("2 gaps > 30 s" in two)
    }

    @Test fun wheelGapInMiddleFilledFromVehicleSpeed() {
        // wheels every 5 s over 0-30 and 50-80 (a 20 s gap), speed 70 every second throughout
        val r = summarize(build {
            for (t in 0..80) {
                at(t.toDouble(), "speed", 70.0)
                if ((t <= 30 || t >= 50) && t % 5 == 0) dec(t.toDouble(), "wheel_speed_avg", 72.0)
            }
        })
        val wheels = 72.0 * 60 / 3600
        val fill = 70.0 * 20 / 3600
        assertEquals(wheels + fill, r.numbers["wheel_distance_km"]!!, 1e-9)
        assertEquals(wheels / (wheels + fill) * 100, r.numbers["wheel_distance_coverage_pct"]!!, 1e-9)
    }

    @Test fun wheelsStopEarlyFillStaysExactAndPendingBounded() {
        // Pending fill is only queued within 10 s of the last wheel sample, so it cannot grow over the 1 h of speed samples.
        val r = summarize(build {
            for (t in 0..3600) {
                at(t.toDouble(), "speed", 70.0)
                if (t <= 60 && t % 5 == 0) dec(t.toDouble(), "wheel_speed_avg", 72.0)
            }
        }, endSec = 3600.0)
        val wheels = 72.0 * 60 / 3600
        val fill = 70.0 * 3540 / 3600
        assertEquals(wheels + fill, r.numbers["wheel_distance_km"]!!, 1e-9)
        assertEquals(wheels / (wheels + fill) * 100, r.numbers["wheel_distance_coverage_pct"]!!, 1e-9)
    }
}
