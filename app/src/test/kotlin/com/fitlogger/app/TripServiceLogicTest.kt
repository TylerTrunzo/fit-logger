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
        val w = ProbeWindow(0, 60_000, 20_000, fastPhaseMs = 0)
        assertEquals(20_000L, w.nextDelay(3_000, 3_000)) // attempt 0 ended at 3 s
        assertEquals(17_000L, w.nextDelay(6_000, 3_000)) // asked a little after it ended
        assertEquals(0L, w.nextDelay(45_000, 20_000)) // asked late: go now
        assertEquals(20_000L, w.nextDelay(40_000, 40_000)) // attempt at 60 s is still inside the window
        assertNull(w.nextDelay(61_000, 60_000))
    }

    @Test
    fun reconnectWindowRetriesEverySecond() {
        val w = ProbeWindow(0, 30_000, 1_000)
        var last = 0L
        var attempts = 0
        while (true) {
            val d = w.nextDelay(last, last) ?: break
            assertEquals(1_000L, d)
            last += d
            attempts++
        }
        assertEquals(30, attempts) // 1, 2, ..., 30 s after the loss (instant attempts)
    }

    @Test
    fun fastPhaseOneSecondGaps() {
        val w = ProbeWindow(0, 15 * 60_000, 20_000)
        assertEquals(1_000L, w.nextDelay(0, 0))
        assertEquals(1_000L, w.nextDelay(2_500, 2_500)) // a failed attempt that took 1.5 s
        assertEquals(1_000L, w.nextDelay(90_000, 90_000))
        assertEquals(1_000L, w.nextDelay(179_999, 179_999))
    }

    @Test
    fun fastPhaseEndsAfterThreeMinutes() {
        val w = ProbeWindow(0, 15 * 60_000, 20_000)
        var last = 0L
        var fast = 0
        while (true) {
            val d = w.nextDelay(last, last) ?: break
            if (d == FAST_INTERVAL_MS) fast++ else assertEquals(20_000L, d)
            if (last >= FAST_PHASE_MS) assertEquals(20_000L, d) // parked phone: no 1 s retries after 3 min
            last += d
        }
        assertEquals(180, fast) // attempts ending at 0, 1, ..., 179 s
        assertEquals(180_000L, FAST_PHASE_MS)
        assertEquals(1_000L, FAST_INTERVAL_MS)
    }

    @Test
    fun manualStartRestartsFastPhase() {
        val w = ProbeWindow(0, 10 * 60_000, 20_000)
        assertEquals(20_000L, w.nextDelay(300_000, 300_000))
        assertTrue(w.extend(300_000, 10 * 60_000, 20_000)) // a trigger other than a manual Start: no fresh fast phase
        assertEquals(20_000L, w.nextDelay(300_000, 300_000))
        assertTrue(w.extend(300_000, 10 * 60_000, 20_000, restartFastPhase = true))
        assertEquals(1_000L, w.nextDelay(300_000, 300_000))
        assertEquals(1_000L, w.nextDelay(479_000, 479_000))
        assertEquals(20_000L, w.nextDelay(480_000, 480_000))
        assertNull(w.nextDelay(900_000, 900_000)) // deadline moved to 300 s + 10 min
    }

    @Test
    fun gapCountsFromAttemptEnd() {
        val w = ProbeWindow(0, 15 * 60_000, 20_000)
        // An attempt started at 10 s and took 6 s (a failed RFCOMM connect): the next one starts at 17 s, never sooner.
        assertEquals(1_000L, w.nextDelay(16_000, 16_000))
        assertEquals(800L, w.nextDelay(16_200, 16_000))
    }

    @Test
    fun windowStillCloses() {
        val w = ProbeWindow(0, 60_000, 20_000) // fast phase longer than the window
        assertEquals(1_000L, w.nextDelay(58_000, 58_000))
        assertNull(w.nextDelay(59_500, 59_500)) // 60.5 s is past the deadline
        assertNull(w.nextDelay(59_500, 0))
        assertFalse(w.extend(59_500, 60_000, 20_000, restartFastPhase = true))
        val single = ProbeWindow(0, 0, 20_000)
        assertNull(single.nextDelay(3_000, 3_000)) // window 0 (the 15 min fallback) stays one attempt
    }

    @Test
    fun attemptErrorIsShortReason() {
        assertEquals("adapter not answering", attemptFailureReason(java.io.IOException("read failed, socket might closed or timeout, read ret: -1")))
        assertEquals("adapter not answering", attemptFailureReason(java.io.IOException()))
        assertEquals("connection refused", attemptFailureReason(java.io.IOException("Connection refused")))
        assertEquals("Bluetooth permission missing", attemptFailureReason(SecurityException("need BLUETOOTH_CONNECT")))
    }

    @Test
    fun extendMovesDeadlineButNotAfterClose() {
        val w = ProbeWindow(0, 0, 20_000)
        assertTrue(w.extend(0, 600_000, 20_000))
        assertEquals(1_000L, w.nextDelay(0, 0)) // still inside the window's fast phase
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
        assertEquals(
            "Adapter lost – looking again",
            notificationContent(ServiceState(probing = true, lastError = ADAPTER_LOST_NOTE), 0).text,
        )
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

    @Test
    fun watchEndBeforeTripStartWins() {
        val gate = WatchEndGate()
        assertTrue(gate.tryEndWatch())
        // The recorder saw the engine just after the watch-end: the sink must not open the trip.
        assertFalse(gate.tryStartTrip())
        assertFalse(gate.tryStartTrip())
    }

    @Test
    fun tripStartBeforeWatchEndWins() {
        val gate = WatchEndGate()
        assertTrue(gate.tryStartTrip())
        // The watch-end arrived as the trip opened: it is ignored and the trip records.
        assertFalse(gate.tryEndWatch())
    }

    @Test
    fun watchEndAfterTheTripEndedWins() {
        val gate = WatchEndGate()
        assertTrue(gate.tryStartTrip())
        gate.tripEnded()
        // The post-trip watch that follows can be ended again.
        assertTrue(gate.tryEndWatch())
        assertFalse(gate.tryStartTrip())
    }

    @Test
    fun idleShowsStartOnly() {
        assertEquals(LiveControls(showStart = true, showPause = false, status = "Not logging"), liveControls(ServiceState()))
        val paused = liveControls(ServiceState(paused = true, recorder = RecorderStatus.Ended("paused")))
        assertEquals(LiveControls(showStart = true, showPause = false, status = "Paused"), paused)
    }

    @Test
    fun probingShowsStartAndConnectingTry() {
        val c = liveControls(ServiceState(probing = true, attempt = 3))
        assertEquals(LiveControls(showStart = true, showPause = false, status = "Connecting… try 3", showStop = true), c)
        assertEquals("Connecting… try 1", liveControls(ServiceState(probing = true)).status)
    }

    @Test
    fun searchingShowsStopSearching() {
        assertTrue(liveControls(ServiceState(probing = true, attempt = 3)).showStop)
        assertTrue(liveControls(ServiceState(probing = true, attempt = 3)).showStart)
        assertFalse(liveControls(ServiceState()).showStop)
        assertFalse(liveControls(ServiceState(probing = true, recorder = RecorderStatus.Waiting(0))).showStop)
        assertFalse(liveControls(ServiceState(probing = true, recorder = RecorderStatus.Connecting)).showStop)
        assertFalse(liveControls(ServiceState(probing = true, recorder = RecorderStatus.Recording(0, 1.0, emptyMap(), emptyList()))).showStop)
    }

    @Test
    fun notificationActionWhileProbing() {
        assertEquals(NotificationAction.STOP_SEARCHING, notificationContent(ServiceState(probing = true), 0).action)
        assertEquals(NotificationAction.START_NOW, notificationContent(ServiceState(), 0).action)
        assertEquals(NotificationAction.PAUSE, notificationContent(ServiceState(recorder = RecorderStatus.Waiting(0), probing = true), 0).action)
    }

    @Test
    fun failedAttemptShowsReason() {
        val c = liveControls(ServiceState(probing = true, attempt = 2, attemptError = "adapter not answering"))
        assertEquals("Connecting… try 2 — adapter not answering", c.status)
    }

    @Test
    fun connectedShowsPauseOnly() {
        val waiting = liveControls(ServiceState(probing = true, attempt = 4, recorder = RecorderStatus.Waiting(0)))
        assertEquals(LiveControls(showStart = false, showPause = true, status = "Waiting for engine"), waiting)
        assertFalse(liveControls(ServiceState(recorder = RecorderStatus.Connecting)).showStart)
        assertTrue(liveControls(ServiceState(recorder = RecorderStatus.Connecting)).showPause)
    }

    @Test
    fun recordingShowsPauseOnly() {
        val now = 10_000_000L
        val st = ServiceState(recorder = RecorderStatus.Recording(now - 90_000, 12.34, emptyMap(), emptyList()))
        assertEquals(LiveControls(showStart = false, showPause = true, status = "Recording 1 min, 12.3 values/s"), liveControls(st, now))
    }

    @Test
    fun adapterFoundSaysWhichSearchFoundIt() {
        assertEquals("attempt 1 after 2 s; search of 180 s", adapterFoundDetail(1, 2_400, 180_000, manual = false))
        assertEquals("attempt 14 after 263 s; search of 900 s", adapterFoundDetail(14, 263_000, 900_000, manual = false))
        assertEquals("attempt 1 after 1 s; single attempt (timed check)", adapterFoundDetail(1, 1_000, 0, manual = false))
        assertEquals("attempt 2 after 21 s; manual start", adapterFoundDetail(2, 21_000, 600_000, manual = true))
    }

    @Test
    fun sessionEndSaysWhyAndWhetherATripWasRecorded() {
        assertEquals(
            "watch ended (left the vehicle or car Bluetooth off); trip recorded",
            sessionEndDetail("stopped", watchEnded = true, recorderReason = null, hadTrip = true),
        )
        assertEquals("stopped; no trip", sessionEndDetail("stopped", watchEnded = false, recorderReason = null, hadTrip = false))
        assertEquals("paused; trip recorded", sessionEndDetail("paused", watchEnded = false, recorderReason = null, hadTrip = true))
        assertEquals("adapter lost; trip recorded", sessionEndDetail(null, watchEnded = false, recorderReason = "link_lost", hadTrip = true))
        assertEquals(
            "engine off too long; trip recorded",
            sessionEndDetail(null, watchEnded = false, recorderReason = "idle_disconnect", hadTrip = true),
        )
        assertEquals("no answer from the car; no trip", sessionEndDetail(null, watchEnded = false, recorderReason = "no_ecu", hadTrip = false))
        assertEquals("ended; no trip", sessionEndDetail(null, watchEnded = false, recorderReason = null, hadTrip = false))
    }

    @Test fun lowStorageAtTripStartNotifiesAndLogsTheFreeSpace() {
        val posted = ArrayList<String>()
        val events = ArrayList<com.fitlogger.obd.record.TripEvent>()
        warnIfStorageLow(5_000, { 820L * 1024 * 1024 to 1024L }, { _, m -> posted += m }, { events += it })
        assertEquals(1, posted.size)
        assertEquals(listOf(com.fitlogger.obd.record.TripEvent(5_000, "low_storage", "820 MB free")), events)
    }

    @Test fun enoughStorageAtTripStartDoesNothing() {
        var calls = 0
        warnIfStorageLow(5_000, { 5L * 1024 * 1024 * 1024 to 1024L }, { _, _ -> calls++ }, { calls++ })
        assertEquals(0, calls)
    }

    @Test fun storageCheckFailuresAreIgnoredAndDoNotStopTheEvent() {
        var events = 0
        warnIfStorageLow(5_000, { throw java.io.IOException("no") }, { _, _ -> }, { events++ })
        assertEquals(0, events)
        warnIfStorageLow(5_000, { 0L to 0L }, { _, _ -> throw SecurityException("no") }, { events++ })
        assertEquals(1, events)
        warnIfStorageLow(5_000, { 0L to 0L }, { _, _ -> }, { throw IllegalStateException("disk full") })
    }
}
