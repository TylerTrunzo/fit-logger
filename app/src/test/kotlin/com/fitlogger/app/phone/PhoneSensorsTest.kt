package com.fitlogger.app.phone

import com.fitlogger.obd.record.Sample
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.sqrt

class PhoneSensorsTest {
    private fun List<Sample>.v(key: String) = single { it.key == key }.value!!

    @Test fun accelMeanPerSecondStampedAtSecondStart() {
        val b = PhoneSensorBinner()
        assertTrue(b.add(PhoneSensorKind.ACCEL, 10_100, 1f, 2f, 9f).isEmpty())
        assertTrue(b.add(PhoneSensorKind.ACCEL, 10_600, 3f, 4f, 10f).isEmpty())
        val out = b.add(PhoneSensorKind.ACCEL, 11_000, 100f, 100f, 100f)
        assertEquals(listOf("phone_accel_x", "phone_accel_y", "phone_accel_z"), out.map { it.key })
        assertTrue(out.all { it.tMs == 10_000L && it.source == "PHONE" && it.raw == null })
        assertEquals(2.0, out.v("phone_accel_x"), 1e-9)
        assertEquals(3.0, out.v("phone_accel_y"), 1e-9)
        assertEquals(9.5, out.v("phone_accel_z"), 1e-9)
    }

    @Test fun secondBoundaryIsUtcSecond() {
        val b = PhoneSensorBinner()
        b.add(PhoneSensorKind.PRESSURE, 10_999, 1000f)
        // 11_000 belongs to the next second: it closes 10 s and opens 11 s.
        val out = b.add(PhoneSensorKind.PRESSURE, 11_000, 1010f)
        assertEquals(1, out.size)
        assertEquals(10_000L, out[0].tMs)
        assertEquals(100.0, out[0].value!!, 1e-9)
        val next = b.add(PhoneSensorKind.PRESSURE, 12_000, 0f)
        assertEquals(11_000L, next.single().tMs)
        assertEquals(101.0, next.single().value!!, 1e-9)
    }

    @Test fun pressureHpaToKpaMean() {
        val b = PhoneSensorBinner()
        b.add(PhoneSensorKind.PRESSURE, 0, 1012f)
        b.add(PhoneSensorKind.PRESSURE, 500, 1014f)
        assertEquals(101.3, b.add(PhoneSensorKind.PRESSURE, 1_000, 0f).v("phone_pressure"), 1e-4)
    }

    @Test fun gyroRadPerSecondToDegPerSecond() {
        val b = PhoneSensorBinner()
        b.add(PhoneSensorKind.GYRO, 0, Math.PI.toFloat(), 0f, -1f)
        b.add(PhoneSensorKind.GYRO, 100, Math.PI.toFloat(), 1f, -1f)
        val out = b.add(PhoneSensorKind.GYRO, 1_000, 0f, 0f, 0f)
        assertEquals(180.0, out.v("phone_gyro_x"), 1e-4)
        assertEquals(0.5 * 180.0 / Math.PI, out.v("phone_gyro_y"), 1e-4)
        assertEquals(-180.0 / Math.PI, out.v("phone_gyro_z"), 1e-4)
    }

    @Test fun linearAccelIsMaxMagnitude() {
        val b = PhoneSensorBinner()
        b.add(PhoneSensorKind.LIN_ACCEL, 0, 3f, 4f, 0f) // 5
        b.add(PhoneSensorKind.LIN_ACCEL, 200, -1f, -2f, -2f) // 3
        b.add(PhoneSensorKind.LIN_ACCEL, 400, 0f, 0f, 1f)
        val out = b.add(PhoneSensorKind.LIN_ACCEL, 1_000, 10f, 10f, 10f)
        assertEquals(listOf("phone_lin_accel_max"), out.map { it.key })
        assertEquals(5.0, out.single().value!!, 1e-6)
        assertEquals(0L, out.single().tMs)
        assertEquals(sqrt(300.0), b.add(PhoneSensorKind.LIN_ACCEL, 2_000, 0f, 0f, 0f).single().value!!, 1e-4)
    }

    @Test fun sensorsAreBinnedSeparately() {
        val b = PhoneSensorBinner()
        b.add(PhoneSensorKind.ACCEL, 0, 1f, 1f, 1f)
        b.add(PhoneSensorKind.GYRO, 100, 0f, 0f, 0f)
        // A gyro event in the next second closes only the gyro second; accel is still open (grace of one second).
        val out = b.add(PhoneSensorKind.GYRO, 1_100, 0f, 0f, 0f)
        assertEquals(listOf("phone_gyro_x", "phone_gyro_y", "phone_gyro_z"), out.map { it.key })
        val later = b.add(PhoneSensorKind.ACCEL, 1_200, 3f, 3f, 3f)
        assertEquals(1.0, later.v("phone_accel_x"), 1e-9)
    }

    @Test fun quietSensorClosedTwoSecondsLaterByAnother() {
        val b = PhoneSensorBinner()
        b.add(PhoneSensorKind.PRESSURE, 0, 1000f)
        assertTrue(b.add(PhoneSensorKind.ACCEL, 1_500, 0f, 0f, 0f).none { it.key == "phone_pressure" })
        val out = b.add(PhoneSensorKind.ACCEL, 2_000, 0f, 0f, 0f)
        assertEquals(100.0, out.v("phone_pressure"), 1e-9)
        assertEquals(0L, out.single { it.key == "phone_pressure" }.tMs)
    }

    @Test fun missingSensorsProduceNothing() {
        val b = PhoneSensorBinner()
        b.add(PhoneSensorKind.ACCEL, 0, 0f, 0f, 9.8f)
        val out = b.add(PhoneSensorKind.ACCEL, 5_000, 0f, 0f, 9.8f)
        assertTrue(out.all { it.key.startsWith("phone_accel_") })
        assertEquals(3, out.size)
    }

    @Test fun lateAndNonFiniteEventsIgnored() {
        val b = PhoneSensorBinner()
        b.add(PhoneSensorKind.PRESSURE, 5_000, 1000f)
        b.add(PhoneSensorKind.PRESSURE, 4_900, 2000f) // older than the open second
        b.add(PhoneSensorKind.PRESSURE, 5_100, Float.NaN)
        assertEquals(100.0, b.add(PhoneSensorKind.PRESSURE, 6_000, 0f).v("phone_pressure"), 1e-9)
    }

    @Test fun batteryConversions() {
        val s = batteryToSamples(7_000, PhoneBatteryReading(level = 40, scale = 50, tempTenthsC = 312, plugged = 2, thermalStatus = 1))
        assertTrue(s.all { it.tMs == 7_000L && it.source == "PHONE" })
        assertEquals(80.0, s.v("phone_battery_pct"), 1e-9)
        assertEquals(31.2, s.v("phone_battery_temp"), 1e-9)
        assertEquals(1.0, s.v("phone_charging"), 0.0)
        assertEquals(1.0, s.v("phone_thermal"), 0.0)
        assertEquals(0.0, batteryToSamples(0, PhoneBatteryReading(1, 100, null, 0, null)).v("phone_charging"), 0.0)
    }

    @Test fun batteryMissingValuesLeftOut() {
        assertTrue(batteryToSamples(0, PhoneBatteryReading(null, null, null, null, null)).isEmpty())
        assertTrue(batteryToSamples(0, PhoneBatteryReading(-1, 100, null, -1, 9)).isEmpty())
        assertTrue(batteryToSamples(0, PhoneBatteryReading(50, 0, null, null, null)).isEmpty())
        assertEquals(listOf("phone_battery_temp"), batteryToSamples(0, PhoneBatteryReading(null, null, -50, null, null)).map { it.key })
    }

    private class FakeSource : PhoneSensorSource {
        var onEvent: ((PhoneSensorEvent) -> Unit)? = null
        var onBattery: ((PhoneBatteryReading) -> Unit)? = null
        var starts = 0
        var stops = 0
        override fun start(onEvent: (PhoneSensorEvent) -> Unit, onBattery: (PhoneBatteryReading) -> Unit, onError: (Throwable) -> Unit) {
            starts++
            this.onEvent = onEvent
            this.onBattery = onBattery
        }
        override fun stop() { stops++ }
    }

    @Test fun eventsStampedOnTripWallClock() {
        val src = FakeSource()
        val got = mutableListOf<Sample>()
        // Wall clock says 1_000_000 ms now; monotonic now is 20 s.
        val p = PhoneSensors(src, { 1_000_000L }, { 20_000_000_000L }, { got += it }, {})
        p.start()
        p.start()
        assertEquals(1, src.starts)
        src.onEvent!!(PhoneSensorEvent(PhoneSensorKind.PRESSURE, 17_500_000_000L, 1000f)) // 2.5 s old → 997_500
        src.onEvent!!(PhoneSensorEvent(PhoneSensorKind.PRESSURE, 18_500_000_000L, 1000f)) // → 998_500
        assertEquals(listOf(997_000L), got.map { it.tMs })
        src.onBattery!!(PhoneBatteryReading(50, 100, 250, 0, 0))
        assertTrue(got.filter { it.key.startsWith("phone_battery") }.all { it.tMs == 1_000_000L })
        p.stop()
        p.stop()
        assertEquals(1, src.stops)
    }

    @Test fun sinkErrorsAreReportedNotThrown() {
        val src = FakeSource()
        val errors = mutableListOf<Throwable>()
        val p = PhoneSensors(src, { 0L }, { 0L }, { throw IllegalStateException("db") }, { errors += it })
        p.start()
        src.onBattery!!(PhoneBatteryReading(50, 100, 250, 0, 0))
        src.onBattery!!(PhoneBatteryReading(50, 100, 250, 0, 0))
        assertEquals(1, errors.size, "first error of a trip, then at most one an hour")
        p.stop()
        p.start()
        src.onBattery!!(PhoneBatteryReading(50, 100, 250, 0, 0))
        assertEquals(2, errors.size, "a new start logs its first error again")
    }

    @Test fun sourceStartFailureDoesNotThrow() {
        val src = object : PhoneSensorSource {
            override fun start(onEvent: (PhoneSensorEvent) -> Unit, onBattery: (PhoneBatteryReading) -> Unit, onError: (Throwable) -> Unit) =
                throw SecurityException("no")
            override fun stop() = throw IllegalStateException("no")
        }
        val errors = mutableListOf<Throwable>()
        val p = PhoneSensors(src, { 0L }, { 0L }, {}, { errors += it })
        p.start()
        p.stop()
        assertEquals(1, errors.size)
    }

    @Test fun restartDropsOpenSecond() {
        val src = FakeSource()
        val got = mutableListOf<Sample>()
        val p = PhoneSensors(src, { 10_000L }, { 0L }, { got += it }, {})
        p.start()
        src.onEvent!!(PhoneSensorEvent(PhoneSensorKind.PRESSURE, 0L, 1000f))
        p.stop()
        p.start()
        src.onEvent!!(PhoneSensorEvent(PhoneSensorKind.PRESSURE, 0L, 1000f))
        assertTrue(got.isEmpty())
    }

    @Test fun lateEventForClosedSecondIsNotWrittenTwice() {
        val b = PhoneSensorBinner()
        b.add(PhoneSensorKind.PRESSURE, 0, 1000f)
        // Another sensor two seconds later closes the pressure second 0.
        assertEquals(1, b.add(PhoneSensorKind.ACCEL, 2_000, 0f, 0f, 0f).count { it.key == "phone_pressure" })
        // A late pressure event for second 0 must not re-open it.
        assertTrue(b.add(PhoneSensorKind.PRESSURE, 500, 1020f).isEmpty())
        val out = b.add(PhoneSensorKind.ACCEL, 5_000, 0f, 0f, 0f) + b.add(PhoneSensorKind.PRESSURE, 6_000, 0f)
        assertTrue(out.none { it.key == "phone_pressure" && it.tMs == 0L }, out.toString())
    }

    @Test fun oldCallbacksDoNothingAfterStop() {
        val src = FakeSource()
        val got = mutableListOf<Sample>()
        val p = PhoneSensors(src, { 10_000L }, { 0L }, { got += it }, {})
        p.start()
        val oldEvent = src.onEvent!!
        val oldBattery = src.onBattery!!
        oldEvent(PhoneSensorEvent(PhoneSensorKind.PRESSURE, 0L, 1000f))
        p.stop()
        oldEvent(PhoneSensorEvent(PhoneSensorKind.PRESSURE, 5_000_000_000L, 1000f)) // would close second 10 if alive
        oldBattery(PhoneBatteryReading(50, 100, 250, 0, 0))
        assertTrue(got.isEmpty())
        p.start()
        oldBattery(PhoneBatteryReading(50, 100, 250, 0, 0))
        assertTrue(got.isEmpty(), "a callback of an earlier start stays dead after a restart")
        src.onBattery!!(PhoneBatteryReading(50, 100, 250, 0, 0))
        assertTrue(got.isNotEmpty())
    }
}
