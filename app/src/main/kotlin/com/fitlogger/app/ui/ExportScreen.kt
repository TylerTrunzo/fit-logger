package com.fitlogger.app.ui

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fitlogger.app.TripService
import com.fitlogger.app.backup.BackupSpace
import com.fitlogger.app.data.FitDatabase
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.app.export.ExportFiles
import com.fitlogger.app.export.ExportManager
import com.fitlogger.app.export.ExportProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Export range: [fromMs, toMs) of trip start times. */
private data class ExportRange(val label: String, val fromMs: Long, val toMs: Long)

/** Above this many estimated All Readings rows, one workbook per month is offered. */
private const val PER_MONTH_THRESHOLD = 1_000_000L

private enum class Kind { Workbook, Zip }

internal fun appVersion(context: Context): String =
    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "unknown"

@Composable
fun ExportScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    // The store is refused while the database cannot be used (damaged, or a restore swap): say so, never crash.
    val store = remember { runCatching { RoomTripStore.get(context) } }
    store.onSuccess { ExportContent(it, onBack) }.onFailure { e ->
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back to trips") }
            Text("Export", style = MaterialTheme.typography.headlineMedium)
            Text("Export is not available: ${e.message ?: e.javaClass.simpleName}", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun ExportContent(store: RoomTripStore, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }
    val manager = remember { ExportManager(store, appVersion(context)) { System.currentTimeMillis() } }
    val now = remember { System.currentTimeMillis() }
    val fixed = remember {
        listOf(ExportRange("All trips", 0L, Long.MAX_VALUE), ExportRange("Last 30 days", now - 30L * 86_400_000L, Long.MAX_VALUE))
    }
    var months by remember { mutableStateOf<List<ExportRange>>(emptyList()) }
    var range by remember { mutableStateOf(fixed[0]) }
    var estimate by remember { mutableStateOf<Long?>(null) }
    var perMonth by remember { mutableStateOf(true) }
    var smallFiles by remember { mutableStateOf(true) }
    var includeDb by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        months = runCatching {
            withContext(Dispatchers.IO) {
                store.closedTrips()
                    .map { YearMonth.from(Instant.ofEpochMilli(it.startMs).atZone(zone)) }
                    .distinct().sortedDescending()
                    .map { ym ->
                        val a = ym.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
                        val b = ym.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
                        ExportRange(ym.toString(), a, b)
                    }
            }
        }.getOrElse { e ->
            error = "Could not load trips: ${e.message ?: e.javaClass.simpleName}"
            emptyList()
        }
    }
    LaunchedEffect(range) {
        estimate = null
        estimate = runCatching { withContext(Dispatchers.IO) { manager.estimateRows(range.fromMs, range.toMs) } }.getOrNull()
    }
    val offerPerMonth = (estimate ?: 0L) > PER_MONTH_THRESHOLD
    // One workbook of this many rows can pass an upload limit: offer several smaller ones instead.
    val offerSmallFiles = (estimate ?: 0L) > ExportManager.SMALL_FILE_ROWS

    fun start(kind: Kind) {
        result = null
        error = null
        progress = "Starting..."
        job = scope.launch {
            val onProgress: (ExportProgress) -> Unit = { p -> progress = "${p.stage}: trip ${p.trip} of ${p.of}" }
            try {
                val stamp = LocalDateTime.now(zone).format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
                val (uris, mime) = withContext(Dispatchers.IO) {
                    when {
                        kind == Kind.Zip -> listOf(saveZip(context, manager, range, includeDb, "fit-logger-$stamp.zip", onProgress)) to ExportFiles.MIME_ZIP
                        // Decided from the trips themselves, not from the estimate on screen, which may not be there yet.
                        kind == Kind.Workbook && smallFiles -> {
                            val ranges = manager.smallFileRanges(range.fromMs, range.toMs)
                            ranges.mapIndexed { i, (a, b) ->
                                val name = if (ranges.size == 1) "fit-logger-$stamp.xlsx" else "fit-logger-$stamp-part${i + 1}of${ranges.size}.xlsx"
                                ExportFiles.save(context, name, ExportFiles.MIME_XLSX) { out ->
                                    manager.writeWorkbook(out, a, b, tripEventsToMs = range.toMs) { p ->
                                        onProgress(if (ranges.size == 1) p else p.copy(stage = "File ${i + 1} of ${ranges.size}, ${p.stage}"))
                                    }
                                }
                            } to ExportFiles.MIME_XLSX
                        }
                        offerPerMonth && perMonth -> {
                            val ranges = manager.monthsWithTrips(range.fromMs, range.toMs, zone)
                            ranges.mapIndexed { i, (a, b) ->
                                val ym = YearMonth.from(Instant.ofEpochMilli(a).atZone(zone))
                                ExportFiles.save(context, "fit-logger-$ym.xlsx", ExportFiles.MIME_XLSX) { out ->
                                    manager.writeWorkbook(out, a, b, tripEventsToMs = range.toMs) { p -> onProgress(p.copy(stage = "Month ${i + 1} of ${ranges.size}, ${p.stage}")) }
                                }
                            } to ExportFiles.MIME_XLSX
                        }
                        else -> listOf(
                            ExportFiles.save(context, "fit-logger-$stamp.xlsx", ExportFiles.MIME_XLSX) { out ->
                                manager.writeWorkbook(out, range.fromMs, range.toMs, onProgress = onProgress)
                            },
                        ) to ExportFiles.MIME_XLSX
                    }
                }
                result = if (uris.isEmpty()) "No trips in this range." else "Saved ${uris.size} file(s) to ${ExportFiles.RELATIVE_DIR}"
                if (uris.isNotEmpty()) ExportFiles.share(context, uris, mime)
            } catch (e: CancellationException) {
                result = "Export cancelled."
                throw e
            } catch (e: Exception) {
                error = "Export failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                progress = null
                job = null
            }
        }
    }

    val running = job != null
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back to trips") }
        Text("Export", style = MaterialTheme.typography.headlineMedium)
        Text("Trips", style = MaterialTheme.typography.titleMedium)
        (fixed + months).forEach { r ->
            Row(
                Modifier.fillMaxWidth().selectable(selected = r == range, enabled = !running, role = Role.RadioButton) { range = r },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = r == range, onClick = null, enabled = !running)
                Text(r.label, Modifier.padding(start = 8.dp), fontSize = 18.sp)
            }
        }
        estimate?.let { Text("About ${"%,d".format(it)} rows of per-second readings.", fontSize = 15.sp) }
        if (offerSmallFiles) {
            CheckRow("Small files for uploading: several smaller workbooks instead of one big one (Excel workbook only)", smallFiles, !running) { smallFiles = it }
        }
        if (offerPerMonth && !(offerSmallFiles && smallFiles)) {
            CheckRow("One workbook per month (Excel workbook only)", perMonth, !running) { perMonth = it }
        }
        CheckRow("Include database file (Full zip only)", includeDb, !running) { includeDb = it }
        Button(onClick = { start(Kind.Workbook) }, enabled = !running, modifier = Modifier.fillMaxWidth()) { Text("Excel workbook") }
        Button(onClick = { start(Kind.Zip) }, enabled = !running, modifier = Modifier.fillMaxWidth()) { Text("Full zip") }
        progress?.let {
            Text(it, fontSize = 16.sp)
            OutlinedButton(onClick = { job?.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        }
        result?.let { Text(it, fontSize = 16.sp) }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text("Files are saved to ${ExportFiles.RELATIVE_DIR} on the phone (copy them by USB) and offered to share.", fontSize = 14.sp)
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, Modifier.padding(start = 8.dp), fontSize = 16.sp)
    }
}

/**
 * Full zip; with [includeDb] a `VACUUM INTO` copy of the database goes in from cacheDir and is deleted afterwards
 * (refused while logging, and when cacheDir's filesystem lacks twice the database's size).
 */
private suspend fun saveZip(
    context: Context,
    manager: ExportManager,
    range: ExportRange,
    includeDb: Boolean,
    name: String,
    onProgress: (ExportProgress) -> Unit,
): Uri {
    val db = if (includeDb) File(context.cacheDir, "fit-export.db") else null
    // VACUUM INTO holds the writer connection for its whole run and would stall a recording trip.
    if (db != null && !TripService.isIdle()) throw IllegalStateException("Stop logging first")
    try {
        db?.let {
            it.delete()
            BackupSpace.check(context.getDatabasePath(FitDatabase.NAME), context.cacheDir)
            FitDatabase.get(context).snapshotTo(it)
        }
        return ExportFiles.save(context, name, ExportFiles.MIME_ZIP) { out ->
            manager.writeZip(out, range.fromMs, range.toMs, db, onProgress)
        }
    } finally {
        db?.delete()
    }
}
