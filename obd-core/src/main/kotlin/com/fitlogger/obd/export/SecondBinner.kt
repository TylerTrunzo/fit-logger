package com.fitlogger.obd.export

import com.fitlogger.obd.record.Sample

/** Turns time-ordered samples into per-UTC-second averages for the Readings sheet. */
object SecondBinner {
    /**
     * Numeric samples of [keys] are averaged within each UTC second (second start ms = tMs floored to 1000). A key with
     * no reading in a second is absent from that second's map; seconds with no reading at all are skipped.
     * [binMs] makes the bins shorter than a second (the detailed export uses a fifth of a second).
     */
    fun bins(samples: Sequence<Sample>, keys: List<String>, binMs: Long = 1000L): Sequence<Pair<Long, Map<String, Double>>> = sequence {
        require(binMs > 0) { "binMs $binMs" }
        val wanted = keys.toHashSet()
        var cur = Long.MIN_VALUE
        var sums = HashMap<String, Double>()
        var counts = HashMap<String, Int>()
        suspend fun SequenceScope<Pair<Long, Map<String, Double>>>.flush() {
            if (sums.isEmpty()) return
            val out = LinkedHashMap<String, Double>()
            for (k in keys) {
                val c = counts[k] ?: continue
                out[k] = sums.getValue(k) / c
            }
            yield(cur to out)
        }
        for (s in samples) {
            val v = s.value ?: continue
            if (s.key !in wanted) continue
            val sec = Math.floorDiv(s.tMs, binMs) * binMs
            if (sec != cur) {
                flush()
                cur = sec
                sums = HashMap()
                counts = HashMap()
            }
            sums[s.key] = (sums[s.key] ?: 0.0) + v
            counts[s.key] = (counts[s.key] ?: 0) + 1
        }
        flush()
    }
}
