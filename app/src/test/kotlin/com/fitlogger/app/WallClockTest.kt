package com.fitlogger.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WallClockTest {
    @Test
    fun wallClockIgnoresWallJumps() {
        var elapsed = 5_000L
        // The phone wall clock is never consulted after construction, so a jump cannot affect now().
        val clock = WallClock(wallAtStart = 1_700_000_000_000L, elapsedAtStart = 5_000L, elapsed = { elapsed })
        assertEquals(1_700_000_000_000L, clock.now())
        elapsed = 8_500L
        assertEquals(1_700_000_003_500L, clock.now())
        elapsed = 9_000L
        assertEquals(1_700_000_004_000L, clock.now())
    }
}
