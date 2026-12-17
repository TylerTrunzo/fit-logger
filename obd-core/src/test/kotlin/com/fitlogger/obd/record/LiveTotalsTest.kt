package com.fitlogger.obd.record

import com.fitlogger.obd.honda.HondaDecoder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LiveTotalsTest {
    private fun sample(sec: Double, key: String, v: Double, source: String = "18DAF10E") =
        Sample((sec * 1000).toLong(), source, key, v, null)

    /** 0.5 s samples from 1 s to [toSec]: speed 60 km/h, with fuel channels; wheel speed too when [wheels]. */
    private fun trip(toSec: Double, wheels: Boolean): List<Sample> {
        val out = mutableListOf<Sample>()
        var t = 1.0
        while (t <= toSec) {
            out += sample(t, "speed", 60.0)
            out += sample(t, "maf_a", 10.0)
            out += sample(t, "commanded_lambda", 1.0)
            out += sample(t, "fuel_system_1_status", 2.0)
            if (wheels) out += sample(t, "wheel_speed_avg", 60.0, HondaDecoder.SOURCE)
            t += 0.5
        }
        return out
    }

    private fun summarize(samples: List<Sample>) =
        TripSummarizer.summarize(0, 100_000_000, samples.asSequence(), emptyList(), emptyList()).numbers

    private fun live(samples: List<Sample>, each: Boolean = false): LiveTotals {
        val l = TripSummarizer.Live(0, true)
        for (s in samples) {
            l.add(s)
            if (each) l.snapshot()
        }
        return l.snapshot()
    }

    private fun assertMatches(samples: List<Sample>, got: LiveTotals) {
        val n = summarize(samples)
        assertEquals(n["trip_distance_km"]!!, got.distanceKm!!, 1e-9)
        assertEquals(n["fuel_used_est_l"]!!, got.fuelUsedL!!, 1e-9)
        assertEquals(n["economy_est_l_per_100km"]!!, got.economyLPer100km!!, 1e-9)
    }

    @Test fun `snapshot after all samples equals summarize`() {
        val withWheels = trip(130.0, wheels = true)
        assertTrue(summarize(withWheels)["trip_distance_km"]!! >= 2.0)
        assertMatches(withWheels, live(withWheels))
        val speedOnly = trip(130.0, wheels = false)
        assertMatches(speedOnly, live(speedOnly))
    }

    @Test fun `snapshots taken after every sample do not change the result`() {
        val s = trip(130.0, wheels = true)
        assertMatches(s, live(s, each = true))
    }

    @Test fun `pending wheel fill is counted but not drained`() {
        val head = trip(100.0, wheels = true)
        // speed samples after the last wheel sample, within the wheel gap
        val tail = (1..6).map { sample(100.0 + it * 0.5, "speed", 60.0) }
        val l = TripSummarizer.Live(0, true)
        head.forEach { l.add(it) }
        val before = l.snapshot().distanceKm!!
        tail.forEach { l.add(it) }
        val mid = l.snapshot().distanceKm!!
        assertTrue(mid > before)
        assertEquals(mid, l.snapshot().distanceKm!!, 1e-12)
        // a later wheel sample still classifies the pending km as summarize does
        val more = (1..20).map { sample(103.0 + it * 0.5, "wheel_speed_avg", 60.0, HondaDecoder.SOURCE) } +
            (1..20).map { sample(103.0 + it * 0.5, "speed", 60.0) }
        val all = (head + tail + more).sortedBy { it.tMs }
        val l2 = TripSummarizer.Live(0, true)
        for (s in all) {
            l2.add(s)
            l2.snapshot()
        }
        assertEquals(summarize(all)["trip_distance_km"]!!, l2.snapshot().distanceKm!!, 1e-9)
    }

    @Test fun `economy is null below half a kilometre`() {
        val s = trip(21.0, wheels = false) // ~0.33 km
        val got = live(s)
        assertTrue(got.distanceKm!! < 0.5)
        assertNull(got.economyLPer100km)
    }

    @Test fun `keeper keeps totals for the same trip start`() {
        val k = LiveTotalsKeeper()
        val a = k.forTrip(1000, false)
        assertTrue(a.complete)
        assertSame(a, k.forTrip(1000, true))
        val b = k.forTrip(2000, true)
        assertNotSame(a, b)
        assertEquals(false, b.complete)
        assertNotSame(b, k.forTrip(1000, false))
        assertNotNull(b.snapshot())
    }

    @Test fun `discard drops only the given instance`() {
        val k = LiveTotalsKeeper()
        val a = k.forTrip(1000, false)
        k.discard(TripSummarizer.Live(1000, true)) // a different instance: ignored
        assertSame(a, k.forTrip(1000, true))
        k.discard(a)
        val b = k.forTrip(1000, true)
        assertNotSame(a, b)
        assertEquals(false, b.complete)
    }
}
