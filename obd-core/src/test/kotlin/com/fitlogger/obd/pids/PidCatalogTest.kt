package com.fitlogger.obd.pids

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private fun hex(s: String): ByteArray =
    ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

class PidCatalogTest {
    @Test fun rpmFromRealReply() = assertEquals(listOf(801.0), PidCatalog.get(0x0C)!!.decode!!(hex("0C84")))
    @Test fun coolantBothSensors() = assertEquals(listOf(90.0, 86.0), PidCatalog.get(0x67)!!.decode!!(hex("03827E")))
    @Test fun unsupportedSensorIsNull() = assertEquals(listOf(2.03125, null), PidCatalog.get(0x66)!!.decode!!(hex("0100410000")))
    @Test fun moduleVoltage() = assertEquals(listOf(14.375), PidCatalog.get(0x42)!!.decode!!(hex("3827")))
    @Test fun negativeEvapPressure() = assertEquals(listOf(-1.0), PidCatalog.get(0x32)!!.decode!!(hex("FFFC")))
    @Test fun o2SecondByteFFIsNull() = assertEquals(listOf(0.5, null), PidCatalog.get(0x15)!!.decode!!(hex("64FF")))
    @Test fun rawOnlyPids() {
        assertNull(PidCatalog.get(0x41)!!.decode)
        assertNull(PidCatalog.get(0x9F)!!.decode)
    }
    @Test fun unknownPidIsMediumTier() = assertEquals(Tier.MEDIUM, PidCatalog.tierOf(0xA6))
    @Test fun coolantIsMediumTier() = assertEquals(Tier.MEDIUM, PidCatalog.tierOf(0x67))

    @Test fun milAndDtcCount() = assertEquals(listOf(1.0, 3.0), PidCatalog.get(0x01)!!.decode!!(hex("83000000")))
    @Test fun trimAtZeroPercent() = assertEquals(listOf(0.0), PidCatalog.get(0x06)!!.decode!!(hex("80")))
    @Test fun lambdaAndVoltage() =
        assertEquals(listOf(1.0, 4.0), PidCatalog.get(0x24)!!.decode!!(hex("80008000")))
    @Test fun secondaryO2UsesFirstByteOnly() = assertEquals(listOf(0.0), PidCatalog.get(0x55)!!.decode!!(hex("8040")))
    @Test fun throttleCommandedBitmask() =
        assertEquals(listOf(100.0, null), PidCatalog.get(0x6C)!!.decode!!(hex("01FF0000")))

    @Test fun keysUniqueAndSnakeCase() {
        val keys = PidCatalog.all.flatMap { it.channels }.map { it.key } +
            PidCatalog.nonPidKeys
        assertEquals(keys.size, keys.toSet().size)
        keys.forEach { assertTrue(Regex("^[a-z0-9_]+$").matches(it), it) }
        keys.forEach { assertTrue(PidCatalog.channel(it) != null, it) }
    }

    @Test fun carScannerLabels() {
        assertEquals("Engine RPM", PidCatalog.channel("rpm")!!.label)
        assertEquals("OBD Module Voltage", PidCatalog.channel("adapter_voltage")!!.label)
        assertEquals("Altitude (GPS)", PidCatalog.channel("gps_alt_m")!!.label)
        assertEquals("V", PidCatalog.channel("adapter_voltage")!!.unit)
    }

    @Test fun nonPidKeysIncludeGpsAndPhone() {
        val keys = PidCatalog.nonPidKeys
        assertEquals("adapter_voltage", keys.first())
        assertTrue("gps_accuracy_m" in keys)
        assertTrue(keys.indexOf("gps_accuracy_m") < keys.indexOf("phone_accel_x"))
        assertEquals(
            listOf(
                "phone_accel_x", "phone_accel_y", "phone_accel_z", "phone_gyro_x", "phone_gyro_y", "phone_gyro_z",
                "phone_lin_accel_max", "phone_pressure", "phone_battery_pct", "phone_battery_temp", "phone_charging", "phone_thermal",
            ),
            keys.filter { it.startsWith("phone_") },
        )
    }

    @Test fun phoneChannelUnitsAndLabels() {
        assertEquals("m/s²", PidCatalog.channel("phone_accel_x")!!.unit)
        assertEquals("Phone acceleration X (phone axes, includes gravity)", PidCatalog.channel("phone_accel_x")!!.label)
        assertEquals("deg/s", PidCatalog.channel("phone_gyro_z")!!.unit)
        assertEquals("Phone rotation rate Z (phone axes)", PidCatalog.channel("phone_gyro_z")!!.label)
        assertEquals("Phone peak acceleration without gravity", PidCatalog.channel("phone_lin_accel_max")!!.label)
        assertEquals("kPa", PidCatalog.channel("phone_pressure")!!.unit)
        assertEquals("Phone barometer pressure", PidCatalog.channel("phone_pressure")!!.label)
        assertEquals("%", PidCatalog.channel("phone_battery_pct")!!.unit)
        assertEquals("°C", PidCatalog.channel("phone_battery_temp")!!.unit)
        assertEquals("bool", PidCatalog.channel("phone_charging")!!.unit)
        assertEquals("code", PidCatalog.channel("phone_thermal")!!.unit)
        PidCatalog.nonPidKeys.filter { it.startsWith("phone_") }
            .forEach { assertTrue(PidCatalog.channel(it)!!.label.startsWith("Phone "), it) }
    }

    @Test fun everyPidHasFormula() = PidCatalog.all.forEach { assertTrue(it.formula.isNotBlank(), "pid ${it.pid}") }

    @Test fun decoderChannelCountMatches() = PidCatalog.all.forEach { d ->
        val dec = d.decode ?: return@forEach
        assertEquals(d.channels.size, dec(ByteArray(8)).size, "pid ${d.pid}")
    }
}
