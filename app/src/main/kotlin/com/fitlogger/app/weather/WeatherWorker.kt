package com.fitlogger.app.weather

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.Worker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.app.ui.Prefs
import java.util.concurrent.TimeUnit

private const val TAG = "WeatherWorker"
private const val DAILY_WORK = "weather_daily"
private const val AFTER_TRIP_WORK = "weather_after_trip"

private fun wifiOnly() = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()

/** Schedules the daily weather backfill (unique, KEEP, Wi-Fi only). Idempotent: called next to scheduleBackups. */
fun scheduleWeather(context: Context) {
    runCatching {
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            DAILY_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WeatherWorker>(24, TimeUnit.HOURS)
                .setConstraints(wifiOnly()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES).build(),
        )
    }.onFailure { Log.w(TAG, "daily weather worker not scheduled", it) }
}

/** Queues one backfill run for when Wi-Fi is available (after a trip closes, or when the setting is turned on). No-op while weather is off. */
fun enqueueWeatherNow(context: Context) {
    if (!Prefs.weatherOn(context)) return
    runCatching {
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            AFTER_TRIP_WORK,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<WeatherWorker>()
                .setConstraints(wifiOnly()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES).build(),
        )
    }.onFailure { Log.w(TAG, "weather job not queued", it) }
}

/** Fetches weather for closed trips that lack it. Runs on WorkManager's background thread; does nothing while the setting is off. */
class WeatherWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (!Prefs.weatherOn(ctx)) return Result.success()
        return try {
            val fetch = WeatherFetch(RoomTripStore.get(ctx), ::weatherHttpGet, { System.currentTimeMillis() }) { id, e ->
                Log.w(TAG, "weather for trip $id not fetched; will retry", e)
            }
            fetch.runOnce()
            if (fetch.failed > 0) Result.retry() else Result.success()
        } catch (e: Exception) {
            Log.w(TAG, "weather backfill failed", e)
            Result.retry()
        }
    }
}
