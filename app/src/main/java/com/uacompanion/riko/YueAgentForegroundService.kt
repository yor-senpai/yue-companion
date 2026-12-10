package com.uacompanion.riko

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Foreground service required by Android 10–14+ for user-authorized MediaProjection
 * screen capture and optional Hey Yue / Live Voice continuity.
 */
class YueAgentForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        YueRuntime.ensureInitialized(applicationContext)
        when (intent?.action) {
            ACTION_STOP -> {
                ScreenCaptureManager.stopProjectionSession()
                YueAccessibilityService.stopAutomation()
                YueRuntime.wakeWordEngine.stopListening()
                releaseWakeLock()
                isProjectionForegroundActive = false
                isAssistantForegroundActive = false
                isRunning = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_PROJECTION -> {
                ScreenCaptureManager.stopProjectionSession()
                isProjectionForegroundActive = false
                if (!isAssistantForegroundActive) {
                    isRunning = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                promoteForeground()
            }
            ACTION_START_PROJECTION -> {
                isProjectionForegroundActive = true
                promoteForeground()
                projectionReadyLatch?.countDown()
            }
            ACTION_START_ASSISTANT -> {
                isAssistantForegroundActive = true
                promoteForeground()
                acquirePartialWakeLock()
                if (YueRuntime.prefs.heyYueEnabled && !YueRuntime.voiceSessionManager.isMicStreaming()) {
                    YueRuntime.wakeWordEngine.startListening()
                }
            }
        }
        return START_STICKY
    }

    private fun promoteForeground() {
        ensureChannel()
        val title = when {
            isProjectionForegroundActive && isAssistantForegroundActive -> "Yue Screen & Voice Ready"
            isProjectionForegroundActive -> "Yue Screen Reading Active"
            else -> "Yue Live Assistant Active"
        }
        val notification = buildNotification(title)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var fgsType = 0
            val micGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (isProjectionForegroundActive) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            if ((isAssistantForegroundActive && micGranted) || fgsType == 0) {
                if (micGranted) {
                    fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
            }
            try {
                if (fgsType != 0) {
                    startForeground(NOTIFICATION_ID, notification, fgsType)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } catch (_: Exception) {
                if (isProjectionForegroundActive) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isRunning = true
    }

    override fun onDestroy() {
        isRunning = false
        isProjectionForegroundActive = false
        isAssistantForegroundActive = false
        releaseWakeLock()
        try {
            YueRuntime.wakeWordEngine.stopListening()
        } catch (_: Exception) {
        }
        ScreenCaptureManager.stopProjectionSession()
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

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle(contentTitle)
            .setContentText(
                if (isAssistantForegroundActive && YueRuntime.prefs.heyYueEnabled) {
                    "Say 'Hey Yue' anytime · Tap to open or Stop."
                } else {
                    "Tap to open Yue or Stop to turn off background access."
                }
            )
            .setOngoing(true)
            .setContentIntent(openPending)
        if (isProjectionForegroundActive) {
            val stopProjIntent = Intent(this, YueAgentForegroundService::class.java).apply {
                action = ACTION_STOP_PROJECTION
            }
            val stopProjPending = PendingIntent.getService(
                this,
                103,
                stopProjIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, "Stop Screen", stopProjPending)
        }
        return builder.addAction(0, "Stop", stopPending).build()
    }

    private fun acquirePartialWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Yue::WakeWordLock").apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    companion object {
        const val CHANNEL_ID = "yue_agent_service_channel"
        const val NOTIFICATION_ID = 4102
        const val ACTION_START_PROJECTION = "com.uacompanion.riko.ACTION_START_PROJECTION"
        const val ACTION_STOP_PROJECTION = "com.uacompanion.riko.ACTION_STOP_PROJECTION"
        const val ACTION_START_ASSISTANT = "com.uacompanion.riko.ACTION_START_ASSISTANT"
        const val ACTION_STOP = "com.uacompanion.riko.ACTION_STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isProjectionForegroundActive: Boolean = false
            private set

        @Volatile
        var isAssistantForegroundActive: Boolean = false
            private set

        @Volatile
        private var projectionReadyLatch: CountDownLatch? = null

        fun startForProjection(context: Context) {
            if (!isProjectionForegroundActive) {
                projectionReadyLatch = CountDownLatch(1)
            }
            val intent = Intent(context, YueAgentForegroundService::class.java).apply {
                action = ACTION_START_PROJECTION
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startForProjectionAndWait(context: Context, timeoutMs: Long = 1600L): Boolean {
            if (isProjectionForegroundActive && isRunning) return true
            val latch = CountDownLatch(1)
            projectionReadyLatch = latch
            val intent = Intent(context, YueAgentForegroundService::class.java).apply {
                action = ACTION_START_PROJECTION
            }
            ContextCompat.startForegroundService(context, intent)
            return try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS) || isProjectionForegroundActive
            } catch (_: InterruptedException) {
                isProjectionForegroundActive
            }
        }

        fun stopProjectionOnly(context: Context) {
            isProjectionForegroundActive = false
            if (!isRunning) return
            try {
                val intent = Intent(context, YueAgentForegroundService::class.java).apply {
                    action = ACTION_STOP_PROJECTION
                }
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun startForAssistant(context: Context) {
            val intent = Intent(context, YueAgentForegroundService::class.java).apply {
                action = ACTION_START_ASSISTANT
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            if (!isRunning) return
            isProjectionForegroundActive = false
            isAssistantForegroundActive = false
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
