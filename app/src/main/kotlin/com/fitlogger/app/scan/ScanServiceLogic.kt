package com.fitlogger.app.scan

import com.fitlogger.app.ServiceState
import com.fitlogger.app.auto.Trigger
import com.fitlogger.app.data.ScanRunEntity
import com.fitlogger.obd.record.RecorderStatus
import com.fitlogger.obd.scan.ScanKind
import com.fitlogger.obd.scan.ScanRunner
import com.fitlogger.obd.scan.ScanStatus

/** What [ScanService] does after a runner status. */
sealed interface ScanAction {
    /** The scan goes on. */
    data object Continue : ScanAction

    /** The car moved: release the link, then ask TripService to start so the drive is recorded. */
    data object ReleaseAndStartTrip : ScanAction

    /** The engine stopped: release the link and start nothing. */
    data object Release : ScanAction

    /**
     * Any other end (finished, stopped, failed, or the car stopped answering): release the link, start no trip, and
     * ask TripService for a normal probe so a running engine is logged once the scan lets go.
     */
    data object ReleaseAndProbe : ScanAction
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
    const val ENGINE_OFF = "engine_off"
    const val NO_ANSWER = "no_answer"
    const val ADAPTER_ERROR = ScanRunner.ADAPTER_ERROR

    /** Only a real speed (`moving`) starts a trip; `engine_off` starts nothing; every other end probes. */
    fun onStatus(s: ScanStatus): ScanAction = when (s) {
        is ScanStatus.Progress -> ScanAction.Continue
        is ScanStatus.Paused -> when (s.reason) {
            MOVING -> ScanAction.ReleaseAndStartTrip
            ENGINE_OFF -> ScanAction.Release
            else -> ScanAction.ReleaseAndProbe // no_answer, adapter_error, stopped
        }
        ScanStatus.Finished -> ScanAction.ReleaseAndProbe
    }

    /** What to do once a run has ended with [last] as its last status (null or Progress: stopped or failed). */
    fun afterEnd(last: ScanStatus?): ScanAction =
        last?.let(::onStatus)?.takeUnless { it == ScanAction.Continue } ?: ScanAction.ReleaseAndProbe

    /**
     * The policy trigger for the end of a run, which must still be the [current] one to ask for a probe. A scan that
     * really ran ([started]: it had told the policy [Trigger.ScanStarted]) probes when [afterEnd] says so; a scan
     * refused before it ran probes only when it had already stopped trip logging ([stoppedTrip]), so logging resumes.
     */
    fun scanEndedTrigger(started: Boolean, current: Boolean, last: ScanStatus?, stoppedTrip: Boolean = false): Trigger =
        Trigger.ScanEnded(
            probe = current && if (started) afterEnd(last) == ScanAction.ReleaseAndProbe else stoppedTrip,
        )

    /** Why a run paused, as the scan screen and the notification show it. */
    fun pauseText(reason: String): String = when (reason) {
        MOVING -> "the car moved"
        ENGINE_OFF -> "the engine is not running"
        NO_ANSWER -> "The car stopped answering for a moment — tap Resume scan"
        ADAPTER_ERROR -> "The adapter did not accept a setting — tap Resume scan"
        STOPPED -> "stopped"
        else -> reason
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

    /** Newest first, as `scan_run` is listed: latest start, then the higher id. */
    private val NEWEST_FIRST = compareByDescending<ScanRunEntity> { it.startedMs }.thenByDescending { it.id }

    /** The newest run of [kind] in [runs] (any order), finished or not; a null `kind` is [ScanKind.STANDARD]. */
    fun latestOfKind(runs: List<ScanRunEntity>, kind: ScanKind): ScanRunEntity? =
        runs.filter { ScanKind.of(it.kind) == kind }.minWithOrNull(NEWEST_FIRST)

    /**
     * The run a start of [kind] resumes: the newest [resumable] run of that kind in [runs] (any order), or null for a
     * new run. A run of the other kind is never resumed, so the owner's finished v0.3.0 scan (kind null) stays a
     * finished standard scan.
     */
    fun runToResume(runs: List<ScanRunEntity>, kind: ScanKind): ScanRunEntity? =
        runs.filter { ScanKind.of(it.kind) == kind && resumable(it) }.minWithOrNull(NEWEST_FIRST)
}
