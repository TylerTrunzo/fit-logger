package com.fitlogger.app.scan

import com.fitlogger.app.ServiceState
import com.fitlogger.app.data.ScanRunEntity
import com.fitlogger.obd.record.RecorderStatus
import com.fitlogger.obd.scan.ScanStatus

/** What [ScanService] does after a runner status. */
sealed interface ScanAction {
    /** The scan goes on. */
    data object Continue : ScanAction

    /** The car moved: release the link, then ask TripService to start so the drive is recorded. */
    data object ReleaseAndStartTrip : ScanAction

    /** The scan finished or paused for another reason: release the link. */
    data object Release : ScanAction
}

/** How a run ends: its `scan_run.status`, its `pauseReason` and the detail of the `scan_stopped` event. */
data class RunEnd(val status: String, val pauseReason: String?, val eventDetail: String)

/** Whether trip logging lets a scan have the adapter. */
sealed interface TripConflict {
    data object Free : TripConflict

    /** TripService has a session (probing, waiting for the engine or recording): stop it, then scan. */
    data object StopTrip : TripConflict

    data class Refuse(val reason: String) : TripConflict
}

object ScanServiceLogic {
    const val RUNNING = "running"
    const val PAUSED = "paused"
    const val STOPPED = "stopped"
    const val DONE = "done"
    const val MOVING = "moving"

    fun onStatus(s: ScanStatus): ScanAction = when (s) {
        is ScanStatus.Progress -> ScanAction.Continue
        is ScanStatus.Paused -> if (s.reason == MOVING) ScanAction.ReleaseAndStartTrip else ScanAction.Release
        ScanStatus.Finished -> ScanAction.Release
    }

    /**
     * [last] is the last status the runner emitted (null if none); [error] is why the run failed, or null. A run that
     * ended without Paused / Finished was stopped by the owner (the flow was cancelled) or failed: both are resumable.
     */
    fun endOf(last: ScanStatus?, error: String?): RunEnd = when {
        last is ScanStatus.Paused -> RunEnd(PAUSED, last.reason, last.reason)
        last == ScanStatus.Finished -> RunEnd(DONE, null, DONE)
        error != null -> RunEnd(STOPPED, null, "error: $error")
        else -> RunEnd(STOPPED, null, STOPPED)
    }

    /**
     * Only a diagnostic capture refuses the scan. A TripService session of any kind (probing, waiting for the engine,
     * recording) is stopped first: the scan pauses trip logging while it runs (design §6), an open trip closes as
     * `stopped` and the `scan_started` event explains the gap.
     */
    fun tripConflict(trip: ServiceState, captureRunning: Boolean): TripConflict = when {
        captureRunning -> TripConflict.Refuse("Diagnostic capture is running. Stop it first.")
        trip.probing || trip.recorder.let { it != null && it !is RecorderStatus.Ended } -> TripConflict.StopTrip
        else -> TripConflict.Free
    }

    /**
     * A start resumes the latest run unless it is done. A run still marked running was left by a killed process (the
     * caller only asks while no scan runs), so it is resumed too.
     */
    fun resumable(latest: ScanRunEntity?): Boolean = latest != null && latest.status != DONE
}
