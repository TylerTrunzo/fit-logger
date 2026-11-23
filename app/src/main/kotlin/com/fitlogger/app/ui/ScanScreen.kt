package com.fitlogger.app.ui

import android.Manifest
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.fitlogger.app.data.FitDatabase
import com.fitlogger.app.data.ScanRunEntity
import com.fitlogger.app.scan.ScanService
import com.fitlogger.app.scan.ScanServiceLogic
import com.fitlogger.obd.scan.ScanStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The latest scan run and how many replies it has stored. */
private data class RunInfo(val run: ScanRunEntity, val replies: Int)

/** Settings → Honda scan: what the scan does, Start / Resume / Stop, and its progress. */
@Composable
fun ScanScreen(resumeTick: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val running by ScanService.running.collectAsState()
    val status by ScanService.status.collectAsState()
    val lastError by ScanService.lastError.collectAsState()
    var info by remember { mutableStateOf<RunInfo?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var btMissing by remember { mutableStateOf(false) }

    // Database reads off the main thread; reloaded when the scan starts or ends and after each progress step.
    LaunchedEffect(running, status, resumeTick) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val dao = FitDatabase.get(context).scans()
                dao.latestRun()?.let { RunInfo(it, dao.replyCount(it.id)) }
            }
        }
        info = loaded.getOrNull()
        loadError = loaded.exceptionOrNull()?.let { "Could not read the scan: ${it.message ?: it.javaClass.simpleName}" }
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Honda scan", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Asks every module the car shows on the OBD port what it can report, and stores every answer. It only " +
                "reads: it never changes a setting or clears a code.",
        )
        Text("Conditions: parked, engine running.", style = MaterialTheme.typography.titleMedium)
        Text(
            "It takes about 45 min for the engine, plus a few minutes per other module. You can stop it at any time " +
                "and resume it later, also after the phone restarts.",
        )
        Text(
            "Trip logging is paused while the scan runs: starting the scan ends any trip being recorded. If the car " +
                "moves the scan pauses and trip logging starts; if the engine stops the scan pauses too.",
        )

        val run = info?.run
        val canResume = ScanServiceLogic.resumable(run)
        if (running) {
            Button(
                onClick = { context.startService(Intent(context, ScanService::class.java).setAction(ScanService.ACTION_STOP)) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Stop scan") }
        } else {
            Button(
                onClick = {
                    if (!hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)) {
                        btMissing = true
                        return@Button
                    }
                    btMissing = false
                    ContextCompat.startForegroundService(context, Intent(context, ScanService::class.java).setAction(ScanService.ACTION_START))
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (canResume) "Resume scan" else "Start scan") }
        }
        if (btMissing) Text("Bluetooth is not allowed yet. Use \"Setup and permissions\" in Settings.", color = MaterialTheme.colorScheme.error)
        lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        loadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Status: ${stateText(running, status, run)}", style = MaterialTheme.typography.titleMedium)
                val progress = status as? ScanStatus.Progress
                if (running && progress != null) {
                    Text(ScanService.stepText(progress.step))
                    Text("Module ${progress.module}")
                    Text("${progress.done} of ${progress.total} requests in this part")
                }
                pauseReason(status, run)?.let { Text("Last pause: ${ScanService.pauseText(it)}") }
                info?.let { Text("Replies stored: ${it.replies}") }
            }
        }

        OutlinedButton(enabled = false, onClick = {}, modifier = Modifier.fillMaxWidth()) { Text("Save scan file") }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back to Settings") }
    }
}

private fun stateText(running: Boolean, status: ScanStatus?, run: ScanRunEntity?): String = when {
    running && status == null -> "Connecting"
    running -> "Scanning"
    run == null -> "Not started"
    run.status == ScanServiceLogic.DONE -> "Finished"
    run.status == ScanServiceLogic.PAUSED -> "Paused"
    else -> "Stopped" // stopped, or left running by an app that was closed
}

/** The reason of the last pause: this process's last status, else the run's stored reason. */
private fun pauseReason(status: ScanStatus?, run: ScanRunEntity?): String? =
    (status as? ScanStatus.Paused)?.reason ?: run?.pauseReason
