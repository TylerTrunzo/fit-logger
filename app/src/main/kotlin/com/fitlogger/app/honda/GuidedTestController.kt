package com.fitlogger.app.honda

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the guided test screen says when no step is shown (a refusal or how the last run ended). */
sealed interface GuidedNotice {
    val text: String

    /** Shown as a problem (error colour) rather than a result. */
    val isProblem: Boolean get() = this !is Complete

    data class Refused(val reason: String) : GuidedNotice {
        override val text get() = reason
    }

    data object Complete : GuidedNotice {
        override val text = "Test complete. Thank you."
    }

    /** Reached the end, but the last step was skipped: the trip summary says `partial`. */
    data object FinishedWithSkips : GuidedNotice {
        override val text = "Test finished, but the last step was skipped, so it counts as partial."
    }

    data object Moved : GuidedNotice {
        override val text = "The car moved — test stopped. Nothing was lost; you can run it again."
    }

    /** A marker was refused or could not be sent: no trip is open. */
    data object NoTrip : GuidedNotice {
        override val text = "Tap Start logging now first"
    }

    data object Stopped : GuidedNotice {
        override val text = "Test stopped. You can run it again."
    }
}

/**
 * The screen's view of the guided test. [step] is null while no run is active (then [notice] says why). [number] is
 * 1-based; [remainingSeconds] is the countdown as of the last change or tick (null while asking about P).
 */
data class GuidedView(
    val step: GuidedStep? = null,
    val number: Int = 0,
    val total: Int = 0,
    val askingPark: Boolean = false,
    val remainingSeconds: Int? = null,
    val notice: GuidedNotice? = null,
) {
    val running: Boolean get() = step != null
}

/**
 * Owns the current [GuidedTestRun] outside any screen, so rotation, a theme or car-mode change, or leaving and coming
 * back keeps the run, its step and its countdown; the screen only shows [view] and forwards taps. [send] delivers a
 * marker (false when it could not be sent); a marker refused by the trip service arrives as a rising count through
 * [onMarkRefusals]. Either stops the run with [GuidedNotice.NoTrip]. [beep] plays when a step ends by itself, the
 * test finishes or the car moves. Main thread only.
 */
class GuidedTestController(
    private val steps: List<GuidedStep> = GUIDED_STEPS,
    private val clock: () -> Long,
    private val send: (String) -> Boolean,
    private val beep: () -> Unit = {},
) {
    private var run: GuidedTestRun? = null
    private var notice: GuidedNotice? = null
    private var refusalsAtStart = 0
    private var sendFailed = false

    private val _view = MutableStateFlow(GuidedView(total = steps.size))
    val view: StateFlow<GuidedView> = _view.asStateFlow()

    /** The run in progress, or null. */
    private val active: GuidedTestRun? get() = run?.takeIf { !it.finished }

    /** True while a run is in progress. */
    val running: Boolean get() = active != null

    /**
     * Starts a new run when [check] passed (and none is running): true. A refusal is shown as [GuidedNotice.Refused].
     * [markRefusals] is the service's refusal count now, so only later refusals stop this run.
     */
    fun start(check: Precheck, markRefusals: Int): Boolean {
        if (running) return false
        if (check is Precheck.Refused) {
            notice = GuidedNotice.Refused(check.reason)
            publish()
            return false
        }
        notice = null
        sendFailed = false
        refusalsAtStart = markRefusals
        val r = GuidedTestRun(steps) { detail -> if (!send(detail)) sendFailed = true }
        run = r
        r.start()
        settle(r)
        return true
    }

    fun done() = act { done() }

    fun skip() = act { skip() }

    fun confirmPark() = act { confirmPark() }

    /** The owner stopped the test: the current step gets `<id>:end stopped`. */
    fun stop() {
        val r = active ?: return
        r.stop()
        notice = GuidedNotice.Stopped
        settle(r)
    }

    /** About once a second with the latest speed and rpm (null when unknown or stale). */
    fun tick(nowMs: Long, speedKmh: Double?, rpm: Double?) {
        val r = active ?: return
        val before = r.current
        r.tick(nowMs, speedKmh, rpm)
        if (r.current !== before) beep()
        settle(r)
    }

    /** The trip service's refusal count; a rise since the start stops the running test. */
    fun onMarkRefusals(count: Int) {
        if (active != null && count > refusalsAtStart) endNoTrip()
    }

    private fun act(block: GuidedTestRun.() -> Unit) {
        val r = active ?: return
        r.block()
        settle(r)
    }

    private fun settle(r: GuidedTestRun) {
        when {
            sendFailed && notice == null -> return endNoTrip()
            r.finished && notice == null -> notice = when {
                r.abortedMoving -> GuidedNotice.Moved
                r.completed -> GuidedNotice.Complete
                else -> GuidedNotice.FinishedWithSkips
            }
        }
        publish()
    }

    private fun endNoTrip() {
        run = null
        notice = GuidedNotice.NoTrip
        publish()
    }

    private fun publish() {
        val r = active
        val step = r?.current
        _view.value = GuidedView(
            step = step,
            number = if (step != null) steps.indexOf(step) + 1 else 0,
            total = steps.size,
            askingPark = r?.askingPark == true,
            remainingSeconds = r?.remainingSeconds(clock()),
            notice = if (step == null) notice else null,
        )
    }
}
