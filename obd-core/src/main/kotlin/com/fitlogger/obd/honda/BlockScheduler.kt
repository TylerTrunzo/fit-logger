package com.fitlogger.obd.honda

/** How often a Honda data block changes, as far as the scheduler has seen. A scheduling hint only, never data. */
enum class BlockClass { UNKNOWN, MOVING, STEADY }

/**
 * Decides which Honda data blocks to read in each polling round. Pure and deterministic: time is passed in.
 *
 * Priority: overdue MOVING blocks (oldest first), then UNKNOWN blocks with fewer than [UNKNOWN_READS] reads
 * (round-robin), then UNKNOWN blocks past their [UNKNOWN_READS] but not yet classified (at the moving cadence),
 * then overdue STEADY blocks. After a refused or silent read a block waits [STEADY_EVERY_MS]; after 3 in a row it
 * waits [NULL_BACKOFF_MS]; a successful read clears that.
 */
class BlockScheduler(blocks: List<BlockId>, remembered: Map<BlockId, BlockClass> = emptyMap()) {
    companion object {
        const val MOVING_EVERY_MS = 1_000L
        const val STEADY_EVERY_MS = 30_000L
        const val UNKNOWN_READS = 3
        const val STEADY_AFTER_SAME = 5
        const val EST_READ_MS = 50L
        const val BUDGET = 0.5
        const val STOPPED_BUDGET = 0.9
        const val FAST_TIER_FLOOR_MS = 1_000L
        /** Kept free below the floor for what estimates miss: slow replies, header switches, a silent block. */
        const val FAST_TIER_MARGIN_MS = 200L
        /** What a standard round plus its learning is planned to take at most. */
        const val FAST_TIER_TARGET_MS = FAST_TIER_FLOOR_MS - FAST_TIER_MARGIN_MS
        const val NULL_BACKOFF_MS = 300_000L
        private const val NULL_BACKOFF_AFTER = 3
    }

    private class State(val id: BlockId, val order: Int, var cls: BlockClass) {
        var reads = 0
        var lastReadMs = Long.MIN_VALUE // MIN_VALUE = never read, so always overdue
        var last: ByteArray? = null
        var sameRun = 0
        var nulls = 0 // consecutive refused/silent reads
    }

    private val states: List<State> = blocks.mapIndexed { i, id ->
        State(id, i, remembered[id] ?: BlockClass.UNKNOWN)
    }
    private val byId: Map<BlockId, State> = states.associateBy { it.id }

    /** Blocks to read now, at most [budgetMs] worth at [EST_READ_MS] each; same-module blocks adjacent. */
    fun next(nowMs: Long, budgetMs: Long): List<BlockId> {
        val max = (budgetMs / EST_READ_MS).toInt()
        if (max <= 0) return emptyList()
        val byAge = compareBy<State>({ it.lastReadMs }, { it.order })

        val moving = states.filter { it.cls == BlockClass.MOVING && due(it, nowMs, MOVING_EVERY_MS) }
            .sortedWith(byAge)
        val unknown = states.filter { it.cls == BlockClass.UNKNOWN && it.reads < UNKNOWN_READS && due(it, nowMs, 0L) }
            .sortedWith(compareBy<State>({ it.reads }, { it.lastReadMs }, { it.order }))
        val unfinished = states.filter {
            it.cls == BlockClass.UNKNOWN && it.reads >= UNKNOWN_READS && due(it, nowMs, MOVING_EVERY_MS)
        }.sortedWith(byAge)
        val steady = states.filter { it.cls == BlockClass.STEADY && due(it, nowMs, STEADY_EVERY_MS) }
            .sortedWith(byAge)

        val chosen = (moving + unknown + unfinished + steady).take(max)
        // Group by module in order of first appearance so header switches are minimal; priority order is kept inside.
        val moduleOrder = chosen.map { it.id.module }.distinct()
        return chosen.sortedBy { moduleOrder.indexOf(it.id.module) }.map { it.id }
    }

    /** Records a read attempt; [data] is null when the module refused or did not answer. */
    fun onRead(id: BlockId, nowMs: Long, data: ByteArray?) {
        val s = byId[id] ?: return
        s.lastReadMs = nowMs
        if (data == null) {
            s.nulls++
            return
        }
        s.nulls = 0
        val previous = s.last
        s.reads++
        if (previous != null && !previous.contentEquals(data)) {
            s.cls = BlockClass.MOVING
            s.sameRun = 1
        } else {
            s.sameRun++
            if (s.sameRun >= STEADY_AFTER_SAME) s.cls = BlockClass.STEADY
        }
        s.last = data.copyOf()
    }

    fun classOf(id: BlockId): BlockClass = byId[id]?.cls ?: BlockClass.UNKNOWN

    /** Classes worth remembering across trips; UNKNOWN is omitted. */
    fun classes(): Map<BlockId, BlockClass> =
        states.filter { it.cls != BlockClass.UNKNOWN }.associate { it.id to it.cls }

    private fun due(s: State, nowMs: Long, everyMs: Long): Boolean {
        if (s.lastReadMs == Long.MIN_VALUE) return true
        val every = when {
            s.nulls >= 3 -> NULL_BACKOFF_MS
            s.nulls > 0 -> maxOf(everyMs, STEADY_EVERY_MS)
            else -> everyMs
        }
        return nowMs - s.lastReadMs >= every
    }
}

/**
 * Time the learning scheduler may use after a standard round that took [standardMs]: its share, but never more than
 * leaves the round within [BlockScheduler.FAST_TIER_TARGET_MS].
 */
fun learningBudgetMs(standardMs: Long, stopped: Boolean): Long {
    val share = if (stopped) BlockScheduler.STOPPED_BUDGET else BlockScheduler.BUDGET
    val byShare = (standardMs * share / (1 - share)).toLong()
    return minOf(byShare, (BlockScheduler.FAST_TIER_TARGET_MS - standardMs).coerceAtLeast(0))
}
