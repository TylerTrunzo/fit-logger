package com.fitlogger.obd.honda

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue

class BlockSchedulerTest {
    private fun e(did: Int) = BlockId("0E", did)
    private fun v(did: Int) = BlockId("28", did)
    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    private fun readTimes(s: BlockScheduler, id: BlockId, data: List<ByteArray?>, startMs: Long = 0L) {
        data.forEachIndexed { i, d -> s.onRead(id, startMs + i * 1_000L, d) }
    }

    @Test
    fun unknownBlocksReadFirstRoundRobin() {
        val blocks = listOf(e(1), e(2), e(3))
        val s = BlockScheduler(blocks)
        assertEquals(blocks, s.next(0, 1_000))
        // read only the first two; the third (fewest reads) must lead next time
        s.onRead(blocks[0], 0, bytes(1))
        s.onRead(blocks[1], 0, bytes(1))
        assertEquals(blocks[2], s.next(10, 1_000).first())
    }

    @Test
    fun changingBytesBecomeMoving() {
        val s = BlockScheduler(listOf(e(1)))
        s.onRead(e(1), 0, bytes(1))
        s.onRead(e(1), 1_000, bytes(2))
        assertEquals(BlockClass.MOVING, s.classOf(e(1)))
        assertEquals(mapOf(e(1) to BlockClass.MOVING), s.classes())
    }

    @Test
    fun fiveIdenticalBecomeSteady() {
        val s = BlockScheduler(listOf(e(1)))
        repeat(4) { s.onRead(e(1), it * 1_000L, bytes(7)) }
        assertEquals(BlockClass.UNKNOWN, s.classOf(e(1)))
        s.onRead(e(1), 4_000, bytes(7))
        assertEquals(BlockClass.STEADY, s.classOf(e(1)))
    }

    @Test
    fun steadyThatChangesIsPromoted() {
        val s = BlockScheduler(listOf(e(1)))
        readTimes(s, e(1), List(5) { bytes(7) })
        assertEquals(BlockClass.STEADY, s.classOf(e(1)))
        s.onRead(e(1), 40_000, bytes(8))
        assertEquals(BlockClass.MOVING, s.classOf(e(1)))
    }

    @Test
    fun movingDueEverySecondSteadyEvery30s() {
        val s = BlockScheduler(listOf(e(1), e(2)))
        s.onRead(e(1), 0, bytes(1)); s.onRead(e(1), 0, bytes(2)) // moving
        readTimes(s, e(2), List(5) { bytes(9) })                  // steady, last read at 4000
        s.onRead(e(1), 4_000, bytes(3))
        assertEquals(emptyList<BlockId>(), s.next(4_500, 1_000))
        assertEquals(listOf(e(1)), s.next(5_000, 1_000))
        assertEquals(listOf(e(1)), s.next(33_999, 1_000))
        assertEquals(listOf(e(2), e(1)), s.next(34_000, 1_000)) // the steady read is reserved, so it leads
    }

    @Test
    fun budgetLimitsBatch() {
        val blocks = (1..10).map { e(it) }
        val s = BlockScheduler(blocks)
        assertEquals(4, s.next(0, 200).size)
        assertEquals(0, s.next(0, 49).size)
    }

    @Test
    fun sameModuleAdjacent() {
        val s = BlockScheduler(listOf(e(1), v(1), e(2), v(2)))
        val modules = s.next(0, 1_000).map { it.module }
        assertEquals(listOf("0E", "0E", "28", "28"), modules)
    }

    @Test
    fun rememberedClassUsedAtStart() {
        val s = BlockScheduler(
            listOf(e(1), e(2), e(3)),
            mapOf(e(1) to BlockClass.MOVING, e(2) to BlockClass.STEADY),
        )
        assertEquals(BlockClass.MOVING, s.classOf(e(1)))
        assertEquals(BlockClass.STEADY, s.classOf(e(2)))
        assertEquals(BlockClass.UNKNOWN, s.classOf(e(3)))
        // Reserved non-moving work leads (unknown, then the never-read, hence overdue, steady), then moving.
        assertEquals(listOf(e(3), e(2), e(1)), s.next(0, 1_000))
    }

    @Test
    fun nullReadDoesNotClassify() {
        val s = BlockScheduler(listOf(e(1)))
        repeat(10) { s.onRead(e(1), it * 1_000L, null) }
        assertEquals(BlockClass.UNKNOWN, s.classOf(e(1)))
        assertTrue(s.classes().isEmpty())
        // refused reads must not count toward the three unknown reads either
        s.onRead(e(1), 11_000, bytes(1))
        assertEquals(listOf(e(1)), s.next(11_001, 1_000))
    }

    @Test
    fun learningBudgetRespectsFloor() {
        // The floor term plans each round to FAST_TIER_TARGET_MS (800), leaving 200 ms of the 1 s floor as margin.
        assertEquals(300, learningBudgetMs(300, stopped = false))
        assertEquals(100, learningBudgetMs(700, stopped = false))
        assertEquals(0, learningBudgetMs(1_200, stopped = false))
        assertEquals(450, learningBudgetMs(50, stopped = true))
        assertEquals(500, learningBudgetMs(300, stopped = true))
    }

    @Test
    fun refusingUnknownBlockBacksOff() {
        val s = BlockScheduler(listOf(e(1), e(2)))
        s.onRead(e(1), 0, null)
        assertEquals(listOf(e(2)), s.next(1_000, 1_000))
        assertEquals(listOf(e(2)), s.next(29_999, 1_000))
        assertEquals(listOf(e(2), e(1)), s.next(30_000, 1_000).sortedBy { if (it == e(2)) 0 else 1 })
    }

    @Test
    fun threeNullsBackOffFiveMinutes() {
        val s = BlockScheduler(listOf(e(1)))
        s.onRead(e(1), 0, null); s.onRead(e(1), 30_000, null); s.onRead(e(1), 60_000, null)
        assertEquals(emptyList<BlockId>(), s.next(60_000 + 299_999, 1_000))
        assertEquals(listOf(e(1)), s.next(60_000 + 300_000, 1_000))
    }

    @Test
    fun successResetsNullBackoff() {
        val s = BlockScheduler(listOf(e(1)))
        s.onRead(e(1), 0, null); s.onRead(e(1), 30_000, null); s.onRead(e(1), 60_000, null)
        s.onRead(e(1), 400_000, bytes(1))
        assertEquals(listOf(e(1)), s.next(400_001, 1_000))
        s.onRead(e(1), 400_001, null)
        assertEquals(emptyList<BlockId>(), s.next(400_002 + 100, 1_000)) // one null: 30 s, not 5 min
        assertEquals(listOf(e(1)), s.next(400_001 + 30_000, 1_000))
    }

    /** Runs [s] for [durationMs]: a batch every [stepMs] with [budgetMs], every chosen block read; returns reads per block. */
    private fun drive(s: BlockScheduler, durationMs: Long, stepMs: Long, budgetMs: Long, data: (BlockId, Long) -> ByteArray?): Map<BlockId, Int> {
        val reads = HashMap<BlockId, Int>()
        var t = 0L
        while (t < durationMs) {
            for (id in s.next(t, budgetMs)) {
                s.onRead(id, t, data(id, t))
                reads[id] = (reads[id] ?: 0) + 1
            }
            t += stepMs
        }
        return reads
    }

    @Test
    fun nonMovingNotStarvedWhenManyMoving() {
        val moving = (1..40).map { e(it) }
        val unknown = (101..110).map { e(it) }
        val changing = { id: BlockId, t: Long -> if (id in moving) bytes(t.toInt() and 0xFF, (t shr 8).toInt()) else bytes(7) }
        // Budget for 8 reads per batch, a batch every 500 ms: 40 moving blocks want 80 reads a second.
        val s = BlockScheduler(moving + unknown, moving.associateWith { BlockClass.MOVING })
        val reads = drive(s, 60_000, 500, 400, changing)
        unknown.forEach { assertTrue((reads[it] ?: 0) >= 3, "$it read ${reads[it]} times") }
        moving.forEach { assertTrue((reads[it] ?: 0) >= 15, "$it read ${reads[it]} times") }
        // Constant bytes: classification finished despite the load.
        unknown.forEach { assertEquals(BlockClass.STEADY, s.classOf(it)) }

        // One read per batch (a small moving budget): every 4th read is non-moving work.
        val one = BlockScheduler(moving + unknown, moving.associateWith { BlockClass.MOVING })
        val oneReads = drive(one, 60_000, 100, 50, changing)
        unknown.forEach { assertEquals(BlockClass.STEADY, one.classOf(it), "$it after ${oneReads[it]} reads") }
        // ...and moving blocks keep most of the reads.
        assertTrue(moving.sumOf { oneReads[it] ?: 0 } >= 400, "moving reads ${moving.sumOf { oneReads[it] ?: 0 }} of 600")
    }

    @Test
    fun steadyAndRefusedMovingRetriedUnderLoad() {
        val moving = (1..40).map { e(it) }
        val refused = e(200)
        val steady = e(300)
        val remembered = (moving + refused).associateWith { BlockClass.MOVING } + (steady to BlockClass.STEADY)
        val s = BlockScheduler(moving + refused + steady, remembered)
        val reads = drive(s, 65_000, 500, 400) { id, t -> if (id == refused) null else if (id == steady) bytes(1) else bytes(t.toInt() and 0xFF) }
        assertEquals(3, reads[refused], "refused moving block: at 0, 30 s, 60 s")
        assertEquals(3, reads[steady], "steady block: at 0, 30 s, 60 s")
    }

    @Test
    fun unknownFinishesClassifyingQuickly() {
        val s = BlockScheduler(listOf(e(1)))
        repeat(3) { s.onRead(e(1), it * 1_000L, bytes(7)) }
        assertEquals(BlockClass.UNKNOWN, s.classOf(e(1)))
        assertEquals(emptyList<BlockId>(), s.next(2_500, 1_000))
        assertEquals(listOf(e(1)), s.next(3_000, 1_000))
    }

    @Test
    fun priorityBlocksNeverScheduledByNext() {
        val s = BlockScheduler(listOf(e(1), e(0x2301), v(0x4004)), priority = HondaBlocks.priority)
        assertEquals(listOf(e(1)), s.next(0, 1_000))
        s.onRead(e(0x2301), 0, bytes(1))
        assertEquals(emptyMap<BlockId, BlockClass>(), s.classes())
    }

    @Test
    fun neverChangedStartRareAndReadEveryTenMinutes() {
        val rare = e(0x2300)
        val s = BlockScheduler(listOf(rare))
        assertEquals(BlockClass.RARE, s.classOf(rare))
        assertEquals(listOf(rare), s.next(0, 1_000))
        s.onRead(rare, 0, bytes(7))
        assertEquals(emptyList<BlockId>(), s.next(300_000, 1_000))
        assertEquals(listOf(rare), s.next(BlockScheduler.RARE_EVERY_MS, 1_000))
        // Unchanged bytes keep it RARE (never STEADY).
        repeat(5) { s.onRead(rare, (it + 1) * BlockScheduler.RARE_EVERY_MS, bytes(7)) }
        assertEquals(BlockClass.RARE, s.classOf(rare))
        assertEquals(mapOf(rare to BlockClass.RARE), s.classes())
    }

    @Test
    fun rareBlockThatChangesBecomesMoving() {
        val rare = v(0x4000)
        val s = BlockScheduler(listOf(rare))
        s.onRead(rare, 0, bytes(1))
        s.onRead(rare, BlockScheduler.RARE_EVERY_MS, bytes(2))
        assertEquals(BlockClass.MOVING, s.classOf(rare))
        assertEquals(listOf(rare), s.next(BlockScheduler.RARE_EVERY_MS + 1_000, 1_000))
    }

    @Test
    fun rememberedMovingOverridesRare() {
        val a = e(0x2300)
        val b = e(0x2311)
        val s = BlockScheduler(listOf(a, b), mapOf(a to BlockClass.MOVING, b to BlockClass.STEADY))
        assertEquals(BlockClass.MOVING, s.classOf(a))
        assertEquals(BlockClass.RARE, s.classOf(b))
    }

    @Test
    fun dueOldestFirstEverySecond() {
        val (a, b, c) = HondaBlocks.priority
        val p = PriorityBlocks(HondaBlocks.priority)
        assertEquals(listOf(a, b, c), p.due(0))
        p.onRead(b, 0, ok = true)
        p.onRead(a, 100, ok = true)
        assertEquals(listOf(c), p.due(500))
        p.onRead(c, 500, ok = true)
        assertEquals(listOf(b), p.due(1_000))
        assertEquals(listOf(b, a, c), p.due(PriorityBlocks.PRIORITY_EVERY_MS + 500))
    }

    @Test
    fun oneMissRetriedNextSecond() {
        val id = HondaBlocks.priority.first()
        val p = PriorityBlocks(listOf(id))
        p.onRead(id, 0, ok = false)
        assertEquals(emptyList<BlockId>(), p.due(999))
        assertEquals(listOf(id), p.due(1_000))
    }

    @Test
    fun threeMissesWaitFiveSeconds() {
        val id = HondaBlocks.priority.first()
        val p = PriorityBlocks(listOf(id))
        p.onRead(id, 0, ok = false); p.onRead(id, 1_000, ok = false); p.onRead(id, 2_000, ok = false)
        assertEquals(emptyList<BlockId>(), p.due(2_000 + 4_999))
        assertEquals(listOf(id), p.due(2_000 + PriorityBlocks.PRIORITY_BACKOFF_MS))
        p.onRead(id, 7_000, ok = false)
        assertEquals(emptyList<BlockId>(), p.due(8_000))
        assertEquals(listOf(id), p.due(12_000))
    }

    @Test
    fun successResetsMisses() {
        val id = HondaBlocks.priority.first()
        val p = PriorityBlocks(listOf(id))
        p.onRead(id, 0, ok = false); p.onRead(id, 1_000, ok = false); p.onRead(id, 2_000, ok = false)
        p.onRead(id, 7_000, ok = true)
        p.onRead(id, 8_000, ok = false)
        assertEquals(listOf(id), p.due(9_000)) // one miss after a success: next second, not 5 s
    }

    @Test
    fun dueAtOnceThenEveryMinute() {
        val o = OdometerTimer()
        assertTrue(o.due(0))
        o.onRead(0, ok = true)
        assertFalse(o.due(59_999))
        assertTrue(o.due(OdometerTimer.ODOMETER_EVERY_MS))
        o.onRead(60_000, ok = false) // one miss: still every minute
        assertFalse(o.due(119_999))
        assertTrue(o.due(120_000))
    }

    @Test
    fun threeMissesBackOffFiveMinutes() {
        val o = OdometerTimer()
        o.onRead(0, ok = false); o.onRead(60_000, ok = false); o.onRead(120_000, ok = false)
        assertFalse(o.due(180_000))
        assertFalse(o.due(120_000 + 299_999))
        assertTrue(o.due(120_000 + OdometerTimer.ODOMETER_BACKOFF_MS))
        o.onRead(420_000, ok = true)
        assertTrue(o.due(480_000)) // a success resets: every minute again
    }
}
