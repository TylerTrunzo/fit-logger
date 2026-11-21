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
        val sampler = GpsSampler(source) { calls++ }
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
        val sampler = GpsSampler(source) { got += it }
        sampler.start()
        cb!!(GpsFix(5_000L, 1.0, 2.0, null, 1f, null, null))
        assertEquals(1, got.size)
        assertEquals(5_000L, got[0][0].tMs)
        sampler.stop()
    }
}
