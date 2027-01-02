package com.fitlogger.obd.warn

import com.fitlogger.obd.pids.DtcMeanings
import com.fitlogger.obd.record.OncePerTripRecord
import com.fitlogger.obd.record.TripSummary
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue

class WarningRulesTest {
    private fun summary(vararg n: Pair<String, Double?>) = TripSummary(LinkedHashMap(n.toMap()), LinkedHashMap())

    private fun dtc(kind: String, code: String) = OncePerTripRecord(0, kind, code, "")

    private fun mode06(mid: Int, tid0b: Int, header: String = ""): OncePerTripRecord {
        val hex = "46%02X%02X00%04X000000FF".format(mid, 0x0B, tid0b)
        return OncePerTripRecord(0, "mode06", header + "%02X".format(mid), hex)
    }

    private fun misfire(c1: Int, c2: Int, c3: Int, c4: Int) =
        listOf(mode06(0xA2, c1), mode06(0xA3, c2), mode06(0xA4, c3), mode06(0xA5, c4))

    private fun coolantTrip(maxC: Double, warmS: Double = 700.0) =
        PastTrip(summary("coolant_max_c" to maxC, "warm_s" to warmS), emptyList())

    private fun eval(s: TripSummary, once: List<OncePerTripRecord> = emptyList(), h: List<PastTrip> = emptyList()) =
        WarningRules.evaluate(1000L, s, once, h)

    private fun rules(w: List<Warning>) = w.map { it.rule }

    @Test fun ltftBeyondLimit() {
        val w = eval(summary("warm_ltft_avg" to 10.5, "warm_s" to 200.0))
        assertEquals(listOf("ltft"), rules(w))
        assertEquals(10.5, w[0].value)
        assertEquals(10.0, w[0].threshold)
        assertTrue(!w[0].live)
        assertTrue(w[0].detail.contains("+10.5"), w[0].detail)
        assertTrue(eval(summary("warm_ltft_avg" to 10.5, "warm_s" to 60.0)).isEmpty())
    }

    @Test fun ltftNegative() {
        val w = eval(summary("warm_ltft_avg" to -11.2, "warm_s" to 200.0))
        assertEquals(listOf("ltft"), rules(w))
        assertTrue(w[0].detail.contains("-11.2"), w[0].detail)
        assertTrue(eval(summary("warm_ltft_avg" to -10.0, "warm_s" to 200.0)).isEmpty())
    }

    @Test fun chargingNeverAbove13_5() {
        val w = eval(summary("running_module_voltage_max" to 13.3, "running_s" to 600.0))
        assertEquals(listOf("charging"), rules(w))
        assertEquals(13.3, w[0].value)
        assertEquals(13.5, w[0].threshold)
    }

    @Test fun hondaAlternatorSwingNoWarning() {
        assertTrue(eval(summary("running_module_voltage_max" to 14.4, "running_s" to 600.0)).isEmpty())
    }

    @Test fun chargingShortTripNone() {
        assertTrue(eval(summary("running_module_voltage_max" to 12.9, "running_s" to 200.0)).isEmpty())
    }

    @Test fun coolantFixedBeforeTenTrips() {
        val h = List(9) { coolantTrip(100.0) }
        val w = eval(summary("coolant_max_c" to 109.0), h = h)
        assertEquals(listOf("coolant"), rules(w))
        assertEquals(108.0, w[0].threshold)
        assertTrue(eval(summary("coolant_max_c" to 108.0), h = h).isEmpty())
    }

    @Test fun coolantNonWarmTripsDoNotCount() {
        val h = List(9) { coolantTrip(100.0) } + List(5) { coolantTrip(90.0, warmS = 100.0) }
        assertEquals(108.0, eval(summary("coolant_max_c" to 109.0), h = h)[0].threshold)
    }

    @Test fun coolantLearnedAfterTenTrips() {
        val h = List(10) { coolantTrip(100.0) }
        assertTrue(eval(summary("coolant_max_c" to 107.0), h = h).isEmpty())
        assertTrue(eval(summary("coolant_max_c" to 108.0), h = h).isEmpty())
        val w = eval(summary("coolant_max_c" to 109.0), h = h)
        assertEquals(listOf("coolant"), rules(w))
        assertEquals(108.0, w[0].threshold)
        assertTrue(w[0].detail.contains("normal 100 °C (+8 °C)"), w[0].detail)
    }

    @Test fun coolantLearnedUsesMedianOfMostRecent30() {
        // newest first: 30 trips at 95, then older 10 at 110 that must be ignored
        val h = List(30) { coolantTrip(95.0) } + List(10) { coolantTrip(110.0) }
        val w = eval(summary("coolant_max_c" to 104.0), h = h)
        assertEquals(listOf("coolant"), rules(w))
        assertEquals(103.0, w[0].threshold)
    }

    @Test fun newStoredCode() {
        val prev = PastTrip(summary(), listOf(dtc("dtc_stored", "none")))
        val w = eval(summary(), listOf(dtc("dtc_stored", "P0420")), listOf(prev))
        assertEquals(listOf("dtc"), rules(w))
        assertEquals("New trouble code: " + DtcMeanings.label("P0420"), w[0].detail)
    }

    @Test fun newCodeFromAnotherModuleKeepsItsPrefixAndMeaning() {
        val prev = PastTrip(summary(), listOf(dtc("dtc_stored", "none")))
        val w = eval(summary(), listOf(dtc("dtc_stored", "18DAF11D:P0420"), dtc("dtc_stored", "P1456")), listOf(prev))
        assertEquals(
            "New trouble code: 18DAF11D:${DtcMeanings.label("P0420")}; P1456: no built-in meaning (maker-specific code)",
            w[0].detail,
        )
    }

    @Test fun samePendingCodeNotNew() {
        val prev = PastTrip(summary(), listOf(dtc("dtc_pending", "P0171")))
        assertTrue(eval(summary(), listOf(dtc("dtc_pending", "P0171")), listOf(prev)).isEmpty())
    }

    @Test fun dtcNoneAndRawIgnored() {
        val prev = PastTrip(summary(), listOf(dtc("dtc_stored", "none")))
        val once = listOf(dtc("dtc_stored", "none"), dtc("dtc_pending", "raw:end"))
        assertTrue(eval(summary(), once, listOf(prev)).isEmpty())
    }

    @Test fun dtcWithoutPreviousReadsNoWarning() {
        assertTrue(eval(summary(), listOf(dtc("dtc_stored", "P0420"))).isEmpty())
        val prevNoReads = PastTrip(summary(), emptyList())
        assertTrue(eval(summary(), listOf(dtc("dtc_stored", "P0420")), listOf(prevNoReads)).isEmpty())
    }

    @Test fun misfireRisingOneCylinder() {
        val h = listOf(PastTrip(summary(), misfire(0, 3, 1, 0)), PastTrip(summary(), misfire(1, 1, 0, 0)))
        val w = eval(summary(), misfire(1, 6, 0, 1), h)
        assertEquals(listOf("misfire"), rules(w))
        assertTrue(w[0].detail.contains("cylinder 2"), w[0].detail)
        assertEquals(6.0, w[0].value)
    }

    @Test fun misfireWithEcuHeaderPrefix() {
        val cur = listOf(mode06(0xA2, 1, "7E0:"), mode06(0xA3, 6, "7E0:"), mode06(0xA4, 0, "7E0:"), mode06(0xA5, 1, "7E0:"))
        val h = listOf(PastTrip(summary(), misfire(0, 3, 1, 0)), PastTrip(summary(), misfire(1, 1, 0, 0)))
        assertEquals(listOf("misfire"), rules(eval(summary(), cur, h)))
    }

    @Test fun misfireRisingButNotAboveOthers() {
        val h = listOf(PastTrip(summary(), misfire(2, 3, 1, 0)), PastTrip(summary(), misfire(1, 1, 0, 0)))
        assertTrue(eval(summary(), misfire(5, 6, 0, 1), h).isEmpty())
    }

    @Test fun misfireNotRisingNone() {
        val h = listOf(PastTrip(summary(), misfire(0, 6, 0, 0)), PastTrip(summary(), misfire(0, 1, 0, 0)))
        assertTrue(eval(summary(), misfire(0, 6, 0, 0), h).isEmpty())
    }

    @Test fun misfireNeedsThreeTrips() {
        val h = listOf(PastTrip(summary(), misfire(0, 3, 0, 0)))
        assertTrue(eval(summary(), misfire(0, 6, 0, 0), h).isEmpty())
    }

    @Test fun missingInputsNoWarnings() {
        assertTrue(eval(summary()).isEmpty())
        assertTrue(WarningRules.evaluate(0, TripSummary(LinkedHashMap(), LinkedHashMap()), emptyList(), emptyList()).isEmpty())
        assertNull(eval(summary("warm_ltft_avg" to null, "warm_s" to 500.0)).firstOrNull())
    }
}
