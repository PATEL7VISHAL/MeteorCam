package com.meteorcam.camera.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.meteorcam.camera.R

class CaptureService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Capture", NotificationManager.IMPORTANCE_LOW).apply {
                description = "MeteorCam session capture"
            },
        )
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "meteorcam:capture").apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification("Capture running")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (wakeLock?.isHeld != true) {
            wakeLock?.acquire(MAX_WAKE_MS)
        }
        val host = application as? CaptureHost
        if (host == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val coordinator = host.captureCoordinator
        coordinator.notificationText = { text ->
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
        }
        if (intent?.action == ACTION_STOP) coordinator.requestStop() else coordinator.onServiceStarted()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        (application as? CaptureHost)?.captureCoordinator?.notificationText = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(text: String): Notification {
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_capture)
            .setContentTitle("MeteorCam capture")
            .setContentText(text)
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.meteorcam.camera.STOP"
        private const val CHANNEL = "meteorcam.capture"
        private const val NOTIFICATION_ID = 42
        private const val MAX_WAKE_MS = 6L * 60L * 60L * 1000L
    }
}
