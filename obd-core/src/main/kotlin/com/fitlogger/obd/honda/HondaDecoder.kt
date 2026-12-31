package com.fitlogger.obd.honda

import com.fitlogger.obd.record.Sample

/**
 * A reading derived from a raw Honda block. [how] names the block, bytes and formula (for the README);
 * [confirmed] is false for values the findings do not prove on this car (formulas taken from the public OBDb Honda Fit
 * data and not yet checked here); the README says so for each. The CVT fluid temperature was accepted by the owner
 * in v0.5.2 and the README states how it was checked. Decoded readings are never stored, only derived from the raw
 * blocks, so a formula corrected later also corrects old trips.
 *
 * Formulas whose [how] names OBDb come from the public Honda Fit signal set of the OBDb project
 * (https://github.com/OBDb/Honda-Fit, licence CC BY-SA 4.0).
 */
data class DecodedChannel(val key: String, val unit: String, val label: String, val how: String, val confirmed: Boolean)

/**
 * Turns the raw `did_xxxx` block bytes the recorder stores into readings. Byte 0 is the first byte after
 * `62 DD DD`; multi-byte fields are big-endian. A field whose bytes are missing is left out; nothing throws.
 */
object HondaDecoder {
    /** The source name decoded samples carry. */
    const val SOURCE = "decoded"
    private const val KM_PER_MILE = 1.609344

    private fun ch(key: String, unit: String, label: String, how: String, confirmed: Boolean = true) =
        DecodedChannel(key, unit, label, how, confirmed)

    val channels: List<DecodedChannel> = listOf(
        ch("cvt_fluid_temp", "°C", "CVT fluid temperature", "2301 b26 - 40"),
        ch("cvt_drive_pulley_rpm", "rpm", "CVT drive pulley speed", "2301 b9-10"),
        ch("cvt_driven_pulley_rpm", "rpm", "CVT driven pulley speed", "2301 b11-12"),
        ch("cvt_ratio", "ratio", "CVT ratio (drive / driven)", "2301 b9-10 / b11-12, only when driven is at least 300 rpm"),
        ch("tc_slip_rpm", "rpm", "Torque converter slip", "2301 b7-8 - b9-10, only when driven is above 0"),
        ch("cvt_input_shaft_rpm", "rpm", "CVT input shaft speed", "2322 b13-14"),
        ch("tc_speed_ratio_pct", "%", "Torque converter speed ratio", "2322 b26"),
        ch("wheel_speed_1", "km/h", "Wheel speed 1", "4004 b8 x 1.60"),
        ch("wheel_speed_2", "km/h", "Wheel speed 2", "4004 b9 x 1.60"),
        ch("wheel_speed_3", "km/h", "Wheel speed 3", "4004 b10 x 1.60"),
        ch("wheel_speed_4", "km/h", "Wheel speed 4", "4004 b11 x 1.60"),
        ch("wheel_speed_avg", "km/h", "Wheel speed average", "mean of the four wheel speeds"),
        ch("selector", "code", "Selector (0 P, 1 R, 2 N, 3 D, 4 L)", "4004 b46, only 0 to 4"),
        ch("odometer_car", "km", "Car odometer", "cluster 7022 b6-8 (24-bit)"),
        ch("odometer_engine", "km", "Odometer (engine computer)", "2660 b43-45 (24-bit); equals the cluster odometer"),
        ch("ac_clutch", "bool", "A/C compressor on", "2610 b32 bit 1"),
        ch("ac_pressure", "kPa", "A/C pressure", "2613 b15-16; from the public OBDb Honda Fit data", confirmed = false),
        ch("air_fuel_ratio", "ratio", "Air/fuel ratio", "2611 b8-9 x 29.4 / 65535, FFFF = none; from OBDb", confirmed = false),
        ch("brake_pressure", "kPa", "Brake pressure", "4005 (b7-8 - 25) x 100; offset seen here, the unit is from OBDb", confirmed = false),
        ch(
            "fuel_tank", "L", "Fuel in the tank",
            "cluster 7029 b12-13 / 100 (OBDb); plus the litres added at two fill-ups it gave 39.6 and 40.5 L (a 40 L tank). " +
                "It stops at 37.2 L: the top 3 L or so of a full tank, about the first 48 km, are not seen",
        ),
        ch(
            "range_car", "km", "Range (dashboard)",
            "cluster 702A b12-13 in miles, converted (OBDb); 362 after a fill-up and 46 after the next 504 km (313 miles)",
        ),
        ch(
            "outside_temp_cluster", "°C", "Outside air temperature",
            "cluster 7028, 12 bits signed (b16 low half, b17), deg F converted (OBDb); on 2026-12-30 it tracked intake air (r 0.91, 1.5 deg C lower)",
        ),
    )

    private val byKey = channels.associateBy { it.key }

    fun channel(key: String): DecodedChannel? = byKey[key]

    private fun ByteArray.u8(i: Int): Int? = if (i in indices) this[i].toInt() and 0xFF else null
    private fun ByteArray.u16(i: Int): Int? {
        val a = u8(i) ?: return null
        val b = u8(i + 1) ?: return null
        return a * 256 + b
    }

    private fun ByteArray.u24(i: Int): Int? {
        val a = u16(i) ?: return null
        val b = u8(i + 2) ?: return null
        return a * 256 + b
    }

    /** Decodes one block's [data] bytes into (channel key, value) pairs; only fields the bytes cover. */
    fun decode(module: String, did: Int, data: ByteArray): List<Pair<String, Double>> {
        val out = ArrayList<Pair<String, Double>>()
        fun add(key: String, v: Number?) {
            if (v != null) out += key to v.toDouble()
        }
        when (module to did) {
            HondaBlocks.ENGINE to 0x2301 -> {
                val engine = data.u16(7)
                val drive = data.u16(9)
                val driven = data.u16(11)
                add("cvt_fluid_temp", data.u8(26)?.let { it - 40 })
                add("cvt_drive_pulley_rpm", drive)
                add("cvt_driven_pulley_rpm", driven)
                if (drive != null && driven != null && driven >= 300) add("cvt_ratio", drive.toDouble() / driven)
                if (engine != null && drive != null && driven != null && driven > 0) add("tc_slip_rpm", engine - drive)
            }
            HondaBlocks.ENGINE to 0x2610 -> add("ac_clutch", data.u8(32)?.let { (it shr 1) and 1 })
            HondaBlocks.ENGINE to 0x2611 -> add("air_fuel_ratio", data.u16(8)?.takeIf { it != 0xFFFF }?.let { it * 29.4 / 65535 })
            HondaBlocks.ENGINE to 0x2613 -> add("ac_pressure", data.u16(15))
            HondaBlocks.ENGINE to 0x2660 -> add("odometer_engine", data.u24(43))
            HondaBlocks.VSA to 0x4005 -> add("brake_pressure", data.u16(7)?.let { (it - 25) * 100 })
            HondaBlocks.CLUSTER to 0x7029 -> add("fuel_tank", data.u16(12)?.takeIf { it != 0xFFFF }?.let { it / 100.0 })
            HondaBlocks.CLUSTER to 0x702A -> add("range_car", data.u16(12)?.takeIf { it != 0xFFFF }?.let { it * KM_PER_MILE })
            HondaBlocks.CLUSTER to 0x7028 -> add("outside_temp_cluster", data.u16(16)?.let { (((it and 0xFFF) xor 0x800) - 0x800 - 32) / 1.8 })
            HondaBlocks.ENGINE to 0x2322 -> {
                add("cvt_input_shaft_rpm", data.u16(13))
                add("tc_speed_ratio_pct", data.u8(26))
            }
            HondaBlocks.VSA to 0x4004 -> {
                val wheels = (8..11).map { data.u8(it) }
                wheels.forEachIndexed { i, w -> add("wheel_speed_${i + 1}", w?.let { it * 160 / 100.0 }) }
                if (wheels.all { it != null }) add("wheel_speed_avg", wheels.sumOf { it!! } * 160 / 400.0)
                add("selector", data.u8(46)?.takeIf { it in 0..4 })
            }
            HondaBlocks.CLUSTER to 0x7022 -> add("odometer_car", data.u24(6))
        }
        return out
    }

    private fun moduleOf(source: String): String? = when (source) {
        "18DAF10E" -> HondaBlocks.ENGINE
        "18DAF128" -> HondaBlocks.VSA
        "18DAF160" -> HondaBlocks.CLUSTER
        else -> null
    }

    private fun hexBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val v = hex.substring(2 * i, 2 * i + 2).toIntOrNull(16) ?: return null
            out[i] = v.toByte()
        }
        return out
    }

    /** Decodes a stored raw block sample into decoded samples (same time); anything else gives an empty list. */
    fun decode(s: Sample): List<Sample> {
        val module = moduleOf(s.source) ?: return emptyList()
        val raw = s.raw ?: return emptyList()
        if (!s.key.startsWith("did_")) return emptyList()
        val did = s.key.removePrefix("did_").takeIf { it.length == 4 }?.toIntOrNull(16) ?: return emptyList()
        val data = hexBytes(raw) ?: return emptyList()
        return decode(module, did, data).map { (k, v) -> Sample(s.tMs, SOURCE, k, v, null) }
    }
}

/** Each sample followed by the samples decoded from it (if it is a raw Honda block). */
fun withDecoded(samples: Sequence<Sample>): Sequence<Sample> =
    samples.flatMap { sequenceOf(it) + HondaDecoder.decode(it).asSequence() }
