package com.fitlogger.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fitlogger.app.TripService
import com.fitlogger.app.honda.GUIDED_STEPS
import com.fitlogger.app.honda.GuidedTestRun
import com.fitlogger.app.honda.Precheck
import com.fitlogger.app.honda.freshValue
import com.fitlogger.app.honda.precheck
import com.fitlogger.app.honda.revHint
import com.fitlogger.obd.record.RecorderStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Locale
import kotlin.math.roundToInt

private const val SAFETY_TEXT = "Park somewhere safe and open, parking brake on, selector in P. Keep your foot near the brake. " +
    "Every step is done standing still."
private const val BEST_USE_TEXT = "Best use: run it once right after a cold start and once after a drive (warm), so values " +
    "that depend on temperature show both ends."
private const val MOVED_TEXT = "The car moved — test stopped. Nothing was lost; you can run it again."
private const val NO_TRIP_TEXT = "Tap Start logging now first"

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/** Latest speed (km/h) and rpm from the open recording, each null when missing or older than 5 s. */
private fun liveSpeedRpm(nowMs: Long): Pair<Double?, Double?> {
    val latest = (TripService.status.value.recorder as? RecorderStatus.Recording)?.latest.orEmpty()
    return freshValue(latest, "speed", nowMs) to freshValue(latest, "rpm", nowMs)
}

/**
 * The guided parked test (spec §2b): checks the preconditions, then walks through [GUIDED_STEPS] with large text,
 * a countdown, Done / Skip and a beep when a timed step ends. Markers go to the open trip through
 * [TripService.ACTION_MARK]; a refused marker (no trip open) stops the test. The display stays on only while it runs.
 * Leaving the screen ends the run (the trip summary then says `partial`).
 */
@Composable
fun LearningTestScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val state by TripService.status.collectAsState()
    var run by remember { mutableStateOf<GuidedTestRun?>(null) }
    // GuidedTestRun is plain mutable state: bumped after every change so the screen recomposes.
    var version by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var refusalsAtStart by remember { mutableIntStateOf(0) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var sendFailed by remember { mutableStateOf(false) }
    val imperial = remember { Prefs.imperial(context) }

    // R2: no beep at all when the tone generator is unavailable.
    val tone = remember { runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80) }.getOrNull() }
    DisposableEffect(Unit) { onDispose { runCatching { tone?.release() } } }
    fun beep() {
        runCatching { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 250) }
    }

    // Reading version makes every change to the run recompose this screen.
    val active = run?.takeIf { version >= 0 && !it.finished }

    // Keep the display on only while the test runs.
    val running = active != null
    DisposableEffect(running) {
        val window = context.findActivity()?.window
        if (running) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { if (running) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // About once a second: countdown, timed step ends, abort on speed > 0.
    LaunchedEffect(active) {
        val r = active ?: return@LaunchedEffect
        while (isActive && !r.finished) {
            now = System.currentTimeMillis()
            val (speed, rpm) = liveSpeedRpm(now)
            val before = r.current
            r.tick(now, speed, rpm)
            if (r.current !== before) {
                beep()
                if (r.abortedMoving) message = MOVED_TEXT else if (r.finished) message = "Test complete. Thank you."
            }
            version++
            delay(1000)
        }
    }

    // A marker was refused (no trip open) or could not be sent: nothing more can be recorded.
    LaunchedEffect(state.markRefusals, sendFailed) {
        if (run != null && (sendFailed || state.markRefusals > refusalsAtStart)) {
            run = null
            message = NO_TRIP_TEXT
        }
    }

    fun act(block: GuidedTestRun.() -> Unit) {
        val r = run ?: return
        r.block()
        if (r.finished && !r.abortedMoving) message = "Test complete. Thank you."
        version++
    }

    fun startTest() {
        now = System.currentTimeMillis()
        val (speed, rpm) = liveSpeedRpm(now)
        val check = precheck(
            recording = TripService.status.value.recorder is RecorderStatus.Recording,
            learningOn = Prefs.hondaLearning(context),
            speedKmh = speed,
            rpm = rpm,
        )
        if (check is Precheck.Refused) {
            message = check.reason
            return
        }
        message = null
        sendFailed = false
        refusalsAtStart = TripService.status.value.markRefusals
        val r = GuidedTestRun(GUIDED_STEPS) { detail ->
            val sent = runCatching {
                context.startService(
                    Intent(context, TripService::class.java)
                        .setAction(TripService.ACTION_MARK)
                        .putExtra(TripService.EXTRA_MARK_DETAIL, detail),
                )
            }.isSuccess
            if (!sent) sendFailed = true
        }
        run = r
        r.start()
        version++
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text(if (running) "Stop the test and go back" else "Back")
        }
        Text("Learning test", style = MaterialTheme.typography.headlineMedium)

        val step = active?.current
        if (active == null || step == null) {
            message?.let {
                val good = it.startsWith("Test complete")
                Text(it, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = if (good) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
            }
            Text(SAFETY_TEXT, fontSize = 24.sp)
            Text(BEST_USE_TEXT)
            Text("About 15 minutes, ${GUIDED_STEPS.size} steps. Logging must be recording with the engine running.")
            Button(onClick = { startTest() }, modifier = Modifier.fillMaxWidth()) { Text(if (run == null) "Start the test" else "Run it again", fontSize = 24.sp) }
            return@Column
        }

        val (speed, rpm) = liveSpeedRpm(now)
        Text("Step ${GUIDED_STEPS.indexOf(step) + 1} of ${GUIDED_STEPS.size}", color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (active.askingPark) {
            Text("Is the selector in P?", fontSize = 36.sp, fontWeight = FontWeight.Bold, lineHeight = 44.sp)
            Text(step.instruction, fontSize = 22.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { act { confirmPark() } }, modifier = Modifier.weight(1f)) { Text("Yes", fontSize = 24.sp) }
                OutlinedButton(onClick = { act { skip() } }, modifier = Modifier.weight(1f)) { Text("Skip", fontSize = 24.sp) }
            }
        } else {
            Text(step.instruction, fontSize = 34.sp, fontWeight = FontWeight.Bold, lineHeight = 42.sp)
            active.remainingSeconds(now)?.let { Text("$it s", fontSize = 64.sp, fontWeight = FontWeight.Bold) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { act { done() } }, modifier = Modifier.weight(1f)) { Text("Done", fontSize = 24.sp) }
                OutlinedButton(onClick = { act { skip() } }, modifier = Modifier.weight(1f)) { Text("Skip", fontSize = 24.sp) }
            }
        }
        if (step.askInPark) {
            step.revTarget?.let { Text(String.format(Locale.US, "Target: about %,d rpm", it), fontSize = 24.sp) }
            Text(rpm?.let { "${it.roundToInt()} rpm" } ?: "- rpm", fontSize = 56.sp, fontWeight = FontWeight.Bold)
            revHint(rpm)?.let { Text(it, fontSize = 48.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error) }
        }
        Text(
            "Speed " + (speed?.let { Units.display("speed", it, imperial) } ?: "-") +
                ", engine " + (rpm?.let { "${it.roundToInt()} rpm" } ?: "-"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text(SAFETY_TEXT, style = MaterialTheme.typography.bodyMedium)
    }
}
