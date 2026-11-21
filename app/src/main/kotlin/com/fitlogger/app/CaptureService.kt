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

/** Foreground service that runs one capture against the chosen adapter. */
class CaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val clock: () -> Long = System::currentTimeMillis

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Capturing — connecting"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
                if (job?.isActive != true) {
                    val address = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                    job = scope.launch { capture(address) }
                }
            }
            ACTION_STOP -> {
                job?.cancel()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun capture(address: String?) {
        val dir = File(filesDir, "captures/" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(clock())))
        dir.mkdirs()
        _currentLogDir.value = dir
        _status.value = CaptureStatus.Initializing
        acquireWakeLock()
        var sink: JsonlTranscriptSink? = null
        try {
            sink = JsonlTranscriptSink(File(dir, "transcript.jsonl"), clock = clock)
            val transport = try {
                openTransport(address)
            } catch (e: IOException) {
                val reason = "could not connect: ${e.message}"
                val now = clock()
                sink.record(TranscriptEntry(0, Instant.ofEpochMilli(now).toString(), Dir.NOTE, reason))
                sink.close()
                publish(CaptureStatus.Ended(reason))
                return
            }
            Capture.run(transport, sink, clock).collect { st ->
                if (st is CaptureStatus.Discovered) writeDiscovery(dir, st.report)
                publish(st)
            }
        } catch (e: CancellationException) {
            if (_status.value !is CaptureStatus.Ended) _status.value = CaptureStatus.Ended("stopped")
            throw e
        } finally {
            runCatching { sink?.close() }
            releaseWakeLock()
            stopSelf()
        }
    }

    private suspend fun openTransport(address: String?): BluetoothSppTransport {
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
                it.connect()
            } catch (e: IOException) {
                it.close()
                throw e
            }
        }
    }

    private fun writeDiscovery(dir: File, report: DiscoveryReport) {
        val json = Json { prettyPrint = true }
        File(dir, "discovery.json").writeText(json.encodeToString(DiscoveryReport.serializer(), report))
    }

    private fun publish(st: CaptureStatus) {
        _status.value = st
        val text = when (st) {
            is CaptureStatus.Polling ->
                "Capturing — ${st.requests} requests, ${"%.1f".format(Locale.US, st.requestsPerSec)}/s"
            is CaptureStatus.Ended -> st.reason
            is CaptureStatus.Discovered -> "Capturing — discovery done"
            CaptureStatus.Initializing -> "Capturing — initializing"
        }
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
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
            .setOngoing(true)
            .setContentIntent(tap)
            .build()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fitlogger:capture").apply {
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
        private const val CHANNEL_ID = "capture"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TIMEOUT_MS = 3 * 60 * 60 * 1000L

        private val _status = MutableStateFlow<CaptureStatus?>(null)
        val status: StateFlow<CaptureStatus?> = _status.asStateFlow()

        private val _currentLogDir = MutableStateFlow<File?>(null)
        val currentLogDir: StateFlow<File?> = _currentLogDir.asStateFlow()
    }
}
