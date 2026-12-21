package com.fitlogger.obd.pids

enum class Tier { FAST, MEDIUM, SLOW }

/** One logged value. [key] is snake_case and stable (export column name). */
data class Channel(val key: String, val unit: String, val label: String)

/**
 * A Mode 01 PID. [decode] receives the PID's data bytes (no 41/PID byte) and returns one value
 * per channel, null for an absent sensor or missing bytes. `decode == null` means raw only.
 */
class PidDef(
    val pid: Int,
    val tier: Tier,
    val channels: List<Channel>,
    val formula: String,
    val decode: ((ByteArray) -> List<Double?>)?,
)

object PidCatalog {
    private fun ByteArray.u8(i: Int): Int? = if (i < size) this[i].toInt() and 0xFF else null
    private fun ByteArray.u16(i: Int): Int? {
        val a = u8(i) ?: return null
        val b = u8(i + 1) ?: return null
        return a * 256 + b
    }

    private fun ch(key: String, unit: String, label: String) = Channel(key, unit, label)

    private fun one(f: (ByteArray) -> Double?): (ByteArray) -> List<Double?> = { listOf(f(it)) }

    private fun a(f: (Int) -> Double): (ByteArray) -> List<Double?> = one { b -> b.u8(0)?.let(f) }
    private fun ab(f: (Int) -> Double): (ByteArray) -> List<Double?> = one { b -> b.u16(0)?.let(f) }

    private fun trim(v: Int) = (v - 128) * 100.0 / 128
    private fun pct(v: Int) = v * 100.0 / 255

    /** Two values gated by bits 0 and 1 of byte A: value 1 from [i0], value 2 from [i1]. */
    private fun gated(wide: Boolean, i0: Int, i1: Int, f: (Int) -> Double): (ByteArray) -> List<Double?> = { b ->
        val flags = b.u8(0)
        fun at(bit: Int, i: Int): Double? {
            if (flags == null || flags and (1 shl bit) == 0) return null
            return (if (wide) b.u16(i) else b.u8(i))?.let(f)
        }
        listOf(at(0, i0), at(1, i1))
    }

    private fun def(
        pid: Int, tier: Tier, formula: String, vararg channels: Channel,
        decode: ((ByteArray) -> List<Double?>)?,
    ) = PidDef(pid, tier, channels.toList(), formula, decode)

    private val rpm = ch("rpm", "rpm", "Engine RPM")

    val all: List<PidDef> = listOf(
        def(0x01, Tier.SLOW, "A bit7; A and 0x7F", ch("mil_on", "bool", "MIL on"), ch("dtc_count", "count", "DTC count")) { b ->
            val x = b.u8(0)
            listOf(x?.let { if (it and 0x80 != 0) 1.0 else 0.0 }, x?.let { (it and 0x7F).toDouble() })
        },
        def(0x03, Tier.MEDIUM, "A; B", ch("fuel_system_1_status", "code", "Fuel system 1 status"),
            ch("fuel_system_2_status", "code", "Fuel system 2 status")) { b ->
            listOf(b.u8(0)?.toDouble(), b.u8(1)?.toDouble())
        },
        def(0x04, Tier.FAST, "A·100/255", ch("engine_load", "%", "Calculated engine load value"), decode = a(::pct)),
        def(0x06, Tier.MEDIUM, "(A−128)·100/128", ch("stft_b1", "%", "Short term fuel % trim - Bank 1"), decode = a(::trim)),
        def(0x07, Tier.MEDIUM, "(A−128)·100/128", ch("ltft_b1", "%", "Long term fuel % trim - Bank 1"), decode = a(::trim)),
        def(0x0B, Tier.FAST, "A", ch("map", "kPa", "Intake manifold absolute pressure"), decode = a { it.toDouble() }),
        def(0x0C, Tier.FAST, "(256A+B)/4", rpm, decode = ab { it / 4.0 }),
        def(0x0D, Tier.FAST, "A", ch("speed", "km/h", "Vehicle speed"), decode = a { it.toDouble() }),
        def(0x0E, Tier.FAST, "A/2 − 64", ch("timing_advance", "deg", "Timing advance"), decode = a { it / 2.0 - 64 }),
        def(0x11, Tier.FAST, "A·100/255", ch("throttle", "%", "Throttle position"), decode = a(::pct)),
        def(0x13, Tier.SLOW, "A", ch("o2_sensors_present", "bitmask", "Oxygen sensors present"), decode = a { it.toDouble() }),
        def(0x15, Tier.FAST, "A/200; B=0xFF→null else (B−128)·100/128",
            ch("o2_b1s2_voltage", "V", "Oxygen sensor 2 Bank 1 Voltage"),
            ch("o2_b1s2_stft", "%", "Oxygen sensor 2 Bank 1 Short term fuel trim")) { b ->
            listOf(b.u8(0)?.let { it / 200.0 }, b.u8(1)?.takeIf { it != 0xFF }?.let(::trim))
        },
        def(0x1C, Tier.SLOW, "A", ch("obd_standard", "code", "OBD standards this vehicle conforms to"), decode = a { it.toDouble() }),
        def(0x1F, Tier.SLOW, "256A+B", ch("run_time", "s", "Run time since engine start"), decode = ab { it.toDouble() }),
        def(0x21, Tier.SLOW, "256A+B", ch("distance_with_mil", "km", "Distance traveled with MIL on"), decode = ab { it.toDouble() }),
        def(0x23, Tier.MEDIUM, "10·(256A+B)", ch("fuel_rail_pressure", "kPa", "Fuel rail press."), decode = ab { it * 10.0 }),
        def(0x24, Tier.FAST, "(256A+B)·2/65536; (256C+D)·8/65536",
            ch("o2_s1_lambda", "ratio", "Oxygen sensor 1 Wide Range Equivalence ratio"),
            ch("o2_s1_voltage", "V", "Oxygen sensor 1 Wide Range Voltage")) { b ->
            listOf(b.u16(0)?.let { it * 2.0 / 65536 }, b.u16(2)?.let { it * 8.0 / 65536 })
        },
        def(0x2C, Tier.MEDIUM, "A·100/255", ch("egr_commanded", "%", "Commanded EGR duty"), decode = a(::pct)),
        def(0x2D, Tier.MEDIUM, "(A−128)·100/128", ch("egr_error", "%", "EGR error"), decode = a(::trim)),
        def(0x2E, Tier.MEDIUM, "A·100/255", ch("evap_purge", "%", "Commanded evaporative purge"), decode = a(::pct)),
        def(0x2F, Tier.SLOW, "A·100/255", ch("fuel_level", "%", "Fuel level input (%)"), decode = a(::pct)),
        def(0x30, Tier.SLOW, "A", ch("warmups_since_clear", "count", "# warm-ups since codes cleared"), decode = a { it.toDouble() }),
        def(0x31, Tier.SLOW, "256A+B", ch("distance_since_clear", "km", "Distance traveled since codes cleared"), decode = ab { it.toDouble() }),
        def(0x32, Tier.MEDIUM, "signed16/4", ch("evap_vapor_pressure", "Pa", "Evap. system vapor pressure"),
            decode = ab { (it.toShort().toInt()) / 4.0 }),
        def(0x33, Tier.SLOW, "A", ch("baro", "kPa", "Barometric pressure"), decode = a { it.toDouble() }),
        def(0x3C, Tier.MEDIUM, "(256A+B)/10 − 40", ch("catalyst_temp_b1s1", "°C", "Catalyst temperature Bank 1 Sensor 1"),
            decode = ab { it / 10.0 - 40 }),
        def(0x41, Tier.SLOW, "raw only", decode = null),
        def(0x42, Tier.MEDIUM, "(256A+B)/1000", ch("module_voltage", "V", "Control module voltage"), decode = ab { it / 1000.0 }),
        def(0x43, Tier.FAST, "(256A+B)·100/255", ch("absolute_load", "%", "Absolute load value"), decode = ab(::pct)),
        def(0x44, Tier.FAST, "(256A+B)·2/65536", ch("commanded_lambda", "ratio", "Fuel/Air commanded equivalence ratio"),
            decode = ab { it * 2.0 / 65536 }),
        def(0x47, Tier.FAST, "A·100/255", ch("throttle_b", "%", "Absolute throttle position B"), decode = a(::pct)),
        def(0x49, Tier.FAST, "A·100/255", ch("pedal_d", "%", "Absolute pedal position D"), decode = a(::pct)),
        def(0x4A, Tier.FAST, "A·100/255", ch("pedal_e", "%", "Absolute pedal position E"), decode = a(::pct)),
        def(0x51, Tier.SLOW, "A", ch("fuel_type", "code", "Fuel type"), decode = a { it.toDouble() }),
        def(0x55, Tier.MEDIUM, "(A−128)·100/128 (first byte only)",
            ch("sec_o2_stft_b1", "%", "Short term secondary oxygen sensor trim Bank 1"), decode = a(::trim)),
        def(0x56, Tier.MEDIUM, "(A−128)·100/128 (first byte only)",
            ch("sec_o2_ltft_b1", "%", "Long term secondary oxygen sensor trim Bank 1"), decode = a(::trim)),
        def(0x66, Tier.FAST, "A bit0 → (256B+C)/32; A bit1 → (256D+E)/32",
            ch("maf_a", "g/s", "Mass Air Flow Sensor A"), ch("maf_b", "g/s", "Mass Air Flow Sensor B"),
            decode = gated(true, 1, 3) { it / 32.0 }),
        def(0x67, Tier.MEDIUM, "A bit0 → B−40; A bit1 → C−40",
            ch("coolant_1", "°C", "Engine coolant temperature (A)"), ch("coolant_2", "°C", "Engine coolant temperature (B)"),
            decode = gated(false, 1, 2) { it - 40.0 }),
        def(0x68, Tier.MEDIUM, "A bit0 → B−40; A bit1 → C−40",
            ch("iat_1", "°C", "Intake air temperature B1S1"), ch("iat_2", "°C", "Intake air temperature B1S2"),
            decode = gated(false, 1, 2) { it - 40.0 }),
        def(0x6C, Tier.FAST, "A bit0 → B·100/255; A bit1 → C·100/255",
            ch("throttle_cmd_a", "%", "Commanded Throttle Actuator A Control"),
            ch("throttle_rel_a", "%", "Relative Throttle A Position"),
            decode = gated(false, 1, 2, ::pct)),
        def(0x9F, Tier.SLOW, "raw only (format not verified)", decode = null),
    )

    private val byPid = all.associateBy { it.pid }

    private val nonPid = listOf(
        ch("adapter_voltage", "V", "OBD Module Voltage"),
        ch("crank_voltage", "V", "Battery voltage while cranking (adapter)"),
        ch("rest_voltage", "V", "Battery voltage before the start (adapter)"),
        ch("gps_lat", "deg", "Latitude (GPS)"),
        ch("gps_lon", "deg", "Longitude (GPS)"),
        ch("gps_alt_m", "m", "Altitude (GPS)"),
        ch("gps_speed_kmh", "km/h", "Speed (GPS)"),
        ch("gps_bearing_deg", "deg", "Bearing (GPS)"),
        ch("gps_accuracy_m", "m", "Accuracy (GPS)"),
        ch("phone_accel_x", "m/s²", "Phone acceleration X (phone axes, includes gravity)"),
        ch("phone_accel_y", "m/s²", "Phone acceleration Y (phone axes, includes gravity)"),
        ch("phone_accel_z", "m/s²", "Phone acceleration Z (phone axes, includes gravity)"),
        ch("phone_gyro_x", "deg/s", "Phone rotation rate X (phone axes)"),
        ch("phone_gyro_y", "deg/s", "Phone rotation rate Y (phone axes)"),
        ch("phone_gyro_z", "deg/s", "Phone rotation rate Z (phone axes)"),
        ch("phone_lin_accel_max", "m/s²", "Phone peak acceleration without gravity"),
        ch("phone_pressure", "kPa", "Phone barometer pressure"),
        ch("phone_battery_pct", "%", "Phone battery level"),
        ch("phone_battery_temp", "°C", "Phone battery temperature"),
        ch("phone_charging", "bool", "Phone charging (1 = plugged in)"),
        ch("phone_thermal", "code", "Phone thermal status (Android, 0 = none to 6 = shutdown)"),
    )

    /** Keys of the channels that are not Mode 01 PIDs (adapter voltage, phone GPS, phone sensors), in export order. */
    val nonPidKeys: List<String> = nonPid.map { it.key }

    private val byKey: Map<String, Channel> =
        (all.flatMap { it.channels } + nonPid).associateBy { it.key }

    fun get(pid: Int): PidDef? = byPid[pid]

    /** Unknown PIDs are polled at the MEDIUM tier. */
    fun tierOf(pid: Int): Tier = byPid[pid]?.tier ?: Tier.MEDIUM

    fun channel(key: String): Channel? = byKey[key]
        ?: com.fitlogger.obd.honda.HondaDecoder.channel(key)?.let { Channel(it.key, it.unit, it.label) }
}
