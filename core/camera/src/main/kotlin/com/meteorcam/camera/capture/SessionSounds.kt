package com.meteorcam.camera.capture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import androidx.core.app.NotificationCompat
import com.meteorcam.camera.R

/**
 * Two native tones. The shutter uses the media stream. A failure uses the alarm
 * stream, which stays audible when the ringer is off, plus one notification.
 */
internal class SessionSounds(context: Context) {
    private val app = context.applicationContext
    private val shutterTone = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
    private val problemTone = ToneGenerator(AudioManager.STREAM_ALARM, 100)
    private var lastProblemMs = 0L

    fun shutter() {
        try {
            shutterTone.startTone(ToneGenerator.TONE_PROP_ACK, 180)
        } catch (_: Exception) {
        }
    }

    fun problem(detail: String) {
        val now = System.currentTimeMillis()
        if (now - lastProblemMs < 2_500L) return
        lastProblemMs = now
        try {
            problemTone.startTone(ToneGenerator.TONE_SUP_ERROR, 420)
        } catch (_: Exception) {
        }
        try {
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Capture problems", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "A frame failed or a session was interrupted."
                    setSound(null, null)
                },
            )
            manager.notify(
                NOTIFICATION_ID,
                NotificationCompat.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_capture)
                    .setContentTitle("MeteorCam problem")
                    .setContentText(detail)
                    .setAutoCancel(true)
                    .build(),
            )
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val CHANNEL = "meteorcam.problem"
        const val NOTIFICATION_ID = 43
    }
}
