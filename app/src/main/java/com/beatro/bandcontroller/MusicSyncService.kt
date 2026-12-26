package com.beatro.bandcontroller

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

/**
 * Lightweight foreground service so Music Beat Sync keeps running smoothly when the user
 * switches over to Spotify / YouTube Music or locks the phone screen.
 */
class MusicSyncService : Service() {

    companion object {
        private const val CHANNEL_ID = "beatro_music_sync"
        private const val NOTIF_ID = 4041

        fun start(context: Context) {
            try {
                val intent = Intent(context, MusicSyncService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {
                // Safe fallback: engine still runs while app is in foreground
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, MusicSyncService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ensureChannel()
            val openAppIntent = Intent(this, MainActivity::class.java).apply {
                this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pending = PendingIntent.getActivity(this, 0, openAppIntent, pendingFlags)

            val notif = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Beatro Light — Music Sync Active")
                .setContentText("Syncing your bracelet to the beat")
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentIntent(pending)
                .setOngoing(true)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Music Beat Sync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Bluetooth bracelet synced to your music while switching apps"
            }
            mgr.createNotificationChannel(ch)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
