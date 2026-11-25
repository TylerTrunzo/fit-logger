package com.fitlogger.app.auto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutoStartHelpersTest {
    private val ms = 1_000_000L // nanos per ms
    private val now = 100_000L * 60_000L * ms
    private val maxAge = 10 * 60_000L

    @Test fun enterAndExitInOneBatchActsOnlyOnTheNewest() {
        // Delivered out of order: enter at -60 s, exit at -10 s → only the exit (no 15 min probe left running).
        val batch = listOf(VehicleTransition(now - 10_000 * ms, enter = false), VehicleTransition(now - 60_000 * ms, enter = true))
        assertEquals(Trigger.InVehicleExit, newestVehicleTrigger(batch, now, maxAge))
        val batch2 = listOf(VehicleTransition(now - 60_000 * ms, enter = false), VehicleTransition(now - 10_000 * ms, enter = true))
        assertEquals(Trigger.InVehicleEnter, newestVehicleTrigger(batch2, now, maxAge))
    }

    @Test fun replayedThreeMinuteOldEventIsIgnored() {
        assertEquals(2 * 60_000L, MAX_EVENT_AGE_MS)
        assertNull(newestVehicleTrigger(listOf(VehicleTransition(now - 3 * 60_000 * ms, enter = true)), now, MAX_EVENT_AGE_MS))
        assertEquals(
            Trigger.InVehicleEnter,
            newestVehicleTrigger(listOf(VehicleTransition(now - 60_000 * ms, enter = true)), now, MAX_EVENT_AGE_MS),
        )
    }

    @Test fun staleOrEmptyBatchesAreIgnored() {
        assertNull(newestVehicleTrigger(emptyList(), now, maxAge))
        assertNull(newestVehicleTrigger(listOf(VehicleTransition(now - (maxAge + 1) * ms, enter = true)), now, maxAge))
        // Stale events are dropped first, then the newest fresh one wins.
        val mixed = listOf(VehicleTransition(now - 30_000 * ms, enter = true), VehicleTransition(now - (maxAge + 5) * ms, enter = false))
        assertEquals(Trigger.InVehicleEnter, newestVehicleTrigger(mixed, now, maxAge))
    }

    @Test fun blockedNoteOnlyWhenTheReasonChangesOrHourly() {
        val h = 60 * 60_000L
        assertTrue(shouldNoteBlock(prevReason = null, prevNoteMs = null, reason = "A", nowMs = 0))
        assertFalse(shouldNoteBlock(prevReason = "A", prevNoteMs = 0, reason = "A", nowMs = 15 * 60_000L))
        assertFalse(shouldNoteBlock(prevReason = "A", prevNoteMs = 0, reason = "A", nowMs = h - 1))
        assertTrue(shouldNoteBlock(prevReason = "A", prevNoteMs = 0, reason = "A", nowMs = h))
        assertTrue(shouldNoteBlock(prevReason = "A", prevNoteMs = 0, reason = "B", nowMs = 60_000))
        assertTrue(shouldNoteBlock(prevReason = "A", prevNoteMs = null, reason = "A", nowMs = 60_000))
    }
}
