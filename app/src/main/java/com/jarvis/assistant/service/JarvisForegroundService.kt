package com.jarvis.assistant.service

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
import com.jarvis.assistant.MainActivity
import com.jarvis.assistant.R

/**
 * Microphone foreground service holding a PARTIAL_WAKE_LOCK for screen-off wake-word detection.
 */
class JarvisForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Jarvis::WakeWordLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_TASK -> {
                JarvisController.getInstance(this).cancelActiveTask()
                updateNotification(taskRunning = false)
                return START_STICKY
            }
            ACTION_UPDATE_TASK -> {
                val running = intent.getBooleanExtra(EXTRA_TASK_RUNNING, false)
                updateNotification(taskRunning = running)
                return START_STICKY
            }
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification(taskRunning = false)
        if (!foregroundStarted) {
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                true
            }.getOrDefault(false)
            if (!started) {
                stopSelf()
                return START_NOT_STICKY
            }
            foregroundStarted = true
            isRunningInForeground = true
        } else {
            updateNotification(taskRunning = false)
        }

        JarvisController.getInstance(this).ensureWakeListeningIfStandby()
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        foregroundStarted = false
        isRunningInForeground = false
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateNotification(taskRunning: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(taskRunning))
    }

    private fun buildNotification(taskRunning: Boolean): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            1,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subtitle = if (taskRunning) "running phone task" else "listening for hey jarvis"
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(subtitle)
            .setContentIntent(contentPending)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (taskRunning) {
            val stopIntent = Intent(this, JarvisForegroundService::class.java).apply {
                action = ACTION_STOP_TASK
            }
            val stopPending = PendingIntent.getService(
                this,
                2,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "Stop", stopPending)
        }

        return builder.build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        @Volatile
        var isRunningInForeground: Boolean = false
            private set

        private const val CHANNEL_ID = "jarvis_wake_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP_TASK = "com.jarvis.assistant.ACTION_STOP_TASK"
        private const val ACTION_UPDATE_TASK = "com.jarvis.assistant.ACTION_UPDATE_TASK"
        private const val EXTRA_TASK_RUNNING = "task_running"

        fun updateNotificationState(context: Context, taskRunning: Boolean) {
            val intent = Intent(context, JarvisForegroundService::class.java).apply {
                action = ACTION_UPDATE_TASK
                putExtra(EXTRA_TASK_RUNNING, taskRunning)
            }
            runCatching { context.startService(intent) }
        }
    }
}
