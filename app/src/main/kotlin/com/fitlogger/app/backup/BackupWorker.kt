package com.fitlogger.app.backup

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.app.ui.Prefs
import java.util.concurrent.TimeUnit

private const val TAG = "BackupWorker"
private const val BACKUP_WORK = "auto_backup"

/** Schedules the daily backup (unique, KEEP, battery not low). Idempotent: called next to registerAll. */
fun scheduleBackups(context: Context) {
    runCatching {
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            BACKUP_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<BackupWorker>(24, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build(),
        )
    }.onFailure { Log.w(TAG, "backup worker not scheduled", it) }
}

/** True when a trip ended after the last backup's snapshot (or there was never a backup and a trip has ended). */
internal fun backupDue(lastTripEndMs: Long?, lastBackupMs: Long?): Boolean =
    lastTripEndMs != null && (lastBackupMs == null || lastTripEndMs > lastBackupMs)

/** The daily automatic backup: skipped when no trip ended since the last one; prunes after a successful backup. */
class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        return try {
            if (!backupDue(RoomTripStore.get(ctx).lastTripEndMs(), Prefs.lastBackupMs(ctx))) return Result.success()
            val manager = BackupManager.get(ctx)
            manager.backupNow().getOrThrow()
            runCatching { manager.pruneNow() }.onFailure { Log.w(TAG, "prune failed", it) }
            Result.success()
        } catch (e: Exception) {
            Log.w(TAG, "automatic backup failed", e)
            Result.retry()
        }
    }
}
