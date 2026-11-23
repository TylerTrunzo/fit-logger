package com.fitlogger.app

import com.fitlogger.obd.record.RecorderStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TripServiceLogicTest {
    @Test
    fun zeroWindowIsSingleAttempt() {
        val w = ProbeWindow(1_000, 0, 20_000)
        assertNull(w.nextDelay(1_500, 1_000))
    }

    @Test
    fun attemptsEveryIntervalUntilWindowPasses() {
        val w = ProbeWindow(0, 60_000, 20_000)
        assertEquals(17_000L, w.nextDelay(3_000, 0)) // attempt 0 took 3 s
        assertEquals(0L, w.nextDelay(45_000, 20_000)) // attempt took longer than the interval: go now
        assertEquals(20_000L, w.nextDelay(40_000, 40_000)) // attempt at 60 s is still inside the window
        assertNull(w.nextDelay(61_000, 60_000))
    }

    @Test
    fun reconnectWindowGivesSixAttempts() {
        val w = ProbeWindow(0, 30_000, 5_000)
        var last = 0L
        var attempts = 0
        while (true) {
            val d = w.nextDelay(last, last) ?: break
            last += d
            attempts++
        }
        assertEquals(6, attempts) // 5, 10, ..., 30 s after the loss
    }

    @Test
    fun extendMovesDeadlineButNotAfterClose() {
        val w = ProbeWindow(0, 0, 20_000)
        assertTrue(w.extend(0, 600_000, 20_000))
        assertEquals(20_000L, w.nextDelay(0, 0))
        val closed = ProbeWindow(0, 0, 20_000)
        assertNull(closed.nextDelay(0, 0))
        assertFalse(closed.extend(0, 600_000, 20_000))
    }

    @Test
    fun recordingText() {
        val now = 10_000_000L
        val st = ServiceState(recorder = RecorderStatus.Recording(now - 14 * 60_000 - 5_000, 112.4, emptyMap(), emptyList()))
        assertEquals(NotificationContent("Recording — 14 min, 112 values/s", connected = true), notificationContent(st, now))
    }

    @Test
    fun otherTexts() {
        assertEquals("Looking for adapter", notificationContent(ServiceState(probing = true), 0).text)
        assertEquals("Waiting for engine", notificationContent(ServiceState(recorder = RecorderStatus.Waiting(0)), 0).text)
        assertTrue(notificationContent(ServiceState(recorder = RecorderStatus.Connecting), 0).connected)
        val paused = notificationContent(ServiceState(paused = true, recorder = RecorderStatus.Ended("paused")), 0)
        assertEquals(NotificationContent("Paused", connected = false), paused)
    }

    @Test
    fun firstStartTriesLocationThenBluetoothOnly() {
        assertEquals(listOf(BT or LOC, BT), foregroundMasksToTry(null, fineLocationGranted = true, BT, LOC))
        assertEquals(listOf(BT), foregroundMasksToTry(null, fineLocationGranted = false, BT, LOC))
    }

    @Test
    fun runningServiceReassertsItsMaskAndNeverNarrows() {
        assertEquals(listOf(BT or LOC), foregroundMasksToTry(BT or LOC, fineLocationGranted = true, BT, LOC))
        // Even if location was revoked meanwhile, only the current mask is tried; a failure keeps it.
        assertEquals(listOf(BT or LOC), foregroundMasksToTry(BT or LOC, fineLocationGranted = false, BT, LOC))
        assertEquals(listOf(BT), foregroundMasksToTry(BT, fineLocationGranted = true, BT, LOC))
    }

    private companion object {
        const val BT = 0x10
        const val LOC = 0x08
    }

    @Test
    fun watchEndStopsOnlyWhenWaiting() {
        assertTrue(shouldStopForWatchEnd(RecorderStatus.Waiting(0L), openTrip = false))
        assertFalse(shouldStopForWatchEnd(RecorderStatus.Recording(0L, 0.0, emptyMap(), emptyList()), openTrip = true))
        assertFalse(shouldStopForWatchEnd(RecorderStatus.Waiting(0L), openTrip = true))
        assertFalse(shouldStopForWatchEnd(null, openTrip = false))
    }
}
