package com.fitlogger.app.gps

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GpsSamplerTest {
    @Test
    fun convertsSpeedToKmh() {
        val s = locationToSamples(1_000L, 44.8, 20.4, 120.0, 10f, 90f, 5f)
        assertEquals(36.0, s.first { it.key == "gps_speed_kmh" }.value!!, 1e-6)
        assertEquals(6, s.size)
        assertTrue(s.all { it.source == "GPS" && it.tMs == 1_000L && it.raw == null })
        assertEquals(44.8, s.first { it.key == "gps_lat" }.value!!, 0.0)
        assertEquals(20.4, s.first { it.key == "gps_lon" }.value!!, 0.0)
        assertEquals(120.0, s.first { it.key == "gps_alt_m" }.value!!, 0.0)
        assertEquals(90.0, s.first { it.key == "gps_bearing_deg" }.value!!, 0.0)
        assertEquals(5.0, s.first { it.key == "gps_accuracy_m" }.value!!, 0.0)
    }

    @Test
    fun omitsMissingFields() {
        val s = locationToSamples(2_000L, 1.0, 2.0, null, null, null, null)
        assertEquals(listOf("gps_lat", "gps_lon"), s.map { it.key })
        assertNull(s.firstOrNull { it.key == "gps_speed_kmh" })
    }

    @Test
    fun noFixNoSamples() {
        val source = object : LocationSource {
            var started = false
            override fun start(listener: (GpsFix) -> Unit) { started = true }
            override fun stop() { started = false }
        }
        var calls = 0
        val sampler = GpsSampler(source, { 0L }, { 0L }) { calls++ }
        sampler.start()
        sampler.start()
        assertTrue(source.started)
        sampler.stop()
        assertEquals(0, calls)
    }

    @Test
    fun fixIsConvertedAndDelivered() {
        var cb: ((GpsFix) -> Unit)? = null
        val source = object : LocationSource {
            override fun start(listener: (GpsFix) -> Unit) { cb = listener }
            override fun stop() { cb = null }
        }
        val got = mutableListOf<List<com.fitlogger.obd.record.Sample>>()
        // Wall clock of the trip says 1_000_000 ms now; the fix is 1.5 s old by the monotonic clock.
        val sampler = GpsSampler(source, { 1_000_000L }, { 20_000_000_000L }) { got += it }
        sampler.start()
        cb!!(GpsFix(5_000L, 1.0, 2.0, null, 1f, null, null, elapsedRealtimeNanos = 18_500_000_000L))
        assertEquals(1, got.size)
        assertEquals(998_500L, got[0][0].tMs, "stamped on the trip's wall clock, not Location.time")
        sampler.stop()
    }

    @Test
    fun fixTimeComesFromTheMonotonicAge() {
        // A phone clock set 1 h wrong does not matter: only the fix's age on elapsedRealtime is used.
        assertEquals(10_000L, fixWallMs(wallNowMs = 12_000L, nowElapsedNanos = 5_000_000_000L, fixElapsedNanos = 3_000_000_000L))
        assertEquals(12_000L, fixWallMs(wallNowMs = 12_000L, nowElapsedNanos = 5_000_000_000L, fixElapsedNanos = 5_000_000_000L))
        assertEquals(11_999L, fixWallMs(wallNowMs = 12_000L, nowElapsedNanos = 5_000_999_999L, fixElapsedNanos = 5_000_000_000L))
    }
}
