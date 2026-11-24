package com.fitlogger.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fitlogger.app.honda.GuidedTests
import com.fitlogger.app.honda.revHint
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

private const val SAFETY_TEXT = "Park somewhere safe and open, parking brake on, selector in P. Keep your foot near the brake. " +
    "Every step is done standing still."
private const val BEST_USE_TEXT = "Best use: run it once right after a cold start and once after a drive (warm), so values " +
    "that depend on temperature show both ends."

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/**
 * The guided parked test (spec §2b). The run itself lives in [GuidedTests], so rotation, a theme or car-mode change,
 * or leaving and coming back keep it; this screen shows its step with large text, a countdown and Done / Skip, and
 * forwards taps. Back while it runs asks "Stop the learning test?". The display stays on only while it runs.
 */
@Composable
fun LearningTestScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val c = GuidedTests.controller
    val view by c.view.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var confirmStop by rememberSaveable { mutableStateOf(false) }
    val imperial = remember { Prefs.imperial(context) }

    // Redraws the live speed and rpm about once a second.
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }

    // Keep the display on only while the test runs.
    val running = view.running
    DisposableEffect(running) {
        val window = context.findActivity()?.window
        if (running) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { if (running) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // MainActivity's own back handler for this screen is off while the test runs, so this one asks first.
    BackHandler(enabled = running) { confirmStop = true }
    if (confirmStop && running) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            text = { Text("Stop the learning test?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmStop = false
                    c.stop()
                    onBack()
                }) { Text("Stop") }
            },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Keep going") } },
        )
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        OutlinedButton(onClick = { if (running) confirmStop = true else onBack() }, modifier = Modifier.fillMaxWidth()) {
            Text(if (running) "Stop the test" else "Back")
        }
        Text("Learning test", style = MaterialTheme.typography.headlineMedium)

        val step = view.step
        if (step == null) {
            view.notice?.let {
                Text(
                    it.text,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (it.isProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(SAFETY_TEXT, fontSize = 24.sp)
            Text(BEST_USE_TEXT)
            Text("About 15 minutes, ${view.total} steps. Logging must be recording with the engine running.")
            Button(onClick = { GuidedTests.start(context) }, modifier = Modifier.fillMaxWidth()) {
                Text(if (view.notice == null) "Start the test" else "Run it again", fontSize = 24.sp)
            }
            return@Column
        }

        val (speed, rpm) = GuidedTests.liveSpeedRpm(now)
        Text("Step ${view.number} of ${view.total}", color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (view.askingPark) {
            Text("Is the selector in P?", fontSize = 36.sp, fontWeight = FontWeight.Bold, lineHeight = 44.sp)
            Text(step.instruction, fontSize = 22.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { c.confirmPark() }, modifier = Modifier.weight(1f)) { Text("Yes", fontSize = 24.sp) }
                OutlinedButton(onClick = { c.skip() }, modifier = Modifier.weight(1f)) { Text("Skip", fontSize = 24.sp) }
            }
        } else {
            Text(step.instruction, fontSize = 34.sp, fontWeight = FontWeight.Bold, lineHeight = 42.sp)
            view.remainingSeconds?.let { Text("$it s", fontSize = 64.sp, fontWeight = FontWeight.Bold) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { c.done() }, modifier = Modifier.weight(1f)) { Text("Done", fontSize = 24.sp) }
                OutlinedButton(onClick = { c.skip() }, modifier = Modifier.weight(1f)) { Text("Skip", fontSize = 24.sp) }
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
        Text(SAFETY_TEXT, style = MaterialTheme.typography.bodyMedium)
    }
}
