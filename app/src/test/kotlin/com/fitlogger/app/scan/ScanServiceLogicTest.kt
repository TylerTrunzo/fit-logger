package com.fitlogger.app.scan

import com.fitlogger.app.ServiceState
import com.fitlogger.app.data.ScanRunEntity
import com.fitlogger.obd.record.RecorderStatus
import com.fitlogger.obd.scan.ScanStatus
import com.fitlogger.obd.scan.ScanStep
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScanServiceLogicTest {
    @Test
    fun scanPausedByMovingStartsTrip() {
        assertEquals(ScanAction.ReleaseAndStartTrip, ScanServiceLogic.onStatus(ScanStatus.Paused("moving")))
    }

    @Test
    fun finishedReleases() {
        assertEquals(ScanAction.Release, ScanServiceLogic.onStatus(ScanStatus.Finished))
    }

    @Test
    fun engineOffReleases() {
        assertEquals(ScanAction.Release, ScanServiceLogic.onStatus(ScanStatus.Paused("engine_off")))
    }

    @Test
    fun progressContinues() {
        assertEquals(ScanAction.Continue, ScanServiceLogic.onStatus(ScanStatus.Progress(ScanStep.ENGINE, "0E", 200, 66_560)))
    }

    @Test
    fun runEndForEachWayAScanEnds() {
        assertEquals(RunEnd("done", null, "done"), ScanServiceLogic.endOf(ScanStatus.Finished, error = null))
        assertEquals(RunEnd("paused", "moving", "moving"), ScanServiceLogic.endOf(ScanStatus.Paused("moving"), error = null))
        assertEquals(RunEnd("paused", "engine_off", "engine_off"), ScanServiceLogic.endOf(ScanStatus.Paused("engine_off"), error = null))
        // Stopped by the owner (the flow was cancelled after some progress, or before any status).
        assertEquals(RunEnd("stopped", null, "stopped"), ScanServiceLogic.endOf(ScanStatus.Progress(ScanStep.DISCOVER, "00", 1, 256), error = null))
        assertEquals(RunEnd("stopped", null, "stopped"), ScanServiceLogic.endOf(null, error = null))
        // A lost link or another failure: resumable like a stop, the reason in the event.
        assertEquals(RunEnd("stopped", null, "error: link lost"), ScanServiceLogic.endOf(null, error = "link lost"))
    }

    @Test
    fun captureRunningRefusesScan() {
        assertTrue(ScanServiceLogic.tripConflict(ServiceState(), captureRunning = true) is TripConflict.Refuse)
        assertTrue(
            ScanServiceLogic.tripConflict(ServiceState(probing = true), captureRunning = true) is TripConflict.Refuse,
            "the capture refuses even when trip logging would be stopped",
        )
    }

    @Test
    fun tripRecordingIsStoppedBeforeScan() {
        listOf(
            ServiceState(recorder = RecorderStatus.Recording(0, 1.0, emptyMap(), emptyList())),
            ServiceState(recorder = RecorderStatus.Waiting(0)),
            ServiceState(recorder = RecorderStatus.Connecting),
            ServiceState(probing = true),
            // Reconnecting after a link loss: probing again with the last connection ended.
            ServiceState(probing = true, recorder = RecorderStatus.Ended("link_lost")),
        ).forEach {
            assertEquals(TripConflict.StopTrip, ScanServiceLogic.tripConflict(it, captureRunning = false), "$it")
        }
    }

    @Test
    fun idleTripLoggingIsFree() {
        assertEquals(TripConflict.Free, ScanServiceLogic.tripConflict(ServiceState(), captureRunning = false))
        assertEquals(TripConflict.Free, ScanServiceLogic.tripConflict(ServiceState(recorder = RecorderStatus.Ended("stopped")), captureRunning = false))
    }

    @Test
    fun resumesAnyUnfinishedLatestRun() {
        fun run(status: String) = ScanRunEntity(1, 0, null, "0.3.0", null, null, status, null)
        assertFalse(ScanServiceLogic.resumable(null))
        assertFalse(ScanServiceLogic.resumable(run("done")))
        assertTrue(ScanServiceLogic.resumable(run("paused")))
        assertTrue(ScanServiceLogic.resumable(run("stopped")))
        // Left "running" by a killed process: nothing runs it now, so it is resumed too.
        assertTrue(ScanServiceLogic.resumable(run("running")))
    }
}
