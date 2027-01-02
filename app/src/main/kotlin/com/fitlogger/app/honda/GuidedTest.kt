package com.fitlogger.app.honda

import java.util.Locale
import kotlin.math.roundToInt

/**
 * One step of the guided parked test (spec §2b). [seconds] is the countdown (null: the step waits for Done).
 * [askInPark]: before it starts the screen asks "Is the selector in P?" (Yes / Skip). [revTarget]: a rev step's target
 * rpm; its end marker carries the measured average rpm.
 */
data class GuidedStep(
    val id: String,
    val instruction: String,
    val seconds: Int?,
    val askInPark: Boolean = false,
    val revTarget: Int? = null,
)

/**
 * The spec's 13 groups expanded into their steps, in order, plus since v0.6.0 the `dash_` group: switches only the
 * instrument cluster knows about, to find them in its undecoded blocks (about 20 minutes in all).
 */
val GUIDED_STEPS: List<GuidedStep> = buildList {
    // 1
    add(GuidedStep("baseline", "Everything off (A/C, fan, lights, defrost). Don't touch anything.", 60))
    // 2
    add(GuidedStep("ac_on", "Turn the A/C on (coldest, fan 2).", 45))
    add(GuidedStep("ac_off", "Now turn the A/C off.", 45))
    // 3
    for (n in 1..4) add(GuidedStep("fan_$n", "Fan speed $n.", 15))
    add(GuidedStep("fan_off", "Fan off.", 15))
    // 4
    add(GuidedStep("lights_low", "Headlights on (low beam).", 30))
    add(GuidedStep("lights_high", "High beam on.", 15))
    add(GuidedStep("lights_off", "Headlights off.", 30))
    // 5
    add(GuidedStep("defrost_on", "Rear window defrost on.", 45))
    add(GuidedStep("defrost_off", "Rear window defrost off.", 30))
    // 6
    add(GuidedStep("seat_heat_on", "Seat heater on high. (Skip if the car has none.)", 30))
    add(GuidedStep("seat_heat_off", "Seat heater off. (Skip if the car has none.)", 30))
    // 7
    add(GuidedStep("steer_left", "Turn the wheel slowly all the way left and hold.", 10))
    add(GuidedStep("steer_right", "Turn the wheel slowly all the way right and hold.", 10))
    add(GuidedStep("steer_center", "Turn the wheel back to centre.", 10))
    // 8: three times 5 s pressed, 5 s released (30 s)
    for (n in 1..3) add(GuidedStep("brake_$n", "Press the brake firmly for 5 s, then release it for 5 s ($n of 3).", 10))
    // 9
    add(GuidedStep("gear_p", "Foot on the brake. Selector to P.", 15))
    add(GuidedStep("gear_r", "Foot on the brake. Selector to R.", 15))
    add(GuidedStep("gear_n", "Foot on the brake. Selector to N.", 15))
    add(GuidedStep("gear_d", "Foot on the brake. Selector to D.", 15))
    add(GuidedStep("gear_l", "Foot on the brake. Selector to L (or S).", 15))
    add(GuidedStep("gear_p2", "Foot on the brake. Selector back to P.", 15))
    // 10: in P only
    for (rpm in listOf(1500, 2000, 2500)) {
        add(GuidedStep("rev_$rpm", "In P only: hold about ${String.format(Locale.US, "%,d", rpm)} rpm.", 15, askInPark = true, revTarget = rpm))
    }
    add(GuidedStep("rev_release", "In P only: let go of the pedal.", 15, askInPark = true))
    // 11: in P, three blips 10 s apart (30 s)
    for (n in 1..3) {
        add(GuidedStep("blip_$n", "In P: a quick tap of the pedal to about 3,000 rpm and let go ($n of 3).", 10, askInPark = true))
    }
    // 12
    add(GuidedStep("loads_all_on", "A/C, fan 4, headlights and rear defrost all on.", 30))
    add(GuidedStep("loads_all_off", "Now all of them off.", 30))
    // 13, since v0.6.0: what the dashboard shows. Half a minute each: the cluster's blocks come round every 15 s or so.
    add(GuidedStep("dash_park_brake_off", "Foot on the brake. Release the parking brake.", 30))
    add(GuidedStep("dash_park_brake_on", "Parking brake back on.", 30))
    add(GuidedStep("dash_door_open", "Open the driver's door and leave it open.", 30))
    add(GuidedStep("dash_door_closed", "Close the door.", 30))
    add(GuidedStep("dash_belt_off", "Unbuckle your seat belt.", 30))
    add(GuidedStep("dash_belt_on", "Buckle the seat belt again.", 30))
    add(GuidedStep("dash_signal_left", "Left turn signal on.", 30))
    add(GuidedStep("dash_signal_right", "Right turn signal on.", 30))
    add(GuidedStep("dash_signal_off", "Turn signal off.", 20))
    add(GuidedStep("dash_hazards_on", "Hazard lights on.", 30))
    add(GuidedStep("dash_hazards_off", "Hazard lights off.", 20))
    add(GuidedStep("dash_wipers_on", "Front wipers on, slow.", 30))
    add(GuidedStep("dash_wipers_off", "Wipers off.", 20))
    // 14
    add(GuidedStep("final_idle", "Everything off. Don't touch anything.", 60))
}

/** Whether the guided test may start, and if not the plain reason shown to the owner. */
sealed interface Precheck {
    data object Ok : Precheck
    data class Refused(val reason: String) : Precheck
}

/**
 * Checks before the test starts, first failure wins: a trip is recording, the Honda readings switch is on
 * ([learningOn]), the open trip really reads blocks ([tripLearning], from the recording status; the switch applies from
 * the next connection), the car stands still (speed known and 0) and the engine runs (rpm known and > 0).
 */
fun precheck(recording: Boolean, learningOn: Boolean, tripLearning: Boolean, speedKmh: Double?, rpm: Double?): Precheck = when {
    !recording -> Precheck.Refused("Tap Start logging now first")
    !learningOn -> Precheck.Refused("Turn on Honda readings in Settings first")
    !tripLearning -> Precheck.Refused("Learning starts from the next connection: stop and start logging, then try again")
    speedKmh == null || speedKmh > 0.0 -> Precheck.Refused("The car must be standing still")
    rpm == null || rpm <= 0.0 -> Precheck.Refused("Start the engine first")
    else -> Precheck.Ok
}

/** How old a reading may be and still count as the current speed or rpm. */
const val FRESH_READING_MS = 5_000L

/** The value of [key] in a recording's latest readings (value, tMs), or null when missing or older than [maxAgeMs]. */
fun freshValue(latest: Map<String, Pair<Double, Long>>, key: String, nowMs: Long, maxAgeMs: Long = FRESH_READING_MS): Double? =
    latest[key]?.takeIf { nowMs - it.second <= maxAgeMs }?.first

/** Rpm above which a rev step tells the owner to ease off. */
const val EASE_OFF_RPM = 3200.0

/** "Ease off" while [rpm] is above [EASE_OFF_RPM], else null. */
fun revHint(rpm: Double?): String? = if (rpm != null && rpm > EASE_OFF_RPM) "Ease off" else null

/**
 * One run of the guided test. Writes markers through [mark]: `<id>:start` when a step starts, `<id>:end` when it ends
 * (rev steps: `<id>:end rpm=<average>`, plain when no rpm was read), `<id>:skipped`, and `aborted:moving` when the
 * speed goes above 0 at any time (the run is then finished), and on [stop] `<id>:end stopped`. A step with [GuidedStep.askInPark] first waits for
 * [confirmPark] (or [skip]); its start marker is written on Yes. A timed step's countdown starts at the first [tick]
 * after it started and the step ends by itself once [GuidedStep.seconds] have passed. Not thread-safe: one caller
 * (the screen's main thread).
 */
class GuidedTestRun(private val steps: List<GuidedStep>, private val mark: (String) -> Unit) {
    private var index = -1
    private var startedMs: Long? = null
    private var rpmSum = 0.0
    private var rpmCount = 0

    /** The step shown now; null before [start] and once finished. */
    val current: GuidedStep? get() = steps.getOrNull(index)?.takeIf { !finished }

    /** True once the last step ended or the test was aborted. */
    var finished = false
        private set

    /** True when the last step ended normally (not skipped, stopped or aborted): the summary's `complete`. */
    var completed = false
        private set

    /** True when the run stopped because the car moved. */
    var abortedMoving = false
        private set

    /** True while [current] waits for "Is the selector in P?". */
    var askingPark = false
        private set

    fun start() {
        if (index >= 0) return
        enter(0)
    }

    /** Ends the current step now (also a timed one). Ignored while asking about P. */
    fun done() {
        val step = current ?: return
        if (askingPark) return
        end(step)
    }

    /** Skips the current step (also from the P question): `<id>:skipped`, then the next step. */
    fun skip() {
        val step = current ?: return
        mark("${step.id}:skipped")
        enter(index + 1)
    }

    /** "Yes" to "Is the selector in P?": the step starts. */
    fun confirmPark() {
        val step = current ?: return
        if (!askingPark) return
        askingPark = false
        begin(step)
    }

    /** The owner stopped the test: `<id>:end stopped` for the current step, then finished. */
    fun stop() {
        val step = current ?: return
        mark("${step.id}:end stopped")
        finished = true
        askingPark = false
    }

    /** About once a second with the latest speed and rpm (null when unknown). */
    fun tick(nowMs: Long, speedKmh: Double?, rpm: Double?) {
        val step = current ?: return
        if (speedKmh != null && speedKmh > 0.0) {
            mark("aborted:moving")
            abortedMoving = true
            finished = true
            return
        }
        if (askingPark) return
        val since = startedMs ?: nowMs.also { startedMs = it }
        if (rpm != null) {
            rpmSum += rpm
            rpmCount++
        }
        val s = step.seconds ?: return
        if (nowMs - since >= s * 1000L) end(step)
    }

    /** Whole seconds left on the current step's countdown; null when it has none or waits for the P answer. */
    fun remainingSeconds(nowMs: Long): Int? {
        val step = current ?: return null
        if (askingPark) return null
        val s = step.seconds ?: return null
        val since = startedMs ?: return s
        val leftMs = (s * 1000L - (nowMs - since)).coerceAtLeast(0)
        return ((leftMs + 999) / 1000).toInt()
    }

    private fun end(step: GuidedStep) {
        val rpm = if (step.revTarget != null && rpmCount > 0) " rpm=${(rpmSum / rpmCount).roundToInt()}" else ""
        mark("${step.id}:end$rpm")
        if (index == steps.lastIndex) completed = true
        enter(index + 1)
    }

    private fun enter(i: Int) {
        index = i
        startedMs = null
        rpmSum = 0.0
        rpmCount = 0
        val step = steps.getOrNull(i)
        if (step == null) {
            finished = true
            askingPark = false
            return
        }
        askingPark = step.askInPark
        if (!askingPark) begin(step)
    }

    private fun begin(step: GuidedStep) {
        mark("${step.id}:start")
    }
}
