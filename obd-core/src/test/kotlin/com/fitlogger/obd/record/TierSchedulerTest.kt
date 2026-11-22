package com.fitlogger.obd.record

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TierSchedulerTest {
    // 0x0C, 0x0D FAST; 0x06, 0x67 MEDIUM; 0x2F, 0x33 SLOW
    private val all = listOf(0x33, 0x67, 0x0D, 0x2F, 0x06, 0x0C)

    @Test fun firstCallReturnsAll() =
        assertEquals(listOf(0x0C, 0x0D, 0x06, 0x67, 0x2F, 0x33), TierScheduler(all).due(0))

    @Test fun fastEveryCall() {
        val s = TierScheduler(all)
        assertEquals(listOf(0x0C, 0x0D, 0x06, 0x67, 0x2F, 0x33), s.due(0))
        assertEquals(listOf(0x0C, 0x0D), s.due(100))
        assertEquals(listOf(0x0C, 0x0D), s.due(200))
        assertEquals(listOf(0x0C, 0x0D), s.due(999))
        assertEquals(listOf(0x0C, 0x0D, 0x06, 0x67), s.due(1000))
    }

    @Test fun slowAt15s() {
        val s = TierScheduler(all)
        assertEquals(true, 0x2F in s.due(0))
        assertEquals(false, 0x2F in s.due(14999))
        assertEquals(true, 0x2F in s.due(15000))
        assertEquals(false, 0x2F in s.due(16000))
    }

    @Test fun orderIsFastMediumSlow() =
        assertEquals(listOf(0x0C, 0x0D, 0x06, 0x67, 0x2F, 0x33), TierScheduler(listOf(0x33, 0x2F, 0x67, 0x06, 0x0D, 0x0C)).due(5))
}
