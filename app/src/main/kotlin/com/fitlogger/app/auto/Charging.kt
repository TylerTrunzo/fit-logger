package com.fitlogger.app.auto

/** What to enqueue as the unique `"charging"` job (requires charging) after the policy saw a trigger. */
sealed interface ChargingJob {
    /** Enqueue a job that runs [delayMs] from now, as soon as the phone is charging. */
    data class After(val delayMs: Long) : ChargingJob

    /** Enqueue nothing: the next job is armed once the phone is seen not charging ([rearmOnNotCharging]). */
    data object WaitForUnplug : ChargingJob
}

/** Delay before a charging job may fire again while still plugged in on Wi-Fi (home), where nothing is started. */
private const val WIFI_RECHECK_MS = 15 * 60_000L

/**
 * After a charging job fired: on Wi-Fi (home, nothing was started) look again in 15 min, in case the phone moved to
 * the car without being unplugged; off Wi-Fi a probe ran, so wait until the phone is seen unplugged.
 */
fun nextChargingJob(onWifi: Boolean): ChargingJob = if (onWifi) ChargingJob.After(WIFI_RECHECK_MS) else ChargingJob.WaitForUnplug

/** The phone was seen not charging: arm the job now; it fires at the next plug-in (the new plug-in counts again). */
fun rearmOnNotCharging(): ChargingJob.After = ChargingJob.After(0)
