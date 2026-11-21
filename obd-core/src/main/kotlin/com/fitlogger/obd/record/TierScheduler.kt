package com.fitlogger.obd.record

import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.pids.Tier

/** Decides which PIDs to poll each round: FAST every call, MEDIUM/SLOW on their periods. */
class TierScheduler(
    pids: Collection<Int>,
    private val mediumEveryMs: Long = 1000,
    private val slowEveryMs: Long = 15000,
) {
    private val byTier: Map<Tier, List<Int>> =
        pids.distinct().sorted().groupBy { PidCatalog.tierOf(it) }
    private var lastMedium: Long? = null
    private var lastSlow: Long? = null

    fun due(nowMs: Long): List<Int> {
        val out = ArrayList<Int>()
        out += byTier[Tier.FAST].orEmpty()
        if (lastMedium.let { it == null || nowMs - it >= mediumEveryMs }) {
            lastMedium = nowMs
            out += byTier[Tier.MEDIUM].orEmpty()
        }
        if (lastSlow.let { it == null || nowMs - it >= slowEveryMs }) {
            lastSlow = nowMs
            out += byTier[Tier.SLOW].orEmpty()
        }
        return out
    }
}
