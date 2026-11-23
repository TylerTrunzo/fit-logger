package com.fitlogger.obd.honda

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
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
        assertEquals(listOf(e(1), e(2)), s.next(34_000, 1_000))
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
        // moving first, then unknown, then (never-read, hence overdue) steady
        assertEquals(listOf(e(1), e(3), e(2)), s.next(0, 1_000))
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

    @Test
    fun unknownFinishesClassifyingQuickly() {
        val s = BlockScheduler(listOf(e(1)))
        repeat(3) { s.onRead(e(1), it * 1_000L, bytes(7)) }
        assertEquals(BlockClass.UNKNOWN, s.classOf(e(1)))
        assertEquals(emptyList<BlockId>(), s.next(2_500, 1_000))
        assertEquals(listOf(e(1)), s.next(3_000, 1_000))
    }
}
