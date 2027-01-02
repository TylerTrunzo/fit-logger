package com.fitlogger.app.ui

import android.app.DatePickerDialog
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.fitlogger.app.export.ExportChoice
import com.fitlogger.app.export.ExportFiles
import com.fitlogger.app.export.ExportManager
import com.fitlogger.app.export.ExportPreview
import com.fitlogger.app.export.ExportRange
import com.fitlogger.app.export.ExportRanges
import com.fitlogger.app.export.ExportProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Long: start time of the newest trip ever exported, for the "Since last export" shortcut. */
private const val KEY_LAST_EXPORTED_TRIP_MS = "export_newest_trip_start_ms"
private val DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy")
private val MOMENT_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM HH:mm")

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
    val prefs = remember { Prefs.app(context) }
    // Read when a choice is made, so a screen left open past midnight still counts the new day.
    fun today(): LocalDate = LocalDate.now(zone)
    // Start of the newest trip ever exported; null until the first export.
    var lastExported by remember {
        mutableStateOf(prefs.getLong(KEY_LAST_EXPORTED_TRIP_MS, -1L).takeIf { it >= 0 })
    }
    // The trips to export and the two days shown for them; null until the trips are read, and nothing can be tapped
    // before that, so the screen never shows other days than it would export.
    var choice by remember { mutableStateOf<ExportChoice?>(null) }
    var firstTripDay by remember { mutableStateOf<LocalDate?>(null) }
    var preview by remember { mutableStateOf<ExportPreview?>(null) }
    val estimate = preview?.seconds
    val range = choice?.range ?: ExportRanges.ALL
    var perMonth by remember { mutableStateOf(true) }
    var smallFiles by remember { mutableStateOf(true) }
    // Off each time the screen opens: the normal export is what the master workbook and the upload limit expect.
    var detailed by remember { mutableStateOf(false) }
    var includeDb by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun pickDay(shown: LocalDate, onPicked: (LocalDate) -> Unit) {
        DatePickerDialog(context, { _, y, m, d -> onPicked(LocalDate.of(y, m + 1, d)) }, shown.year, shown.monthValue - 1, shown.dayOfMonth).show()
    }

    LaunchedEffect(Unit) {
        // Opens on the trips not exported yet when there are any, else on everything.
        try {
            val (first, newTrips) = withContext(Dispatchers.IO) {
                manager.preview(0L, Long.MAX_VALUE).firstStartMs to (lastExported?.let { manager.preview(it + 1, Long.MAX_VALUE).trips } ?: 0)
            }
            firstTripDay = first?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            choice = ExportChoice.initial(lastExported, newTrips, firstTripDay, today(), zone)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "Could not load trips: ${e.message ?: e.javaClass.simpleName}"
        }
    }
    LaunchedEffect(choice?.range) {
        preview = null
        val r = choice?.range ?: return@LaunchedEffect
        try {
            preview = withContext(Dispatchers.IO) { manager.preview(r.fromMs, r.toMs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "Could not count trips: ${e.message ?: e.javaClass.simpleName}"
        }
    }
    val offerPerMonth = (estimate ?: 0L) > PER_MONTH_THRESHOLD
    // One workbook of this many rows can pass an upload limit: offer several smaller ones instead.
    val smallFileSeconds = if (detailed) ExportManager.DETAILED_SMALL_FILE_SECONDS else ExportManager.SMALL_FILE_ROWS
    val offerSmallFiles = (estimate ?: 0L) > smallFileSeconds
    val binMs = if (detailed) ExportManager.DETAILED_BIN_MS else 1000L

    fun start(kind: Kind) {
        result = null
        error = null
        progress = "Starting..."
        job = scope.launch {
            val onProgress: (ExportProgress) -> Unit = { p -> progress = "${p.stage}: trip ${p.trip} of ${p.of}" }
            var newest: Long? = null
            var skipped = 0
            try {
                // A detailed workbook says so in its name, so it is not taken for the normal one later.
                val tag = if (detailed) "-detail" else ""
                val stamp = LocalDateTime.now(zone).format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
                val (uris, mime) = withContext(Dispatchers.IO) {
                    // Read before writing: a trip that closes while the files are written is not in them.
                    newest = manager.preview(range.fromMs, range.toMs).lastStartMs
                    // Trips between the ones already exported and this export's first moment: left out by this export.
                    skipped = lastExported?.let { if (range.fromMs > it + 1) manager.preview(it + 1, range.fromMs).trips else 0 } ?: 0
                    when {
                        kind == Kind.Zip -> listOf(saveZip(context, manager, range, includeDb, "fit-logger-$stamp.zip", onProgress)) to ExportFiles.MIME_ZIP
                        // Decided from the trips themselves, not from the estimate on screen, which may not be there yet.
                        kind == Kind.Workbook && smallFiles -> {
                            val ranges = manager.smallFileRanges(range.fromMs, range.toMs, smallFileSeconds)
                            ranges.mapIndexed { i, (a, b) ->
                                val name = if (ranges.size == 1) "fit-logger-$stamp$tag.xlsx" else "fit-logger-$stamp$tag-part${i + 1}of${ranges.size}.xlsx"
                                ExportFiles.save(context, name, ExportFiles.MIME_XLSX) { out ->
                                    manager.writeWorkbook(out, a, b, tripEventsToMs = range.toMs, binMs = binMs) { p ->
                                        onProgress(if (ranges.size == 1) p else p.copy(stage = "File ${i + 1} of ${ranges.size}, ${p.stage}"))
                                    }
                                }
                            } to ExportFiles.MIME_XLSX
                        }
                        offerPerMonth && perMonth -> {
                            val ranges = manager.monthsWithTrips(range.fromMs, range.toMs, zone)
                            ranges.mapIndexed { i, (a, b) ->
                                val ym = YearMonth.from(Instant.ofEpochMilli(a).atZone(zone))
                                ExportFiles.save(context, "fit-logger-$ym$tag.xlsx", ExportFiles.MIME_XLSX) { out ->
                                    manager.writeWorkbook(out, a, b, tripEventsToMs = range.toMs, binMs = binMs) { p -> onProgress(p.copy(stage = "Month ${i + 1} of ${ranges.size}, ${p.stage}")) }
                                }
                            } to ExportFiles.MIME_XLSX
                        }
                        else -> listOf(
                            ExportFiles.save(context, "fit-logger-$stamp$tag.xlsx", ExportFiles.MIME_XLSX) { out ->
                                manager.writeWorkbook(out, range.fromMs, range.toMs, binMs = binMs, onProgress = onProgress)
                            },
                        ) to ExportFiles.MIME_XLSX
                    }
                }
                result = if (uris.isEmpty()) "No trips in this range." else "Saved ${uris.size} file(s) to ${ExportFiles.RELATIVE_DIR}"
                if (uris.isNotEmpty()) {
                    // Remembered once the files are saved, for the "Since last export" shortcut.
                    ExportRanges.newestExported(lastExported, newest, skipped)?.let {
                        prefs.edit().putLong(KEY_LAST_EXPORTED_TRIP_MS, it).apply()
                        lastExported = it
                    }
                    ExportFiles.share(context, uris, mime)
                }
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
    // Nothing to tap until the trips are read; while an export runs the choice is fixed.
    val ready = choice != null && !running
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back to trips") }
        Text("Export", style = MaterialTheme.typography.headlineMedium)
        Text("Trips", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { choice = ExportChoice.all(firstTripDay, today()) }, enabled = ready, modifier = Modifier.weight(1f)) { Text("All") }
            OutlinedButton(onClick = { choice = ExportChoice.lastDays(7, today(), zone) }, enabled = ready, modifier = Modifier.weight(1f)) { Text("Last 7 days") }
        }
        OutlinedButton(
            onClick = { lastExported?.let { choice = ExportChoice.since(it, today(), zone) } },
            enabled = ready && lastExported != null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (lastExported == null) "Since last export (none yet)" else "Since last export") }
        val shown = choice
        OutlinedButton(
            onClick = { shown?.let { c -> pickDay(c.fromDay) { choice = ExportChoice.days(it, c.toDay, zone) } } },
            enabled = ready, modifier = Modifier.fillMaxWidth(),
        ) { Text("From  ${shown?.fromDay?.format(DAY_FORMAT) ?: "..."}", fontSize = 18.sp) }
        OutlinedButton(
            onClick = { shown?.let { c -> pickDay(c.toDay) { choice = ExportChoice.days(c.fromDay, it, zone) } } },
            enabled = ready, modifier = Modifier.fillMaxWidth(),
        ) { Text("To  ${shown?.toDay?.format(DAY_FORMAT) ?: "..."}", fontSize = 18.sp) }
        Text(preview?.text() ?: "Counting trips...", fontSize = 16.sp)
        Text(
            shown?.sinceMs?.let {
                "Only trips that started after ${Instant.ofEpochMilli(it).atZone(zone).format(MOMENT_FORMAT)}: everything up to then was already exported."
            } ?: "Trips are chosen by the day they started, so a drive past midnight stays whole.",
            fontSize = 14.sp,
        )
        CheckRow("More detail: up to 5 rows a second instead of 1, so quick changes are not averaged away. Files get 2 to 3 times bigger (Excel workbook only)", detailed, !running) { detailed = it }
        if (offerSmallFiles) {
            CheckRow("Small files for uploading: several smaller workbooks instead of one big one (Excel workbook only)", smallFiles, !running) { smallFiles = it }
        }
        if (offerPerMonth && !(offerSmallFiles && smallFiles)) {
            CheckRow("One workbook per month (Excel workbook only)", perMonth, !running) { perMonth = it }
        }
        CheckRow("Include database file (Full zip only)", includeDb, !running) { includeDb = it }
        Button(onClick = { start(Kind.Workbook) }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text("Excel workbook") }
        Button(onClick = { start(Kind.Zip) }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text("Full zip") }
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
