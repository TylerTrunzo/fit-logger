package com.fitlogger.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fitlogger.app.TripService
import com.fitlogger.app.backup.BackupInfo
import com.fitlogger.app.backup.BackupManager
import com.fitlogger.app.backup.BackupSpace
import com.fitlogger.app.backup.RestorePlan
import com.fitlogger.app.data.FitDatabase
import com.fitlogger.app.export.ExportFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

/** Phone-local "yyyy-MM-dd HH:mm" for a backup time (backups are about this phone, so its current zone is right). */
private fun localTime(epochMs: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(epochMs))

private fun localTime(isoUtc: String): String = runCatching { localTime(Instant.parse(isoUtc).toEpochMilli()) }.getOrDefault(isoUtc)

/** Settings → Backups: last backup, Back up now, Restore from backup… (system picker), and the list of backups. */
@Composable
fun BackupsScreen(resumeTick: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { BackupManager.get(context) }
    val tripStatus by TripService.status.collectAsState()
    val busy = tripStatus.let { !TripService.isIdle() }

    var refresh by remember { mutableIntStateOf(0) }
    var backups by remember { mutableStateOf<List<BackupInfo>?>(null) }
    var lastMs by remember { mutableStateOf<Long?>(null) }
    var dbBytes by remember { mutableStateOf<Long?>(null) }
    var working by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<RestorePlan.Ready?>(null) }
    var newBackup by remember { mutableStateOf<Uri?>(null) }

    /** Hands the backup file itself (already in Downloads) to the share sheet: no copy is made. */
    fun share(uri: Uri) {
        try {
            ExportFiles.share(context, listOf(uri), ExportFiles.MIME_ZIP, title = "Share backup")
        } catch (e: Exception) {
            message = "Could not share the backup: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    LaunchedEffect(resumeTick, refresh) {
        lastMs = Prefs.lastBackupMs(context)
        dbBytes = runCatching { withContext(Dispatchers.IO) { BackupSpace.dbBytes(context.getDatabasePath(FitDatabase.NAME)) } }.getOrNull()
        backups = try {
            withContext(Dispatchers.IO) { manager.list() }
        } catch (e: Exception) {
            message = "Could not list backups: ${e.message ?: e.javaClass.simpleName}"
            emptyList()
        }
    }

    fun startRestore(uri: Uri) {
        if (!TripService.isIdle()) {
            message = "Stop logging first"
            return
        }
        working = "Checking the backup..."
        message = null
        scope.launch {
            try {
                when (val plan = withContext(Dispatchers.IO) { manager.prepareRestore(uri) }) {
                    is RestorePlan.Ready -> pending = plan
                    is RestorePlan.Refused -> message = plan.message
                }
            } finally {
                working = null
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { startRestore(it) } }

    pending?.let { plan ->
        AlertDialog(
            onDismissRequest = {
                pending = null
                scope.launch(Dispatchers.IO) { manager.discard() }
            },
            title = { Text("Restore from backup?") },
            text = {
                Text(
                    "Replace all data on this phone with the backup from ${localTime(plan.manifest.createdUtc)}? " +
                        "Current data is kept as a safety copy until the next restore.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    working = "Restoring... the app restarts when done."
                    scope.launch {
                        // Returns only when it refused or failed; on success the process restarts.
                        val error = withContext(Dispatchers.IO) { manager.commitRestore(plan) }
                        working = null
                        message = error
                        if (error != null) withContext(Dispatchers.IO) { manager.discard() }
                    }
                }) { Text("Replace") }
            },
            dismissButton = {
                TextButton(onClick = {
                    pending = null
                    scope.launch(Dispatchers.IO) { manager.discard() }
                }) { Text("Cancel") }
            },
        )
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back") }
        StorageBanner(resumeTick to refresh)
        Text("Backups", style = MaterialTheme.typography.headlineMedium)
        Text("Last backup: " + (lastMs?.let { localTime(it) } ?: "never"))
        Text(
            "Database: " + (dbBytes?.let { formatMb(it) } ?: "...") +
                " · Backups: " + (backups?.let { l -> "${formatMb(l.sumOf { it.sizeBytes })} in ${l.size}" } ?: "..."),
        )
        Text(
            "A backup is made automatically once a day after a new trip (not while logging), and saved to ${ExportFiles.BACKUP_DIR}. " +
                "The 7 newest and the newest of each of the last 12 months are kept.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "A backup kept only on this phone is lost with the phone, so share it somewhere else now and then.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Button(
            enabled = working == null,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                if (busy) {
                    message = "Stop logging first"
                    return@Button
                }
                working = "Backing up..."
                message = null
                newBackup = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        manager.backupNow().also { r -> if (r.isSuccess) runCatching { manager.pruneNow() } }
                    }
                    message = result.fold(
                        onSuccess = { "Backup saved to ${ExportFiles.BACKUP_DIR}" },
                        onFailure = { if (it is IllegalStateException) (it.message ?: "Stop logging first") else "Could not back up: ${it.message ?: it.javaClass.simpleName}" },
                    )
                    newBackup = result.getOrNull()
                    working = null
                    refresh++
                }
            },
        ) { Text("Back up now") }

        OutlinedButton(
            enabled = working == null,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                if (busy) message = "Stop logging first"
                else picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
            },
        ) { Text("Restore from backup…") }

        working?.let { Text(it) }
        message?.let { Text(it, color = if (it.startsWith("Backup saved")) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error) }

        newBackup?.let { uri ->
            Button(onClick = { share(uri) }, modifier = Modifier.fillMaxWidth()) { Text("Share this new backup") }
        }

        Text("Backups on this phone", style = MaterialTheme.typography.titleMedium)
        val list = backups
        when {
            list == null -> Text("Loading...")
            list.isEmpty() -> Text("No backups yet. Backups from an earlier install can be picked with \"Restore from backup…\".")
            else -> {
                // The new backup's own button above already shares the latest one.
                if (newBackup == null) {
                    OutlinedButton(onClick = { share(manager.uri(list.first())) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Share latest backup")
                    }
                }
                Text("Tap a backup to restore it.", style = MaterialTheme.typography.bodyMedium)
                list.forEach { b ->
                    Card(Modifier.fillMaxWidth().clickable(enabled = working == null) { startRestore(manager.uri(b)) }) {
                        Row(
                            Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(localTime(b.createdMs), fontSize = 18.sp)
                            Text(formatMb(b.sizeBytes), fontSize = 18.sp)
                            TextButton(onClick = { share(manager.uri(b)) }) { Text("Share") }
                        }
                    }
                }
            }
        }
    }
}

private fun formatMb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
