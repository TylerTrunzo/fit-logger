package com.fitlogger.obd.honda

import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.Sample
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HondaDecoderTest {
    private fun bytes(size: Int, vararg set: Pair<Int, Int>): ByteArray {
        val b = ByteArray(size)
        set.forEach { (i, v) -> b[i] = v.toByte() }
        return b
    }

    private fun u16(i: Int, v: Int) = arrayOf(i to (v shr 8), i + 1 to (v and 0xFF))

    private fun cvt(driven: Int, size: Int = 31) =
        bytes(31, *u16(7, 2000), *u16(9, 1990), *u16(11, driven), 26 to 118).copyOf(size)

    private fun decode(module: String, did: Int, data: ByteArray) = HondaDecoder.decode(module, did, data).toMap()

    @Test
    fun odometerFromClusterPayload() {
        val data = byteArrayOf(0xEC.toByte(), 0, 0, 0, 0, 0, 0x02, 0x1E, 0xE7.toByte(), 0)
        assertEquals(mapOf("odometer_car" to 138983.0), decode("60", 0x7022, data))
    }

    @Test
    fun cvtFrom2301() {
        val r = decode("0E", 0x2301, cvt(4000))
        assertEquals(78.0, r["cvt_fluid_temp"])
        assertEquals(1990.0, r["cvt_drive_pulley_rpm"])
        assertEquals(4000.0, r["cvt_driven_pulley_rpm"])
        assertEquals(0.4975, r["cvt_ratio"]!!, 1e-9)
        assertEquals(10.0, r["tc_slip_rpm"])
    }

    @Test
    fun ratioOmittedBelow300DrivenRpm() {
        val low = decode("0E", 0x2301, cvt(299))
        assertTrue("cvt_ratio" !in low)
        assertTrue("tc_slip_rpm" in low)
        val zero = decode("0E", 0x2301, cvt(0))
        assertTrue("cvt_ratio" !in zero)
        assertTrue("tc_slip_rpm" !in zero)
        assertTrue("cvt_ratio" in decode("0E", 0x2301, cvt(300)))
    }

    @Test
    fun wheelsAndSelectorFrom4004() {
        val r = decode("28", 0x4004, bytes(47, 8 to 50, 9 to 51, 10 to 49, 11 to 50, 46 to 3))
        assertEquals(80.0, r["wheel_speed_1"]!!, 1e-9)
        assertEquals(81.6, r["wheel_speed_2"]!!, 1e-9)
        assertEquals(78.4, r["wheel_speed_3"]!!, 1e-9)
        assertEquals(80.0, r["wheel_speed_4"]!!, 1e-9)
        assertEquals(80.0, r["wheel_speed_avg"]!!, 1e-9)
        assertEquals(3.0, r["selector"])
        val bad = decode("28", 0x4004, bytes(47, 46 to 7))
        assertTrue("selector" !in bad)
    }

    @Test
    fun inputShaftAndConverterRatioFrom2322() {
        val r = decode("0E", 0x2322, bytes(40, *u16(13, 687), 26 to 96))
        assertEquals(687.0, r["cvt_input_shaft_rpm"])
        assertEquals(96.0, r["tc_speed_ratio_pct"])
    }

    @Test
    fun shortPayloadGivesOnlyFieldsItHas() {
        // 13 bytes is the shortest 2301 payload that still holds b11-12 (the driven pulley).
        val r = decode("0E", 0x2301, cvt(4000, size = 13))
        assertEquals(setOf("cvt_drive_pulley_rpm", "cvt_driven_pulley_rpm", "cvt_ratio", "tc_slip_rpm"), r.keys)
        val w = decode("28", 0x4004, bytes(20, 8 to 50, 9 to 50, 10 to 50, 11 to 50))
        assertTrue("wheel_speed_1" in w)
        assertTrue("selector" !in w)
        assertEquals(emptyList<Pair<String, Double>>(), HondaDecoder.decode("0E", 0x2301, ByteArray(0)))
        assertEquals(emptyList<Pair<String, Double>>(), HondaDecoder.decode("60", 0x7022, ByteArray(8)))
    }

    @Test
    fun sampleDecodeMapsSourceAndKey() {
        val out = HondaDecoder.decode(Sample(5, "18DAF160", "did_7022", null, "EC0000000000021EE700"))
        assertEquals(listOf(Sample(5, "decoded", "odometer_car", 138983.0, null)), out)
        assertTrue(HondaDecoder.decode(Sample(5, "18DAF160", "did_7022", null, "EC0")).isEmpty())
        assertTrue(HondaDecoder.decode(Sample(5, "18DAF160", "did_7022", null, "ZZ")).isEmpty())
        assertTrue(HondaDecoder.decode(Sample(5, "18DAF199", "did_7022", null, "EC00")).isEmpty())
        assertTrue(HondaDecoder.decode(Sample(5, "pid", "rpm", 800.0, null)).isEmpty())
    }

    @Test
    fun withDecodedInsertsAfterRaw() {
        val pid = Sample(1, "pid", "rpm", 800.0, null)
        val hex = "00".repeat(8) + "32323232" // b8..b11 = 0x32 = 50
        val raw = Sample(2, "18DAF128", "did_4004", null, hex.padEnd(94, '0'))
        val out = withDecoded(sequenceOf(pid, raw, pid)).toList()
        assertEquals(pid, out.first())
        assertEquals(raw, out[1])
        assertEquals(listOf("decoded", "decoded", "decoded", "decoded", "decoded", "decoded"), out.subList(2, 8).map { it.source })
        assertEquals(pid, out.last())
        assertEquals(9, out.size)
    }

    @Test
    fun catalogKnowsDecodedChannels() {
        assertEquals("°C", PidCatalog.channel("cvt_fluid_temp")?.unit)
        assertEquals("CVT fluid temperature", PidCatalog.channel("cvt_fluid_temp")!!.label)
        assertNotNull(PidCatalog.channel("rpm"))
        assertEquals("rpm", PidCatalog.channel("rpm")?.unit)
        assertEquals(null, PidCatalog.channel("nope"))
    }

    @Test
    fun fuelRangeAndOutsideTemperatureFromTheCluster() {
        assertEquals(mapOf("fuel_tank" to 29.0), decode("60", 0x7029, bytes(54, *u16(12, 2900))))
        // The cluster counts the range in miles; stored in km.
        assertEquals(416.82, decode("60", 0x702A, bytes(54, *u16(12, 259)))["range_car"]!!, 0.01)
        // 12 bits: the low half of byte 16 and byte 17, signed.
        // The cluster reports deg F; stored in deg C.
        assertEquals(15.0, decode("60", 0x7028, bytes(54, 16 to 0xA0, 17 to 59))["outside_temp_cluster"]!!, 1e-9)
        assertEquals(-23.33, decode("60", 0x7028, bytes(54, 16 to 0x0F, 17 to 0xF6))["outside_temp_cluster"]!!, 0.01)
        assertEquals("°C", HondaDecoder.channel("outside_temp_cluster")!!.unit)
        assertEquals("km", HondaDecoder.channel("range_car")!!.unit)
        // FFFF is "no value", not 655 L or 65,535 km.
        assertTrue(decode("60", 0x7029, bytes(54, *u16(12, 0xFFFF))).isEmpty())
        assertTrue(decode("60", 0x702A, bytes(54, *u16(12, 0xFFFF))).isEmpty())
        // Too short for the field: nothing, and nothing throws.
        assertTrue(decode("60", 0x7029, bytes(13)).isEmpty())
        assertTrue(decode("60", 0x7028, bytes(17)).isEmpty())
    }

    @Test
    fun engineOdometerAndAirConditioning() {
        assertEquals(138983.0, decode("0E", 0x2660, bytes(54, 43 to 0x02, 44 to 0x1E, 45 to 0xE7))["odometer_engine"])
        assertEquals(1.0, decode("0E", 0x2610, bytes(54, 32 to 0x02))["ac_clutch"])
        assertEquals(0.0, decode("0E", 0x2610, bytes(54, 32 to 0xFD))["ac_clutch"])
        assertEquals(1037.0, decode("0E", 0x2613, bytes(54, *u16(15, 1037)))["ac_pressure"])
    }

    @Test
    fun brakePressureAndAirFuelRatio() {
        assertEquals(0.0, decode("28", 0x4005, bytes(56, *u16(7, 25)))["brake_pressure"])
        assertEquals(4100.0, decode("28", 0x4005, bytes(56, *u16(7, 66)))["brake_pressure"])
        assertEquals(14.7, decode("0E", 0x2611, bytes(54, *u16(8, 32768)))["air_fuel_ratio"]!!, 0.001)
        // FFFF is the engine computer's "no value".
        assertTrue("air_fuel_ratio" !in decode("0E", 0x2611, bytes(54, *u16(8, 0xFFFF))))
    }

    @Test
    fun onlyProvenDecodesAreMarkedConfirmed() {
        val unconfirmed = HondaDecoder.channels.filter { !it.confirmed }.map { it.key }.toSet()
        // Fuel in the tank, the outside temperature and the range were checked against the drives of 2026-12-30.
        assertEquals(setOf("ac_pressure", "brake_pressure", "air_fuel_ratio"), unconfirmed)
        assertTrue(HondaDecoder.channel("odometer_engine")!!.confirmed && HondaDecoder.channel("ac_clutch")!!.confirmed)
    }
}
