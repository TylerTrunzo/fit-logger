package com.fitlogger.app.auto

import android.Manifest
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.fitlogger.app.TripService
import com.fitlogger.app.ui.Prefs
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/*
 * Hands-free start. Every trigger source is cheap while waiting: activity transitions and the car's Bluetooth are
 * pushed by the system (no polling here), and the fallback worker runs at WorkManager's 15 min minimum. Each source
 * feeds AutoStartPolicy through AutoStartState and turns the decision into a TripService command.
 */

private const val TAG = "AutoStart"
private const val FALLBACK_WORK = "auto_start_fallback"
private const val CHARGING_WORK = "charging"
/** Transition events older than this (e.g. replayed after re-registering) are not acted on. */
internal const val MAX_EVENT_AGE_MS = 2 * 60_000L

private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "auto-start").apply { isDaemon = true } }

/**
 * Registers the triggers that need registering: the periodic fallback (unique, KEEP, 15 min), the charging job
 * (unique "charging"; KEEP here so opening the app never disturbs a pending one; armed only while not charging) and, when
 * ACTIVITY_RECOGNITION is granted, IN_VEHICLE enter/exit transitions. The car Bluetooth and boot receivers are in the
 * manifest. Idempotent: called from [BootReceiver] and MainActivity.onCreate.
 */
fun registerAll(context: Context) {
    val ctx = context.applicationContext
    runCatching {
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            FALLBACK_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<FallbackWorker>(15, TimeUnit.MINUTES).build(),
        )
    }.onFailure { Log.w(TAG, "fallback worker not scheduled", it) }
    runCatching { enqueueCharging(ctx, chargingJobOnRegister(isCharging(ctx)), ExistingWorkPolicy.KEEP) }
        .onFailure { Log.w(TAG, "charging job not scheduled", it) }
    registerActivityTransitions(ctx)
}

private fun registerActivityTransitions(ctx: Context) {
    if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
        return // asked for by setup (Task 10); the other triggers still work
    }
    val transitions = listOf(ActivityTransition.ACTIVITY_TRANSITION_ENTER, ActivityTransition.ACTIVITY_TRANSITION_EXIT).map {
        ActivityTransition.Builder().setActivityType(DetectedActivity.IN_VEHICLE).setActivityTransition(it).build()
    }
    // Mutable: Play services fills in the transition result. Same request code and intent each time → replaces.
    val pi = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, ActivityTransitionReceiver::class.java),
        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    try {
        ActivityRecognition.getClient(ctx)
            .requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), pi)
            .addOnFailureListener { Log.w(TAG, "activity transitions not registered", it) }
    } catch (e: SecurityException) {
        Log.w(TAG, "activity transitions not registered", e)
    }
}

/** Runs [t] through the policy and carries out the decision. Blocking (prefs, maybe a DB write): not on the main thread. */
internal fun handleTrigger(context: Context, t: Trigger) {
    val ctx = context.applicationContext
    executeDecision(ctx, AutoStartState.apply(ctx, t))
}

/**
 * Carries out what the policy decided: starts or stops the probe in TripService. Returns whether a probe start was
 * issued and accepted. Also safe on the main thread when the decision comes from [AutoStartState.onIdle] (a probe or
 * nothing): [AutoStartState.apply] writes with `apply()` on the main thread and its DB writes go to the io executor.
 */
internal fun executeDecision(ctx: Context, decision: Decision): Boolean = when (val d = decision) {
    is Decision.Probe -> startProbe(ctx, d.windowMs, d.intervalMs)
    Decision.SingleAttempt -> startProbe(ctx, 0, AutoStartPolicy.PROBE_INTERVAL_MS)
    Decision.StopProbe -> { stopProbe(ctx); false }
    Decision.EndWatch -> { endWatch(ctx); false }
    Decision.Ignore -> false
}

private fun startProbe(ctx: Context, windowMs: Long, intervalMs: Long): Boolean {
    val adapter = ctx.getSharedPreferences(TripService.ADAPTER_PREFS, Context.MODE_PRIVATE)
        .getString(TripService.PREF_DEVICE, null)
    if (adapter.isNullOrEmpty()) return false // nothing to look for yet
    val intent = Intent(ctx, TripService::class.java)
        .setAction(TripService.ACTION_PROBE)
        .putExtra(TripService.EXTRA_WINDOW_MS, windowMs)
        .putExtra(TripService.EXTRA_INTERVAL_MS, intervalMs)
    return startTripServiceOrRecord(ctx, intent)
}

/**
 * Starts TripService in the foreground with [intent]; a refused background start is recorded with
 * [AutoStartState.recordBlocked] (Live screen and a `note` event). Returns whether the start was accepted.
 */
internal fun startTripServiceOrRecord(context: Context, intent: Intent): Boolean {
    val ctx = context.applicationContext
    return try {
        // From the background this relies on the battery-optimization exemption (or a system exemption such as an
        // activity-transition delivery); ForegroundServiceStartNotAllowedException is an IllegalStateException.
        ContextCompat.startForegroundService(ctx, intent)
        AutoStartState.clearBlocked(ctx)
        true
    } catch (e: IllegalStateException) {
        AutoStartState.recordBlocked(ctx, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        false
    } catch (e: SecurityException) {
        AutoStartState.recordBlocked(ctx, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        false
    }
}

/** Ends a probe only: TripService ignores this while connected, so a trip is never ended by it. */
private fun stopProbe(ctx: Context) {
    val intent = Intent(ctx, TripService::class.java)
        .setAction(TripService.ACTION_STOP)
        .putExtra(TripService.EXTRA_ONLY_IF_PROBING, true)
    // startService (not startForegroundService): if the service is not running there is nothing to stop, and the
    // background refusal that follows is the right outcome.
    runCatching { ctx.startService(intent) }
}

/** Ends the post-trip watch: TripService stops only while it waits for the engine with no trip open. */
private fun endWatch(ctx: Context) {
    val intent = Intent(ctx, TripService::class.java)
        .setAction(TripService.ACTION_STOP)
        .putExtra(TripService.EXTRA_ONLY_IF_WAITING, true)
    runCatching { ctx.startService(intent) } // not running → nothing to end
}

/** The unique "charging" job: runs [ChargingWorker] once the phone is charging, after [job]'s delay. */
private fun enqueueCharging(ctx: Context, job: ChargingJob, policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE) {
    val delayMs = (job as? ChargingJob.After)?.delayMs ?: return // WaitForUnplug: armed by the not-charging check
    val request = OneTimeWorkRequestBuilder<ChargingWorker>()
        .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
        .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
        .build()
    WorkManager.getInstance(ctx).enqueueUniqueWork(CHARGING_WORK, policy, request)
}

private fun isCharging(ctx: Context): Boolean =
    (ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).isCharging

/** True when the active network is Wi-Fi (the car has none, so Wi-Fi means home). Needs ACCESS_NETWORK_STATE. */
private fun onWifi(ctx: Context): Boolean {
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
}

/**
 * If the phone is not charging: tells the policy (so the next plug-in counts as new) and arms the charging job.
 * Called by the fallback worker and when a TripService session ends.
 */
internal fun noteNotChargingIfUnplugged(context: Context) {
    val ctx = context.applicationContext
    if (isCharging(ctx)) return
    AutoStartState.apply(ctx, Trigger.NotCharging)
    enqueueCharging(ctx, rearmOnNotCharging())
}

/** goAsync + a background thread, so the receiver may touch prefs and the database. */
private fun BroadcastReceiver.runAsync(block: () -> Unit) {
    val pending = goAsync()
    worker.execute {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "trigger failed", e)
        } finally {
            pending.finish()
        }
    }
}

/** IN_VEHICLE enter / exit from Play services activity recognition (registered by [registerAll]). */
class ActivityTransitionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!ActivityTransitionResult.hasResult(intent)) return
        val result = ActivityTransitionResult.extractResult(intent) ?: return
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val batch = result.transitionEvents
            .filter { it.activityType == DetectedActivity.IN_VEHICLE }
            .map { VehicleTransition(it.elapsedRealTimeNanos, it.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER) }
        // Only the newest event counts: an enter + exit pair in one batch must not leave a 15 min probe running.
        val trigger = newestVehicleTrigger(batch, nowNanos, MAX_EVENT_AGE_MS) ?: return
        val ctx = context.applicationContext
        runAsync { handleTrigger(ctx, trigger) }
    }
}

/**
 * ACL connect / disconnect of the car's own Bluetooth device (address under [AutoStartState.PREF_CAR_BT_ADDRESS],
 * chosen in Settings; empty = off). Manifest-registered and exported: the Bluetooth stack is not the system uid.
 * Both actions are protected broadcasts, so other apps cannot fake them.
 */
class CarBluetoothReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val trigger = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> Trigger.CarBtConnected
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> Trigger.CarBtDisconnected
            else -> return
        }
        val ctx = context.applicationContext
        val car = ctx.getSharedPreferences(AutoStartState.PREFS, Context.MODE_PRIVATE)
            .getString(AutoStartState.PREF_CAR_BT_ADDRESS, null)
        if (car.isNullOrEmpty()) return
        val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
        val adapter = ctx.getSharedPreferences(TripService.ADAPTER_PREFS, Context.MODE_PRIVATE)
            .getString(TripService.PREF_DEVICE, null)
        if (!acceptCarEvent(device.address, car, adapter)) return
        runAsync { handleTrigger(ctx, trigger) }
    }
}

/** After a reboot or an app update (both drop activity-transition registrations): forget stale state, re-register. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val ctx = context.applicationContext
        runAsync {
            handleTrigger(ctx, Trigger.Boot)
            registerAll(ctx)
            com.fitlogger.app.backup.scheduleBackups(ctx)
            com.fitlogger.app.weather.scheduleWeather(ctx)
        }
    }
}

/** The 15 min fallback for when neither activity recognition nor the car's Bluetooth fired: one connection attempt. */
class FallbackWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        runCatching { noteNotChargingIfUnplugged(applicationContext) }
            .onFailure { Log.w(TAG, "not-charging check failed", it) }
        runCatching { handleTrigger(applicationContext, Trigger.Periodic) }
            .onFailure { Log.w(TAG, "periodic trigger failed", it) }
        return Result.success()
    }
}

/** Fires when the phone is charging (a plug-in): one [Trigger.ChargingStarted], then re-armed per [nextChargingJob]. */
class ChargingWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        runCatching {
            val wifi = onWifi(ctx)
            chargingTrigger(wifi, Prefs.chargingStart(ctx))?.let { handleTrigger(ctx, it) }
            enqueueCharging(ctx, nextChargingJob(wifi))
        }.onFailure { Log.w(TAG, "charging trigger failed", it) }
        return Result.success()
    }
}
