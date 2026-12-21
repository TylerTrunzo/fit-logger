package com.fitlogger.app.scan

import com.fitlogger.app.ServiceState
import com.fitlogger.app.auto.Trigger
import com.fitlogger.app.data.ScanRunEntity
import com.fitlogger.obd.record.RecorderStatus
import com.fitlogger.obd.scan.ScanKind
import com.fitlogger.obd.scan.ScanStatus
import com.fitlogger.obd.scan.ScanStep
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScanServiceLogicTest {
    @Test
    fun scanPausedByMovingStartsTrip() {
        assertEquals(ScanAction.ReleaseAndStartTrip, ScanServiceLogic.onStatus(ScanStatus.Paused("moving")))
    }

    @Test
    fun finishedReleasesAndProbes() {
        assertEquals(ScanAction.ReleaseAndProbe, ScanServiceLogic.onStatus(ScanStatus.Finished))
    }

    @Test
    fun noAnswerReleasesWithoutTripStart() {
        val a = ScanServiceLogic.onStatus(ScanStatus.Paused("no_answer"))
        assertEquals(ScanAction.ReleaseAndProbe, a)
        assertNotEquals(ScanAction.ReleaseAndStartTrip, a)
    }

    @Test
    fun everyEndButEngineOffAndMovingProbes() {
        assertEquals(ScanAction.ReleaseAndStartTrip, ScanServiceLogic.afterEnd(ScanStatus.Paused("moving")))
        assertEquals(ScanAction.Release, ScanServiceLogic.afterEnd(ScanStatus.Paused("engine_off")))
        for (last in listOf(
            ScanStatus.Finished, ScanStatus.Paused("no_answer"), ScanStatus.Paused("stopped"),
            ScanStatus.Progress(ScanStep.ENGINE, "0E", 200, 66_560), // stopped by the owner or failed mid-run
            null, // stopped or failed before any status
        )) {
            assertEquals(ScanAction.ReleaseAndProbe, ScanServiceLogic.afterEnd(last), "$last")
        }
    }

    @Test
    fun scanEndedTriggerProbesOnlyForARunThatStartedAndIsCurrent() {
        assertEquals(Trigger.ScanEnded(probe = true), ScanServiceLogic.scanEndedTrigger(started = true, current = true, last = ScanStatus.Finished))
        assertEquals(Trigger.ScanEnded(probe = true), ScanServiceLogic.scanEndedTrigger(started = true, current = true, last = null))
        assertEquals(Trigger.ScanEnded(probe = false), ScanServiceLogic.scanEndedTrigger(started = true, current = true, last = ScanStatus.Paused("engine_off")))
        // moving starts trip logging itself
        assertEquals(Trigger.ScanEnded(probe = false), ScanServiceLogic.scanEndedTrigger(started = true, current = true, last = ScanStatus.Paused("moving")))
        assertEquals(Trigger.ScanEnded(probe = false), ScanServiceLogic.scanEndedTrigger(started = true, current = false, last = ScanStatus.Finished))
        // refused before the scan ran (capture running, no adapter)
        assertEquals(Trigger.ScanEnded(probe = false), ScanServiceLogic.scanEndedTrigger(started = false, current = true, last = null))
    }

    @Test
    fun refusedScanAfterStoppingTripProbes() {
        // E.g. no adapter address, found only after trip logging was already stopped for the scan.
        assertEquals(
            Trigger.ScanEnded(probe = true),
            ScanServiceLogic.scanEndedTrigger(started = false, current = true, last = null, stoppedTrip = true),
        )
        // A newer run took over: it hands the car back itself.
        assertEquals(
            Trigger.ScanEnded(probe = false),
            ScanServiceLogic.scanEndedTrigger(started = false, current = false, last = null, stoppedTrip = true),
        )
        // A scan that ran ends as before, whether or not it had stopped trip logging first.
        assertEquals(
            Trigger.ScanEnded(probe = false),
            ScanServiceLogic.scanEndedTrigger(started = true, current = true, last = ScanStatus.Paused("engine_off"), stoppedTrip = true),
        )
    }

    @Test
    fun pauseTexts() {
        assertEquals("The car stopped answering for a moment — tap Resume scan", ScanServiceLogic.pauseText("no_answer"))
        assertEquals("the car moved", ScanServiceLogic.pauseText("moving"))
        assertEquals("the engine is not running", ScanServiceLogic.pauseText("engine_off"))
        assertEquals("The adapter did not accept a setting — tap Resume scan", ScanServiceLogic.pauseText("adapter_error"))
        assertEquals(ScanAction.ReleaseAndProbe, ScanServiceLogic.onStatus(ScanStatus.Paused("adapter_error")))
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

    private fun run(id: Long, status: String, kind: String?) =
        ScanRunEntity(id, startedMs = id * 1_000, finishedMs = null, appVersion = "0.4.0", adapterId = null, vin = null, status = status, pauseReason = null, kind = kind)

    @Test
    fun nullKindIsStandard() {
        assertEquals(ScanKind.STANDARD, ScanKind.of(null))
        assertEquals(ScanKind.STANDARD, ScanKind.of("standard"))
        assertEquals(ScanKind.CLUSTER_FULL, ScanKind.of("cluster_full"))
        assertEquals("cluster_full", ScanKind.CLUSTER_FULL.dbName)

        // The owner's finished v0.3.0 scan (kind null): the standard run shown and saved, never resumed as a cluster run.
        val owners = run(1, "done", null)
        assertEquals(owners, ScanServiceLogic.latestOfKind(listOf(owners), ScanKind.STANDARD))
        assertEquals(null, ScanServiceLogic.latestOfKind(listOf(owners), ScanKind.CLUSTER_FULL))
        assertEquals(null, ScanServiceLogic.runToResume(listOf(owners), ScanKind.STANDARD))
        assertEquals(null, ScanServiceLogic.runToResume(listOf(owners), ScanKind.CLUSTER_FULL))

        // An unfinished v0.3.0 run resumes as the standard scan only.
        val paused = run(1, "paused", null)
        assertEquals(paused, ScanServiceLogic.runToResume(listOf(paused), ScanKind.STANDARD))
        assertEquals(null, ScanServiceLogic.runToResume(listOf(paused), ScanKind.CLUSTER_FULL))
    }

    @Test
    fun latestUnfinishedRunPerKind() {
        val owners = run(1, "done", null)
        val cluster = run(2, "paused", "cluster_full")
        val standard = run(3, "stopped", "standard")
        // in any order: the newest unfinished run of the requested kind
        for (runs in listOf(listOf(owners, cluster, standard), listOf(standard, cluster, owners))) {
            assertEquals(standard, ScanServiceLogic.runToResume(runs, ScanKind.STANDARD))
            assertEquals(cluster, ScanServiceLogic.runToResume(runs, ScanKind.CLUSTER_FULL))
            assertEquals(standard, ScanServiceLogic.latestOfKind(runs, ScanKind.STANDARD))
            assertEquals(cluster, ScanServiceLogic.latestOfKind(runs, ScanKind.CLUSTER_FULL))
        }
        // a finished cluster run is not resumed; an older unfinished one of that kind is, a killed "running" one too
        val doneCluster = run(4, "done", "cluster_full")
        val left = run(5, "running", "standard")
        val runs = listOf(owners, cluster, standard, doneCluster, left)
        assertEquals(cluster, ScanServiceLogic.runToResume(runs, ScanKind.CLUSTER_FULL))
        assertEquals(doneCluster, ScanServiceLogic.latestOfKind(runs, ScanKind.CLUSTER_FULL))
        assertEquals(left, ScanServiceLogic.runToResume(runs, ScanKind.STANDARD))
        // nothing to resume: a new run
        assertEquals(null, ScanServiceLogic.runToResume(listOf(owners, doneCluster), ScanKind.CLUSTER_FULL))
        assertEquals(null, ScanServiceLogic.runToResume(emptyList(), ScanKind.STANDARD))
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
