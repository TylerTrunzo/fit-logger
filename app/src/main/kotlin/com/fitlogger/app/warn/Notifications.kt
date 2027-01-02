package com.fitlogger.app.warn

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.fitlogger.app.MainActivity
import com.fitlogger.obd.warn.Warning

/** Text of a live alert notification. */
internal fun liveAlertText(w: Warning): String = when (w.rule) {
    "coolant" -> "${w.detail} — pull over when safe"
    "cvt" -> "${w.detail} — ease off, and stop to let it cool if it keeps rising"
    else -> w.detail
}

/** Text of the after-trip notification: one line per warning, or "No warnings". */
internal fun afterTripText(warnings: List<Warning>): String =
    if (warnings.isEmpty()) "No warnings" else warnings.joinToString("\n") { it.detail }

/** Warning notifications. Every call is safe without the notification permission (it then posts nothing). */
object Notifications {
    const val ALERTS_CHANNEL = "alerts"
    const val AFTER_TRIP_CHANNEL = "after_trip"
    private const val TAG = "Notifications"
    private const val ALERT_BASE_ID = 7000
    private const val AFTER_TRIP_BASE_ID = 10_000
    private const val LOW_STORAGE_ID = 7500

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val alerts = NotificationChannel(ALERTS_CHANNEL, "Urgent car alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(
                Settings.System.DEFAULT_NOTIFICATION_URI,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build(),
            )
        }
        nm.createNotificationChannel(alerts)
        nm.createNotificationChannel(NotificationChannel(AFTER_TRIP_CHANNEL, "After-trip summary", NotificationManager.IMPORTANCE_DEFAULT))
    }

    /** Heads-up alert, tagged with the trip and one id per rule: posted once per trip, and a new trip's alert sounds again; nothing to tap. */
    fun liveAlert(context: Context, tripId: Long, w: Warning) {
        post(context, tripId.toString(), ALERT_BASE_ID + (w.rule.hashCode() and 0xFF)) {
            NotificationCompat.Builder(context, ALERTS_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Car alert")
                .setContentText(liveAlertText(w))
                .setStyle(NotificationCompat.BigTextStyle().bigText(liveAlertText(w)))
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build()
        }
    }

    /** One notification per closed trip with its warnings (silent when there are none) and a "Tag this trip" action. */
    fun afterTrip(context: Context, tripId: Long, warnings: List<Warning>) {
        post(context, null, AFTER_TRIP_BASE_ID + (tripId % 100_000).toInt()) {
            val open = Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_TAG_TRIP_ID, tripId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val tag = PendingIntent.getActivity(
                context, tripId.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val text = afterTripText(warnings)
            NotificationCompat.Builder(context, AFTER_TRIP_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle("Trip finished")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSilent(warnings.isEmpty())
                .setAutoCancel(true)
                .addAction(0, "Tag this trip", tag)
                .build()
        }
    }

    /**
     * Phone storage warning at a trip start; tapping opens the app. Almost full goes to the urgent channel (trips are
     * about to be lost), merely low to the ordinary one. One fixed id: a newer warning replaces the older one.
     */
    fun lowStorage(context: Context, critical: Boolean, message: String) {
        post(context, null, LOW_STORAGE_ID) {
            val open = PendingIntent.getActivity(
                context, LOW_STORAGE_ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            NotificationCompat.Builder(context, if (critical) ALERTS_CHANNEL else AFTER_TRIP_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Free up phone storage")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        }
    }

    private fun post(context: Context, tag: String?, id: Int, build: () -> Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            ensureChannels(context)
            context.getSystemService(NotificationManager::class.java)?.notify(tag, id, build())
        } catch (e: Exception) {
            Log.w(TAG, "could not post notification", e)
        }
    }
}
