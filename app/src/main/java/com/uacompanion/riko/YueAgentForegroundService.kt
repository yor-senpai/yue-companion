package com.uacompanion.riko

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service required by Android 10–14+ for user-authorized MediaProjection
 * screen capture and optional Hey Yue / Background Assistant mode.
 */
class YueAgentForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ScreenCaptureManager.clearConsent()
                YueAccessibilityService.stopAutomation()
                isRunning = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_PROJECTION, ACTION_START_ASSISTANT -> {
                ensureChannel()
                val title = if (intent.action == ACTION_START_PROJECTION) {
                    "Yue Screen Reading Ready"
                } else {
                    "Yue Live Assistant Active"
                }
                val notification = buildNotification(title)
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (intent.action == ACTION_START_PROJECTION) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                } else {
                    0
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notification, fgsType)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                isRunning = true
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val existing = mgr.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Yue Assistant Service",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Active screen reading and assistant controls for Yue"
                }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(contentTitle: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            101,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, YueAgentForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            102,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle(contentTitle)
            .setContentText("Tap to open Yue or Stop to turn off background access.")
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "yue_agent_service_channel"
        const val NOTIFICATION_ID = 4102
        const val ACTION_START_PROJECTION = "com.uacompanion.riko.ACTION_START_PROJECTION"
        const val ACTION_START_ASSISTANT = "com.uacompanion.riko.ACTION_START_ASSISTANT"
        const val ACTION_STOP = "com.uacompanion.riko.ACTION_STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun startForProjection(context: Context) {
            val intent = Intent(context, YueAgentForegroundService::class.java).apply {
                action = ACTION_START_PROJECTION
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startForAssistant(context: Context) {
            val intent = Intent(context, YueAgentForegroundService::class.java).apply {
                action = ACTION_START_ASSISTANT
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            if (!isRunning) return
            try {
                val intent = Intent(context, YueAgentForegroundService::class.java).apply {
                    action = ACTION_STOP
                }
                context.startService(intent)
            } catch (_: Exception) {
                try {
                    context.stopService(Intent(context, YueAgentForegroundService::class.java))
                } catch (_: Exception) {
                }
            }
        }
    }
}
