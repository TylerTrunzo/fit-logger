package com.fitlogger.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import com.fitlogger.app.scan.ScanService
import com.fitlogger.obd.Capture
import com.fitlogger.obd.CaptureStatus
import com.fitlogger.obd.Dir
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.JsonlTranscriptSink
import com.fitlogger.obd.TranscriptEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Foreground service that runs one capture against the chosen adapter. */
class CaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    return failStart(startId, "Bluetooth permission not granted")
                }
                // The scan owns the adapter while it runs (design §6: exclusive with the capture).
                if (ScanService.isRunning()) return failStart(startId, "Honda scan is running")
                try {
                    startForeground(
                        NOTIFICATION_ID,
                        buildNotification("Capturing — connecting", ongoing = true),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                    )
                } catch (e: SecurityException) {
                    return failStart(startId, e.message ?: "foreground start not permitted")
                } catch (e: IllegalStateException) {
                    // Includes ForegroundServiceStartNotAllowedException.
                    return failStart(startId, e.message ?: "foreground start not allowed")
                }
                runStartId = startId
                val previous = job
                if (previous?.isActive == true && !stopRequested) return START_NOT_STICKY // duplicate START
                stopRequested = false
                val run = nextRun.incrementAndGet()
                val address = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                _discovery.value = null
                _status.value = CaptureStatus.Initializing
                job = scope.launch {
                    // A stopped run may still be unwinding (BluetoothSocket.connect is not cancellable); never overlap it.
                    try {
                        previous?.join()
                    } catch (e: CancellationException) {
                        publish(run, CaptureStatus.Ended("stopped"))
                        throw e
                    }
                    capture(run, address)
                }
            }
            ACTION_STOP -> {
                stopRequested = true
                job?.cancel()
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun failStart(startId: Int, reason: String): Int {
        if (job?.isActive == true) return START_NOT_STICKY // a capture is running; do not disturb it
        _status.value = CaptureStatus.Ended(reason)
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

    private suspend fun capture(run: Long, address: String?) {
        val dir = File(filesDir, "captures/" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(clock())))
        dir.mkdirs()
        _currentLogDir.value = dir
        _discovery.value = null
        publish(run, CaptureStatus.Initializing)
        acquireWakeLock()
        var sink: JsonlTranscriptSink? = null
        try {
            sink = JsonlTranscriptSink(File(dir, "transcript.jsonl"), clock = clock)
            val openSink = sink
            note(openSink, "app ${appVersion()} capture starting")
            val transport = try {
                openTransport(address) { note(openSink, "connect attempt failed: $it") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = "could not connect: ${e.message}"
                note(sink, reason)
                sink.close()
                publish(run, CaptureStatus.Ended(reason))
                return
            }
            Capture.run(transport, sink, clock).collect { st ->
                if (st is CaptureStatus.Discovered) {
                    if (isCurrent(run)) _discovery.value = st.report
                    try {
                        writeDiscovery(dir, st.report)
                    } catch (e: Exception) {
                        note(sink, "could not write discovery.json: ${e.message}")
                    }
                }
                publish(run, st)
            }
        } catch (e: CancellationException) {
            if (isCurrent(run) && _status.value !is CaptureStatus.Ended) publish(run, CaptureStatus.Ended("stopped"))
            throw e
        } catch (e: Exception) {
            val reason = "error: ${e.message ?: e.javaClass.simpleName}"
            sink?.let { note(it, reason) }
            publish(run, CaptureStatus.Ended(reason))
        } finally {
            runCatching { sink?.close() }
            releaseWakeLock()
            if (isCurrent(run)) stopSelf(runStartId)
        }
    }

    private fun isCurrent(run: Long) = nextRun.get() == run

    private fun note(sink: JsonlTranscriptSink, text: String) {
        runCatching {
            sink.record(TranscriptEntry(0, Instant.ofEpochMilli(clock()).toString(), Dir.NOTE, text))
            sink.flush()
        }
    }

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "?"

    private suspend fun openTransport(address: String?, onAttemptFailed: (String) -> Unit): BluetoothSppTransport {
        if (address == null) throw IOException("no device selected")
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("Bluetooth permission not granted")
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IOException("Bluetooth unavailable")
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            throw IOException("invalid device address", e)
        }
        return BluetoothSppTransport(device).also {
            try {
                it.connect(onAttemptFailed)
            } catch (e: Throwable) {
                it.close()
                throw e
            }
        }
    }

    private fun writeDiscovery(dir: File, report: DiscoveryReport) {
        val json = Json { prettyPrint = true }
        File(dir, "discovery.json").writeText(json.encodeToString(DiscoveryReport.serializer(), report))
    }

    private fun publish(run: Long, st: CaptureStatus) {
        // A superseded run (stopped, then a new START) must not touch shared status or the notification.
        if (!isCurrent(run)) return
        _status.value = st
        val text = when (st) {
            is CaptureStatus.Polling ->
                "Capturing — ${st.requests} requests, ${"%.1f".format(Locale.US, st.requestsPerSec)}/s"
            is CaptureStatus.Ended -> st.reason
            is CaptureStatus.Discovered -> "Capturing — discovery done"
            CaptureStatus.Initializing -> "Capturing — initializing"
        }
        if (st is CaptureStatus.Ended) {
            // Keep the reason visible after the service stops: detach, then replace with a non-ongoing notice.
            stopForeground(STOP_FOREGROUND_DETACH)
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(text, ongoing = false))
        } else {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(text, ongoing = true))
        }
    }

    private fun buildNotification(text: String, ongoing: Boolean): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Capture", NotificationManager.IMPORTANCE_LOW),
        )
        val tap = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Fit Logger")
            .setContentText(text)
            .setOngoing(ongoing)
            .setContentIntent(tap)
            .build()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fitlogger:capture").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.fitlogger.app.action.START"
        const val ACTION_STOP = "com.fitlogger.app.action.STOP"
        const val EXTRA_DEVICE_ADDRESS = "device_address"
        private val nextRun = AtomicLong(0)
        private const val CHANNEL_ID = "capture"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TIMEOUT_MS = 3 * 60 * 60 * 1000L

        private val _status = MutableStateFlow<CaptureStatus?>(null)
        val status: StateFlow<CaptureStatus?> = _status.asStateFlow()

        private val _discovery = MutableStateFlow<DiscoveryReport?>(null)
        /** Discovery result of the current capture; cleared when a new capture starts. */
        val discovery: StateFlow<DiscoveryReport?> = _discovery.asStateFlow()

        private val _currentLogDir = MutableStateFlow<File?>(null)
        val currentLogDir: StateFlow<File?> = _currentLogDir.asStateFlow()
    }
}
