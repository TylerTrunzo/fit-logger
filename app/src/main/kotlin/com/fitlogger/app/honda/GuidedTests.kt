package com.fitlogger.app.honda

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import com.fitlogger.app.TripService
import com.fitlogger.app.ui.Prefs
import com.fitlogger.obd.record.RecorderStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The process's one guided test. It lives as long as the app process, not a screen: while a run is in progress a
 * small main-thread coroutine ticks it about once a second (countdown, timed step ends, abort on speed > 0) from the
 * latest recording values in [TripService.status], and feeds it the service's marker refusals. Markers go to the open
 * trip as [TripService.ACTION_MARK]. Main thread only.
 */
object GuidedTests {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ticker: Job? = null
    private var app: Context? = null
    private var tone: ToneGenerator? = null

    val controller = GuidedTestController(
        clock = System::currentTimeMillis,
        send = ::sendMark,
        beep = ::beep,
        currentTrip = ::recordingTrip,
    )

    /** startedMs of the trip recording now (a continued trip keeps its start), or null when none is recording. */
    private fun recordingTrip(): Long? = (TripService.status.value.recorder as? RecorderStatus.Recording)?.startedMs

    /** Latest speed (km/h) and rpm of the open recording, each null when missing or older than 5 s. */
    fun liveSpeedRpm(nowMs: Long): Pair<Double?, Double?> {
        val latest = (TripService.status.value.recorder as? RecorderStatus.Recording)?.latest.orEmpty()
        return freshValue(latest, "speed", nowMs) to freshValue(latest, "rpm", nowMs)
    }

    /** Runs the preconditions and, when they pass, starts a run and its ticker. */
    fun start(context: Context) {
        app = context.applicationContext
        val now = System.currentTimeMillis()
        val (speed, rpm) = liveSpeedRpm(now)
        val st = TripService.status.value
        val recording = st.recorder as? RecorderStatus.Recording
        val check = precheck(
            recording = recording != null,
            learningOn = Prefs.hondaLearning(context),
            tripLearning = recording?.learning == true,
            speedKmh = speed,
            rpm = rpm,
        )
        if (controller.start(check, st.markRefusals)) startTicker()
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            val refusals = launch {
                TripService.status.map { it.markRefusals }.distinctUntilChanged().collect { controller.onMarkRefusals(it) }
            }
            try {
                while (controller.running) {
                    val now = System.currentTimeMillis()
                    val (speed, rpm) = liveSpeedRpm(now)
                    controller.tick(now, speed, rpm)
                    if (!controller.running) break
                    delay(1000)
                }
            } finally {
                refusals.cancel()
                releaseTone()
            }
        }
    }

    private fun sendMark(detail: String): Boolean {
        val c = app ?: return false
        return runCatching {
            c.startService(
                Intent(c, TripService::class.java).setAction(TripService.ACTION_MARK).putExtra(TripService.EXTRA_MARK_DETAIL, detail),
            )
        }.isSuccess
    }

    /** R2: a short beep, or nothing at all when the tone generator is unavailable. */
    private fun beep() {
        runCatching {
            val t = tone ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80).also { tone = it }
            t.startTone(ToneGenerator.TONE_PROP_BEEP, 250)
        }
    }

    private fun releaseTone() {
        // Leave time for the last beep (completion or abort) to play before releasing.
        val t = tone ?: return
        tone = null
        scope.launch {
            delay(1000)
            runCatching { t.release() }
        }
    }
}
