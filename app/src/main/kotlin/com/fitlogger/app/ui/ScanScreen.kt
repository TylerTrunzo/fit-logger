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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.fitlogger.app.data.FitDatabase
import com.fitlogger.app.export.ExportFiles
import com.fitlogger.app.scan.RoomScanExportSource
import com.fitlogger.app.scan.ScanExport
import com.fitlogger.app.data.ScanRunEntity
import com.fitlogger.app.scan.ScanService
import com.fitlogger.app.scan.ScanServiceLogic
import com.fitlogger.obd.scan.BusListen
import com.fitlogger.obd.scan.ScanKind
import com.fitlogger.obd.scan.ScanStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.ZoneId

/** The run a section shows (the one a start would resume, else the latest of its kind) and its stored replies. */
private data class RunInfo(val run: ScanRunEntity, val replies: Int)

/**
 * Settings → Honda scan: five scans (the Honda scan, the full cluster scan, the module scan, the full module scan and the listen test, which only listens), each with what it does, Start / Resume / Stop, its progress and its scan file.
 * The standard Honda scan and the full cluster scan (odometer search) keep separate runs; only one runs at a time.
 */
@Composable
fun ScanScreen(resumeTick: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val running by ScanService.running.collectAsState()
    val status by ScanService.status.collectAsState()
    val serviceKind by ScanService.kind.collectAsState()
    var infos by remember { mutableStateOf<Map<ScanKind, RunInfo>>(emptyMap()) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var listenResult by remember { mutableStateOf<String?>(null) }

    // Database reads off the main thread; reloaded when the scan starts or ends and after each progress step.
    LaunchedEffect(running, status, resumeTick) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val dao = FitDatabase.get(context).scans()
                val runs = dao.runs()
                ScanKind.entries.mapNotNull { kind ->
                    val run = ScanServiceLogic.runToResume(runs, kind) ?: ScanServiceLogic.latestOfKind(runs, kind)
                    run?.let { kind to RunInfo(it, dao.replyCount(it.id)) }
                }.toMap()
            }
        }
        infos = loaded.getOrNull() ?: emptyMap()
        // The listen test's result in plain words, once it finished (two stored rows).
        listenResult = infos[ScanKind.LISTEN]?.run?.takeIf { it.status == ScanServiceLogic.DONE }?.let { run ->
            withContext(Dispatchers.IO) {
                runCatching {
                    val rows = FitDatabase.get(context).scans().repliesForRun(run.id)
                    BusListen.resultText(BusListen.results(rows.filter { it.module == BusListen.MODULE }.map { it.ident to it.response }))
                }.getOrNull()
            }
        }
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
        loadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        ScanSection(ScanKind.STANDARD, infos[ScanKind.STANDARD], running, serviceKind, status)

        Text("Full cluster scan (odometer search)", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Asks the instrument cluster for every identifier (about 75 minutes, parked with the engine running). " +
                "Read-only; can be stopped and resumed.",
        )
        ScanSection(ScanKind.CLUSTER_FULL, infos[ScanKind.CLUSTER_FULL], running, serviceKind, status)

        Text("Module scan", style = MaterialTheme.typography.headlineSmall)
        Text("Parked, engine running. Finds every computer in the car that answers and reads it. About 5 minutes per computer found.")
        ScanSection(ScanKind.MODULES, infos[ScanKind.MODULES], running, serviceKind, status)

        Text("Full module scan", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Parked, engine running. Asks every computer except the engine and the instrument cluster for every " +
                "identifier. About 1 hour per computer; you can stop and resume, and it carries on where it stopped.",
        )
        ScanSection(ScanKind.MODULES_FULL, infos[ScanKind.MODULES_FULL], running, serviceKind, status)

        Text("Listen to the car", style = MaterialTheme.typography.headlineSmall)
        Text("Parked, engine running. Listens for about 30 seconds; sends nothing to the car.")
        listenResult?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
        ScanSection(ScanKind.LISTEN, infos[ScanKind.LISTEN], running, serviceKind, status)

        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back to Settings") }
    }
}

/**
 * One scan [kind]: its Start / Resume / Stop, its status and "Save scan file". [serviceKind] is the kind of the run
 * the service runs (or ran last in this process): its [status] and error belong to that section only.
 */
@Composable
private fun ScanSection(kind: ScanKind, info: RunInfo?, running: Boolean, serviceKind: ScanKind, status: ScanStatus?) {
    val context = LocalContext.current
    val lastError by ScanService.lastError.collectAsState()
    var btMissing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveResult by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val mine = serviceKind == kind
    val active = running && mine
    val myStatus = if (mine) status else null
    val run = info?.run
    val canResume = ScanServiceLogic.resumable(run)
    if (active) {
        Button(
            onClick = { context.startService(Intent(context, ScanService::class.java).setAction(ScanService.ACTION_STOP)) },
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Stop scan") }
    } else {
        Button(
            enabled = !running,
            onClick = {
                if (!hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)) {
                    btMissing = true
                    return@Button
                }
                btMissing = false
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ScanService::class.java).setAction(ScanService.ACTION_START).putExtra(ScanService.EXTRA_KIND, kind.dbName),
                )
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (canResume) "Resume scan" else "Start scan") }
        if (running) Text("Another scan is running. Stop it first.")
    }
    if (btMissing) Text("Bluetooth is not allowed yet. Use \"Setup and permissions\" in Settings.", color = MaterialTheme.colorScheme.error)
    if (mine) lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Status: ${stateText(active, myStatus, run)}", style = MaterialTheme.typography.titleMedium)
            val progress = myStatus as? ScanStatus.Progress
            if (active && progress != null) {
                if (kind == ScanKind.LISTEN) {
                    Text(ScanService.progressText(progress, kind).replaceFirstChar { it.uppercase() })
                } else {
                    if (kind == ScanKind.STANDARD) Text(ScanService.stepText(progress.step))
                    if (kind == ScanKind.MODULES || kind == ScanKind.MODULES_FULL) Text(ScanService.moduleScanStepText(progress.step))
                    Text("Module ${progress.module}")
                    Text("${progress.done} of ${progress.total} requests in this part")
                }
            }
            pauseReason(myStatus, run)?.let { Text("Last pause: ${ScanServiceLogic.pauseText(it)}") }
            info?.let { Text("Replies stored: ${it.replies}") }
        }
    }

    OutlinedButton(
        enabled = run != null && !saving && (info?.replies ?: 0) > 0,
        onClick = {
            val target = run ?: return@OutlinedButton
            saving = true
            saveResult = null
            saveError = null
            scope.launch {
                val saved = withContext(Dispatchers.IO) { runCatching { saveScanFile(context, target) } }
                saving = false
                val failure = saved.exceptionOrNull()
                if (failure is CancellationException) throw failure
                if (failure != null) {
                    saveError = "Could not save the scan file: ${failure.message ?: failure.javaClass.simpleName}"
                } else {
                    val (uri, name) = saved.getOrThrow()
                    saveResult = "Saved $name to ${ExportFiles.SCANS_DIR}"
                    runCatching { ExportFiles.share(context, listOf(uri), ExportFiles.MIME_ZIP) }
                        .onFailure { saveError = "Saved, but could not open the share sheet: ${it.message ?: it.javaClass.simpleName}" }
                }
            }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(if (saving) "Saving scan file..." else "Save scan file") }
    if (run != null && run.status != ScanServiceLogic.DONE) {
        Text("The scan is not finished: the file will say how far it got.")
    }
    saveResult?.let { Text(it) }
    saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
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

/** Writes the run's zip to Download/FitLogger/scans/ (off the main thread), fills the run's VIN if it was unknown; returns the file and its name. */
private suspend fun saveScanFile(context: android.content.Context, run: ScanRunEntity): Pair<android.net.Uri, String> {
    val dao = FitDatabase.get(context).scans()
    val name = ScanExport.fileName(
        run.startedMs, ZoneId.systemDefault(), ExportFiles.existingNames(context, ExportFiles.SCANS_DIR), ScanKind.of(run.kind),
    )
    val transcript = File(context.filesDir, "scans/${run.id}.jsonl")
    var vin: String? = null
    val uri = ExportFiles.save(context, name, ExportFiles.MIME_ZIP, ExportFiles.SCANS_DIR) { out ->
        vin = ScanExport(RoomScanExportSource(dao)).writeZip(out, run.id, transcript).vin
    }
    vin?.let { v -> if (run.vin == null) runCatching { dao.setVin(run.id, v) } }
    return uri to name
}
