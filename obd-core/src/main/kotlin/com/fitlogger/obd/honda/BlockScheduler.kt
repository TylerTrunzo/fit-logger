package com.fitlogger.obd.honda

/**
 * How often a Honda data block changes, as far as the scheduler has seen. A scheduling hint only, never data.
 * RARE: a block that never changed in the owner's trips ([HondaBlocks.neverChanged]), read every
 * [BlockScheduler.RARE_EVERY_MS].
 */
enum class BlockClass { UNKNOWN, MOVING, STEADY, RARE }

/**
 * Decides which Honda data blocks to read in each polling round. Pure and deterministic: time is passed in.
 *
 * Priority: overdue MOVING blocks (oldest first), then UNKNOWN blocks with fewer than [UNKNOWN_READS] reads
 * (round-robin), then UNKNOWN blocks past their [UNKNOWN_READS] but not yet classified (at the moving cadence),
 * then retries of MOVING blocks whose last read failed, then overdue STEADY blocks, then overdue RARE blocks. After a
 * refused or silent read a block waits [STEADY_EVERY_MS] (RARE: [RARE_EVERY_MS]); after 3 in a row it waits
 * [NULL_BACKOFF_MS] (RARE: [RARE_EVERY_MS]); a successful read clears that.
 *
 * Every [HondaBlocks.neverChanged] block starts RARE unless remembered as MOVING; a RARE block whose bytes change
 * becomes MOVING, and one that stays the same stays RARE. [priority] blocks are read by [PriorityBlocks], never here.
 *
 * So that many moving blocks cannot starve the rest, everything but plain MOVING reads is "non-moving work" and gets
 * reserved slots, which lead the batch: at least 1 in every [NON_MOVING_EVERY] slots of a batch, at least 1 in any
 * batch with room for 2 reads, and 1 whenever the last [NON_MOVING_EVERY] − 1 reads were all moving (this covers
 * one-read batches). Moving blocks keep oldest-first round-robin in the remaining slots.
 */
class BlockScheduler(
    blocks: List<BlockId>,
    remembered: Map<BlockId, BlockClass> = emptyMap(),
    priority: List<BlockId> = emptyList(),
) {
    companion object {
        const val MOVING_EVERY_MS = 1_000L
        const val STEADY_EVERY_MS = 30_000L
        const val RARE_EVERY_MS = 600_000L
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
        /** At least one slot in this many goes to non-moving work. */
        const val NON_MOVING_EVERY = 4
        /** Quick replies: the most time the block reads may save up from rounds too short for a read. */
        const val CARRY_MAX_MS = 200L
        /** Quick replies: the measured time of a block read is used as the estimate, but never less than this. */
        const val MIN_READ_MS = 10L
    }

    private class State(val id: BlockId, val order: Int, var cls: BlockClass) {
        var reads = 0
        var lastReadMs = Long.MIN_VALUE // MIN_VALUE = never read, so always overdue
        var last: ByteArray? = null
        var sameRun = 0
        var nulls = 0 // consecutive refused/silent reads
    }

    private val states: List<State> = blocks.filter { it !in priority }.mapIndexed { i, id ->
        val cls = remembered[id]
        State(id, i, if (id in HondaBlocks.neverChanged && cls != BlockClass.MOVING) BlockClass.RARE else cls ?: BlockClass.UNKNOWN)
    }
    private val byId: Map<BlockId, State> = states.associateBy { it.id }
    /** Plain MOVING reads since the last non-moving one. */
    private var movingRun = 0

    /** Blocks to read now, at most [budgetMs] worth at [EST_READ_MS] each; same-module blocks adjacent. */
    fun next(nowMs: Long, budgetMs: Long): List<BlockId> {
        val max = (budgetMs / EST_READ_MS).toInt()
        if (max <= 0) return emptyList()
        val byAge = compareBy<State>({ it.lastReadMs }, { it.order })

        val moving = states.filter { isMovingWork(it) && due(it, nowMs, MOVING_EVERY_MS) }
            .sortedWith(byAge)
        val retries = states.filter { it.cls == BlockClass.MOVING && it.nulls > 0 && due(it, nowMs, MOVING_EVERY_MS) }
            .sortedWith(byAge)
        val unknown = states.filter { it.cls == BlockClass.UNKNOWN && it.reads < UNKNOWN_READS && due(it, nowMs, 0L) }
            .sortedWith(compareBy<State>({ it.reads }, { it.lastReadMs }, { it.order }))
        val unfinished = states.filter {
            it.cls == BlockClass.UNKNOWN && it.reads >= UNKNOWN_READS && due(it, nowMs, MOVING_EVERY_MS)
        }.sortedWith(byAge)
        val steady = states.filter { it.cls == BlockClass.STEADY && due(it, nowMs, STEADY_EVERY_MS) }
            .sortedWith(byAge)
        val rare = states.filter { it.cls == BlockClass.RARE && due(it, nowMs, RARE_EVERY_MS) }.sortedWith(byAge)

        val nonMoving = unknown + unfinished + retries + steady + rare
        val owed = if (movingRun >= NON_MOVING_EVERY - 1) 1 else 0
        val reserved = minOf(nonMoving.size, maxOf(max / NON_MOVING_EVERY, if (max >= 2) 1 else 0, owed))
        val chosen = (nonMoving.take(reserved) + moving + nonMoving.drop(reserved)).take(max)
        // Group by module in order of first appearance so header switches are minimal; priority order is kept inside.
        val moduleOrder = chosen.map { it.id.module }.distinct()
        return chosen.sortedBy { moduleOrder.indexOf(it.id.module) }.map { it.id }
    }

    /** Records a read attempt; [data] is null when the module refused or did not answer. */
    fun onRead(id: BlockId, nowMs: Long, data: ByteArray?) {
        val s = byId[id] ?: return
        movingRun = if (isMovingWork(s)) movingRun + 1 else 0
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
            if (s.sameRun >= STEADY_AFTER_SAME && s.cls != BlockClass.RARE) s.cls = BlockClass.STEADY
        }
        s.last = data.copyOf()
    }

    fun classOf(id: BlockId): BlockClass = byId[id]?.cls ?: BlockClass.UNKNOWN

    /** Classes worth remembering across trips; UNKNOWN is omitted. */
    fun classes(): Map<BlockId, BlockClass> =
        states.filter { it.cls != BlockClass.UNKNOWN }.associate { it.id to it.cls }

    private fun isMovingWork(s: State) = s.cls == BlockClass.MOVING && s.nulls == 0

    private fun due(s: State, nowMs: Long, everyMs: Long): Boolean {
        if (s.lastReadMs == Long.MIN_VALUE) return true
        val every = when {
            s.nulls >= NULL_BACKOFF_AFTER -> maxOf(everyMs, NULL_BACKOFF_MS)
            s.nulls > 0 -> maxOf(everyMs, STEADY_EVERY_MS)
            else -> everyMs
        }
        return nowMs - s.lastReadMs >= every
    }
}

/**
 * The blocks that carry the CVT and wheel-speed readings ([HondaBlocks.priority]), read before the scheduler's picks:
 * each is due once it has not been read for [PRIORITY_EVERY_MS], oldest first. After [MISSES_TO_BACKOFF] refused or
 * silent reads in a row a block waits [PRIORITY_BACKOFF_MS]; a successful read clears that. Time is passed in.
 */
class PriorityBlocks(private val ids: List<BlockId>) {
    companion object {
        const val PRIORITY_EVERY_MS = 1_000L
        const val PRIORITY_BACKOFF_MS = 5_000L
        const val MISSES_TO_BACKOFF = 3
    }

    private val lastReadMs = HashMap<BlockId, Long>()
    private val misses = HashMap<BlockId, Int>()

    /** The blocks to read now, the longest unread first (never-read ones first, in catalog order). */
    fun due(nowMs: Long): List<BlockId> = ids
        .filter { id ->
            val last = lastReadMs[id] ?: return@filter true
            val every = if ((misses[id] ?: 0) >= MISSES_TO_BACKOFF) PRIORITY_BACKOFF_MS else PRIORITY_EVERY_MS
            nowMs - last >= every
        }
        .sortedBy { lastReadMs[it] ?: Long.MIN_VALUE }

    /** Records a read attempt; [ok] is false when the module refused or did not answer. */
    fun onRead(id: BlockId, nowMs: Long, ok: Boolean) {
        lastReadMs[id] = nowMs
        misses[id] = if (ok) 0 else (misses[id] ?: 0) + 1
    }
}

/**
 * When to read the instrument cluster's blocks, each on its own period ([everyMs], in first-read order). [next] gives
 * the one block to read now: a never-read block first, in order; else the block furthest past its time. After
 * [MISSES_TO_BACKOFF] refused or silent reads in a row a block waits [BACKOFF_MS]; a successful read clears that.
 * One block per turn and at least [MIN_GAP_MS] between two cluster reads: a read costs two header switches, and at a
 * trip's start every block is due at once, so without the gap the first rounds would all carry one and the
 * once-a-second blocks (CVT, wheel speeds) would fall behind. In steady state about one read in 5 s is due.
 */
class ClusterSchedule(private val everyMs: Map<BlockId, Long>) {
    companion object {
        const val ODOMETER_EVERY_MS = 60_000L
        /** The fuel in the tank: often enough to see a fill and to compare with the fuel estimate. */
        const val FUEL_EVERY_MS = 15_000L
        /** Outside air temperature and range. */
        const val GAUGE_EVERY_MS = 60_000L
        /** Blocks whose meaning is unknown: recorded so they can be decoded later. */
        const val RAW_EVERY_MS = 120_000L
        const val BACKOFF_MS = 300_000L
        const val MISSES_TO_BACKOFF = 3
        const val MIN_GAP_MS = 2_000L
        /** While a Learning test runs ([next] with boost): every block this often, and no gap between cluster reads. */
        const val BOOST_EVERY_MS = 5_000L
        private val GAUGES = setOf(0x7028, 0x702A)

        /** Only the odometer: trips with learning off. */
        fun odometerOnly() = ClusterSchedule(mapOf(HondaBlocks.ODOMETER to ODOMETER_EVERY_MS))

        /** The odometer and every block of [HondaBlocks.CLUSTER_DATA]. */
        fun all() = ClusterSchedule(
            HondaBlocks.cluster.associateWith { id ->
                when {
                    id == HondaBlocks.ODOMETER -> ODOMETER_EVERY_MS
                    id.did == 0x7029 -> FUEL_EVERY_MS
                    id.did in GAUGES -> GAUGE_EVERY_MS
                    else -> RAW_EVERY_MS
                }
            },
        )
    }

    private val lastReadMs = HashMap<BlockId, Long>()
    private val misses = HashMap<BlockId, Int>()
    private var lastAnyMs: Long? = null

    /**
     * The block to read now, or null when none is due or the last cluster read is under [MIN_GAP_MS] ago. With
     * [boost] (a Learning test is running, the car is parked) every block is due after [BOOST_EVERY_MS] at the
     * latest and the gap does not apply: still one cluster read a round at most, so the other readings keep their turn.
     */
    fun next(nowMs: Long, boost: Boolean = false): BlockId? {
        if (!boost && lastAnyMs.let { it != null && nowMs - it < MIN_GAP_MS }) return null
        var best: BlockId? = null
        var bestLate = -1L
        for ((id, normal) in everyMs) {
            val last = lastReadMs[id] ?: return id
            val every = if (boost) minOf(normal, BOOST_EVERY_MS) else normal
            val wait = if ((misses[id] ?: 0) >= MISSES_TO_BACKOFF) maxOf(every, BACKOFF_MS) else every
            val late = nowMs - last - wait
            if (late > bestLate) {
                best = id
                bestLate = late
            }
        }
        return best
    }

    /** Records a read attempt; [ok] is false when the cluster refused or did not answer. */
    fun onRead(id: BlockId, nowMs: Long, ok: Boolean) {
        lastReadMs[id] = nowMs
        lastAnyMs = nowMs
        misses[id] = if (ok) 0 else (misses[id] ?: 0) + 1
    }
}

/**
 * Time the learning scheduler may use after a standard round that took [standardMs]: its share, but never more than
 * leaves the round within [BlockScheduler.FAST_TIER_TARGET_MS].
 */
fun learningBudgetMs(standardMs: Long, stopped: Boolean, carryMs: Long = 0): Long =
    minOf(
        learningShareMs(standardMs, stopped) + carryMs.coerceAtLeast(0),
        (BlockScheduler.FAST_TIER_TARGET_MS - standardMs).coerceAtLeast(0),
    )

/** The block reads' share of a round whose standard part took [standardMs], before any cap. */
private fun learningShareMs(standardMs: Long, stopped: Boolean): Long {
    val share = if (stopped) BlockScheduler.STOPPED_BUDGET else BlockScheduler.BUDGET
    return (standardMs * share / (1 - share)).toLong()
}

/**
 * Quick replies make rounds short, often too short for a block read on their own. What the block reads carry into
 * the next round: this round's share plus what was carried in ([carryMs]), less the time the turn really took
 * ([spentMs], priority reads and header switches included). Never negative: a turn that ran over (the once-a-second
 * priority reads, a slow or silent block) is forgiven, as it always was. At most [BlockScheduler.CARRY_MAX_MS], so
 * saved time cannot pile up into one long turn.
 */
fun learningCarryMs(standardMs: Long, stopped: Boolean, carryMs: Long, spentMs: Long): Long =
    (learningShareMs(standardMs, stopped) + carryMs - spentMs).coerceIn(0, BlockScheduler.CARRY_MAX_MS)
