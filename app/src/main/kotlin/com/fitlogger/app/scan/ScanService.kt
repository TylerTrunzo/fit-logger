package com.fitlogger.app.scan

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.fitlogger.app.BluetoothSppTransport
import com.fitlogger.app.CaptureService
import com.fitlogger.app.MainActivity
import com.fitlogger.app.TripService
import com.fitlogger.app.auto.AutoStartState
import com.fitlogger.app.auto.Trigger
import com.fitlogger.app.auto.handleTrigger
import com.fitlogger.app.auto.startTripServiceOrRecord
import com.fitlogger.app.data.FitDatabase
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.app.data.ScanDao
import com.fitlogger.app.data.ScanRunEntity
import com.fitlogger.obd.CaptureStatus
import com.fitlogger.obd.Dir
import com.fitlogger.obd.JsonlTranscriptSink
import com.fitlogger.obd.TranscriptEntry
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.scan.ScanKind
import com.fitlogger.obd.scan.ScanPlan
import com.fitlogger.obd.scan.ScanRunner
import com.fitlogger.obd.scan.ScanStatus
import com.fitlogger.obd.scan.ScanStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service that runs the Honda scan ([ScanRunner]) of the [ScanKind] named by [EXTRA_KIND] (the standard
 * scan or the full cluster scan) against the chosen adapter and stores it through [RoomScanSink]. Each kind keeps its
 * own runs: a start resumes the latest unfinished run of its kind. It owns the Bluetooth link while it runs and is
 * exclusive with trip logging and the diagnostic capture: a running capture refuses it, and a TripService session
 * (probing, waiting or recording) is stopped first; while it runs [isRunning] makes TripService refuse to start and the
 * auto-start policy is told [Trigger.ScanStarted].
 *
 * Every end (finished, paused, stopped, failed) writes `scan_stopped`, sets the run's status, tells the policy
 * [Trigger.ScanEnded] and releases the link and the wake lock. A pause because the car moved also starts TripService,
 * so the drive is recorded; any other end but `engine_off` asks TripService for a normal probe
 * ([ScanServiceLogic.afterEnd]), so a running engine is logged. A refused start is recorded like other refused starts;
 * one refused after it had already stopped trip logging asks for that probe too, so logging does not stay stopped.
 * Commands arrive on the main thread; all database and Bluetooth work runs on [Dispatchers.IO].
 */
class ScanService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Main thread only.
    private var job: Job? = null
    /** True once STOP cancelled [job]; a START arriving before it finishes then waits for it instead of being ignored. */
    private var stopRequested = false

    /** Start id of the START that owns the current run; stopSelf(id) only stops if no later command arrived. */
    @Volatile private var runStartId = 0
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    private val clock: () -> Long = System::currentTimeMillis

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val kind = ScanKind.of(intent.getStringExtra(EXTRA_KIND))
                val previous = job
                val duplicate = previous?.isActive == true && !stopRequested
                if (!enterForeground(if (duplicate) _kind.value else kind)) {
                    return failStart(startId, "Could not start the scan service in the foreground.", kind)
                }
                runStartId = startId
                // A START while a run is going (of either kind) changes nothing: the screen offers Stop meanwhile.
                if (duplicate) return START_NOT_STICKY
                stopRequested = false
                val run = nextRun.incrementAndGet()
                // From here TripService refuses to start (it checks on the main thread too).
                _kind.value = kind
                _running.value = true
                _lastError.value = null
                job = scope.launch { session(run, previous, kind) }
            }
            ACTION_STOP -> {
                stopRequested = true
                val j = job
                if (j?.isActive == true) {
                    j.cancel()
                } else {
                    stopSelf(startId)
                }
            }
            else -> if (job?.isActive != true) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun enterForeground(kind: ScanKind): Boolean = try {
        startForeground(
            NOTIFICATION_ID,
            buildNotification("${kindText(kind)} — connecting", ongoing = true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        true
    } catch (e: SecurityException) {
        Log.w(TAG, "foreground start refused", e)
        false
    } catch (e: IllegalStateException) {
        // Includes ForegroundServiceStartNotAllowedException.
        Log.w(TAG, "foreground start not allowed", e)
        false
    }

    private fun failStart(startId: Int, reason: String, kind: ScanKind): Int {
        if (job?.isActive == true) return START_NOT_STICKY // a scan is running; do not disturb it
        _kind.value = kind // the screen shows the reason under the scan that was asked for
        _lastError.value = reason
        // startForegroundService promised a startForeground call: make it if allowed, tolerate failure.
        try {
            startForeground(NOTIFICATION_ID, buildNotification(reason, ongoing = false))
            stopForeground(STOP_FOREGROUND_DETACH)
        } catch (e: Exception) {
            // Not allowed (e.g. missing permission); nothing more to do than stop.
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    // ---- session (IO) ----

    private suspend fun session(run: Long, previous: Job?, kind: ScanKind) {
        var dao: ScanDao? = null
        var runId: Long? = null
        var last: ScanStatus? = null
        var error: String? = null
        var transport: BluetoothSppTransport? = null
        var transcript: JsonlTranscriptSink? = null
        var started = false
        var stoppedTrip = false
        try {
            // A stopped run may still be unwinding (BluetoothSocket.connect is not cancellable); never overlap it.
            previous?.join()
            publish(run, null, kind)
            checkAdapterFree { stoppedTrip = true }?.let { setError(run, it); return }
            val (address, why) = adapterAddressOrRefusal()
            if (address == null) {
                setError(run, why ?: "No adapter selected.")
                return
            }
            // The policy's scanning flag is set only once the scan really runs; every end clears it ([finish]).
            runCatching { AutoStartState.apply(applicationContext, Trigger.ScanStarted) }
            started = true
            val d = FitDatabase.get(applicationContext).scans()
            dao = d
            val (id, resumed) = openRun(d, address, kind)
            runId = id
            writeEvent(SCAN_STARTED, startedDetail(id, kind, resumed))
            acquireWakeLock()
            // Appends on resume, so one run keeps one transcript.
            val tr = JsonlTranscriptSink(File(filesDir, "scans/$id.jsonl").apply { parentFile?.mkdirs() }, clock = clock)
            transcript = tr
            note(tr, "app ${appVersion()} ${kind.dbName} scan run $id ${if (resumed) "resuming" else "starting"}")
            val t = connect(address) { note(tr, "connect attempt failed: $it") }
            transport = t
            ScanRunner.run(t, RoomScanSink(d, id), tr, clock, ScanPlan, kind).collect { st ->
                last = st
                publish(run, st, kind)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
            transcript?.let { note(it, "error: $error") }
            setError(run, "Scan ended: $error")
        } finally {
            withContext(NonCancellable) { finish(run, kind, started, stoppedTrip, dao, runId, last, error, transport, transcript) }
        }
    }

    /**
     * Records how the run ended, releases everything and hands the car back to trip logging: a start for a moving car,
     * a probe for any other end but `engine_off`. [started] is true once the policy was told [Trigger.ScanStarted];
     * [stoppedTrip] once this run stopped trip logging (a refusal after that probes too, so logging resumes).
     */
    private fun finish(
        run: Long,
        kind: ScanKind,
        started: Boolean,
        stoppedTrip: Boolean,
        dao: ScanDao?,
        runId: Long?,
        last: ScanStatus?,
        error: String?,
        transport: BluetoothSppTransport?,
        transcript: JsonlTranscriptSink?,
    ) {
        runCatching { transport?.close() }
        runCatching { transcript?.close() }
        val current = nextRun.get() == run
        if (dao != null && runId != null) {
            val end = ScanServiceLogic.endOf(last, error)
            runCatching { dao.setRunStatus(runId, end.status, end.pauseReason, clock()) }
                .onFailure { Log.e(TAG, "could not store the end of scan run $runId", it) }
            writeEvent(SCAN_STOPPED, end.eventDetail)
            // The screen shows why it stopped; the runner never emits a stop (the flow was cancelled).
            if (end.status == ScanServiceLogic.STOPPED) publish(run, ScanStatus.Paused(ScanServiceLogic.STOPPED), kind)
        }
        releaseWakeLock()
        if (current) _running.value = false
        // Clears the scanning flag, the quiet hour and the back-off; for a probe it starts TripService (or records why not).
        runCatching { handleTrigger(applicationContext, ScanServiceLogic.scanEndedTrigger(started, current, last, stoppedTrip)) }
            .onFailure { Log.w(TAG, "could not hand the end of the scan to the auto-start policy", it) }
        if (current && ScanServiceLogic.afterEnd(last) == ScanAction.ReleaseAndStartTrip) startTrip()
        if (current) {
            showFinalNotification(endText(kind, last, error))
            stopSelf(runStartId)
        }
    }

    /**
     * Null when the adapter is free (a TripService session is stopped first, after calling [onStoppingTrip]),
     * otherwise why the scan cannot start.
     */
    private suspend fun checkAdapterFree(onStoppingTrip: () -> Unit): String? {
        FitDatabase.unusableReason()?.let { return "The database cannot be used: $it" }
        val capture = CaptureService.status.value.let { it != null && it !is CaptureStatus.Ended }
        return when (val c = ScanServiceLogic.tripConflict(TripService.status.value, capture)) {
            is TripConflict.Refuse -> c.reason
            TripConflict.Free -> null
            TripConflict.StopTrip -> {
                // Ends the whole session; an open trip closes as `stopped`. It cannot restart: isRunning is set.
                onStoppingTrip()
                startService(Intent(this, TripService::class.java).setAction(TripService.ACTION_STOP))
                var waited = 0L
                while (!TripService.isIdle() && waited < TRIP_STOP_WAIT_MS) {
                    delay(POLL_MS)
                    waited += POLL_MS
                }
                if (TripService.isIdle()) null else "Trip logging did not let go of the adapter. Try again in a minute."
            }
        }
    }

    /** The chosen adapter's address, or null and why the scan cannot use it. */
    private fun adapterAddressOrRefusal(): Pair<String?, String?> {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return null to "Bluetooth is not allowed. Use \"Setup and permissions\" in Settings."
        }
        val address = getSharedPreferences(TripService.ADAPTER_PREFS, Context.MODE_PRIVATE).getString(TripService.PREF_DEVICE, null)
            ?: return null to "No adapter selected. Choose one in Settings."
        return address to null
    }

    /**
     * Resumes the latest unfinished run of [kind], or starts a new one of that kind. Returns its id and whether it was
     * resumed.
     */
    private fun openRun(dao: ScanDao, address: String, kind: ScanKind): Pair<Long, Boolean> {
        ScanServiceLogic.runToResume(dao.runs(), kind)?.let {
            dao.setRunStatus(it.id, ScanServiceLogic.RUNNING, null, null)
            return it.id to true
        }
        val id = dao.insertRun(
            ScanRunEntity(
                startedMs = clock(), finishedMs = null, appVersion = appVersion(), adapterId = address, vin = null,
                status = ScanServiceLogic.RUNNING, pauseReason = null, kind = kind.dbName,
            ),
        )
        return id to false
    }

    private suspend fun connect(address: String, onAttemptFailed: (String) -> Unit): BluetoothSppTransport {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: throw IOException("Bluetooth unavailable")
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            throw IOException("invalid adapter address", e)
        }
        return BluetoothSppTransport(device, applicationContext).also {
            try {
                it.connect(onAttemptFailed)
            } catch (e: Throwable) {
                it.close()
                throw e
            }
        }
    }

    /** The car moved: TripService records the drive (its own probe finds the adapter once this link is closed). */
    private fun startTrip() {
        // A refused background start is recorded (Live screen, `note` event) like other refused starts.
        runCatching {
            if (!startTripServiceOrRecord(this, Intent(this, TripService::class.java).setAction(TripService.ACTION_START_NOW))) {
                Log.w(TAG, "trip logging was not allowed to start after the scan paused")
            }
        }.onFailure { Log.w(TAG, "could not start trip logging after the scan paused", it) }
    }

    private fun writeEvent(type: String, detail: String) {
        runCatching { RoomTripStore.get(applicationContext).insertEvent(null, TripEvent(clock(), type, detail)) }
            .onFailure { Log.e(TAG, "could not write $type", it) }
    }

    private fun note(sink: JsonlTranscriptSink, text: String) {
        runCatching {
            sink.record(TranscriptEntry(0, Instant.ofEpochMilli(clock()).toString(), Dir.NOTE, text))
            sink.flush()
        }
    }

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "?"

    // ---- status and notification ----

    private fun publish(run: Long, st: ScanStatus?, kind: ScanKind) {
        // A superseded run (stopped, then a new START) must not touch shared status or the notification.
        if (nextRun.get() != run) return
        _status.value = st
        if (st is ScanStatus.Progress) {
            runCatching {
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, buildNotification("${kindText(kind)} — ${progressText(st, kind)}", ongoing = true))
            }
        }
    }

    private fun setError(run: Long, reason: String) {
        if (nextRun.get() == run) _lastError.value = reason
    }

    private fun endText(kind: ScanKind, last: ScanStatus?, error: String?): String {
        val name = kindText(kind)
        return when {
            last == ScanStatus.Finished -> "$name finished"
            last is ScanStatus.Paused -> "$name paused: ${ScanServiceLogic.pauseText(last.reason)}"
            error != null -> "$name ended: $error"
            else -> _lastError.value?.let { "$name not started: $it" } ?: "$name stopped"
        }
    }

    /** Keeps a non-ongoing notice after the service stops. */
    private fun showFinalNotification(text: String) {
        runCatching { stopForeground(STOP_FOREGROUND_DETACH) }
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text, ongoing = false))
        }
    }

    private fun buildNotification(text: String, ongoing: Boolean): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Honda scan", NotificationManager.IMPORTANCE_LOW))
        val tap = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Fit Logger")
            .setContentText(text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(tap)
            .build()
    }

    // ---- wake lock ----

    private fun acquireWakeLock() {
        synchronized(this) {
            val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fitlogger:scan")
                .apply { setReferenceCounted(false) }
                .also { wakeLock = it }
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        synchronized(this) {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    override fun onDestroy() {
        scope.cancel() // the session's finally still records the end and releases the link
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        /** Starts a new run of [EXTRA_KIND], or resumes the latest run of that kind that is not done. */
        const val ACTION_START = "com.fitlogger.app.action.SCAN_START"
        const val ACTION_STOP = "com.fitlogger.app.action.SCAN_STOP"

        /** The [ScanKind.dbName] to start or resume; missing means [ScanKind.STANDARD]. */
        const val EXTRA_KIND = "com.fitlogger.app.extra.SCAN_KIND"

        private const val TAG = "ScanService"
        private const val SCAN_STARTED = "scan_started"
        private const val SCAN_STOPPED = "scan_stopped"
        private const val CHANNEL_ID = "scan"
        private const val NOTIFICATION_ID = 3
        private const val WAKE_LOCK_TIMEOUT_MS = 3 * 60 * 60 * 1000L
        private const val TRIP_STOP_WAIT_MS = 30_000L
        private const val POLL_MS = 250L

        private val nextRun = AtomicLong(0)

        private val _running = MutableStateFlow(false)
        /** True from a START until its run has released the adapter, in this process. */
        val running: StateFlow<Boolean> = _running.asStateFlow()

        /** True while a scan owns (or is about to own) the adapter in this process. */
        fun isRunning(): Boolean = _running.value

        private val _status = MutableStateFlow<ScanStatus?>(null)
        /** The current run's latest status; `Paused("stopped")` after a stop or failure; null before the first. */
        val status: StateFlow<ScanStatus?> = _status.asStateFlow()

        private val _kind = MutableStateFlow(ScanKind.STANDARD)
        /** The kind of the current run, or of the last one started in this process. */
        val kind: StateFlow<ScanKind> = _kind.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        /** Why the last start was refused or the last run failed, or null. */
        val lastError: StateFlow<String?> = _lastError.asStateFlow()

        fun stepText(step: ScanStep): String = when (step) {
            ScanStep.DISCOVER -> "Step 1 of 3: finding modules"
            ScanStep.ENGINE -> "Step 2 of 3: engine"
            ScanStep.MODULES -> "Step 3 of 3: other modules"
            ScanStep.LISTEN -> "Listening to the car"
        }

        /** The scan's name in the notification. */
        fun kindText(kind: ScanKind): String = when (kind) {
            ScanKind.STANDARD -> "Honda scan"
            ScanKind.CLUSTER_FULL -> "Full cluster scan"
            ScanKind.MODULES -> "Module scan"
            ScanKind.MODULES_FULL -> "Full module scan"
            ScanKind.LISTEN -> "Listen test"
        }

        /** The module scan's and the full module scan's two steps (they have no engine step). */
        fun moduleScanStepText(step: ScanStep): String = when (step) {
            ScanStep.DISCOVER -> "Step 1 of 2: finding computers"
            ScanStep.ENGINE, ScanStep.MODULES, ScanStep.LISTEN -> "Step 2 of 2: reading computers"
        }

        fun progressText(p: ScanStatus.Progress, kind: ScanKind = ScanKind.STANDARD): String = when (kind) {
            ScanKind.STANDARD -> "${stepText(p.step)}, module ${p.module}, ${p.done} of ${p.total}"
            ScanKind.CLUSTER_FULL -> "module ${p.module}, ${p.done} of ${p.total} identifiers"
            ScanKind.MODULES -> "${moduleScanStepText(p.step)}, module ${p.module}, ${p.done} of ${p.total}"
            ScanKind.MODULES_FULL ->
                if (p.step == ScanStep.DISCOVER) {
                    "${moduleScanStepText(p.step)}, module ${p.module}, ${p.done} of ${p.total}"
                } else {
                    "module ${p.module}, ${p.done} of ${p.total} identifiers"
                }
            ScanKind.LISTEN -> if (p.done >= p.total) "listening done" else "listening on ${p.module} CAN, part ${p.done + 1} of ${p.total}"
        }

        /** The `scan_started` detail: `run 5`, `run 5 resumed`; a cluster run adds its kind (`run 6 cluster_full`). */
        private fun startedDetail(id: Long, kind: ScanKind, resumed: Boolean): String = buildString {
            append("run $id")
            if (kind != ScanKind.STANDARD) append(" ${kind.dbName}")
            if (resumed) append(" resumed")
        }
    }
}
