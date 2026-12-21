package com.fitlogger.obd.export

import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.Sample

/** Per-channel statistics over a trip ([coverage] = (last t − first t) / (end − start), 0 for a single sample). */
data class ChannelStat(
    val key: String,
    val count: Int,
    val min: Double,
    val avg: Double,
    val max: Double,
    val first: Double,
    val last: Double,
    val coverage: Double,
    val largestGapS: Double,
)

object ChannelStats {
    private class Acc(val firstV: Double, val firstT: Long) {
        var n = 0
        var sum = 0.0
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY
        var lastV = firstV
        var lastT = firstT
        var maxGapMs = 0L
    }

    /** Grouped by channel key; numeric readings only. Order: catalog order, then unknown keys alphabetically. */
    fun compute(samples: Sequence<Sample>, startMs: Long, endMs: Long): List<ChannelStat> {
        val accs = HashMap<String, Acc>()
        for (s in samples) {
            val v = s.value ?: continue
            val a = accs.getOrPut(s.key) { Acc(v, s.tMs) }
            if (a.n > 0) a.maxGapMs = maxOf(a.maxGapMs, s.tMs - a.lastT)
            a.n++
            a.sum += v
            a.min = minOf(a.min, v)
            a.max = maxOf(a.max, v)
            a.lastV = v
            a.lastT = s.tMs
        }
        val catalogOrder = (PidCatalog.all.flatMap { p -> p.channels.map { it.key } } +
            listOf("adapter_voltage", "crank_voltage", "rest_voltage", "gps_lat", "gps_lon", "gps_alt_m", "gps_speed_kmh", "gps_bearing_deg", "gps_accuracy_m"))
            .distinct()
        val ordered = catalogOrder.filter { it in accs } + accs.keys.filter { it !in catalogOrder }.sorted()
        val span = (endMs - startMs).toDouble()
        return ordered.map { k ->
            val a = accs.getValue(k)
            ChannelStat(
                key = k, count = a.n, min = a.min, avg = a.sum / a.n, max = a.max, first = a.firstV, last = a.lastV,
                coverage = if (a.n > 1 && span > 0) (a.lastT - a.firstT) / span else 0.0,
                largestGapS = a.maxGapMs / 1000.0,
            )
        }
    }
}
