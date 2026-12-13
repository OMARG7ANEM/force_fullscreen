package com.fullstage.tablet.service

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
import android.util.Log
import androidx.core.app.NotificationCompat
import com.fullstage.tablet.FullStageApp
import com.fullstage.tablet.MainActivity
import com.fullstage.tablet.R

/**
 * Silent, persistent Foreground Service (`START_STICKY`) that keeps FullStage's process,
 * Shizuku connection, App Monitor, and Sensor Rotation Tracker alive seamlessly even after
 * the user swipes FullStage away from Recent Apps.
 */
class FullStageKeepAliveService : Service() {

    companion object {
        private const val TAG = "FullStage.KeepAlive"
        private const val CHANNEL_ID = "fullstage_keep_alive"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.fullstage.tablet.action.KEEP_ALIVE_START"
        const val ACTION_REFRESH = "com.fullstage.tablet.action.KEEP_ALIVE_REFRESH"
        const val ACTION_ROTATE_NOW = "com.fullstage.tablet.action.ROTATE_NOW"
        const val ACTION_TOGGLE_PAUSE = "com.fullstage.tablet.action.TOGGLE_PAUSE"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context.applicationContext, FullStageKeepAliveService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                context.applicationContext.startForegroundService(intent)
            }.onFailure { err ->
                Log.w(TAG, "Unable to start keep-alive service: ${err.message}")
            }
        }

        fun refreshNotification(context: Context) {
            if (!isRunning) return
            val intent = Intent(context.applicationContext, FullStageKeepAliveService::class.java).apply {
                action = ACTION_REFRESH
            }
            runCatching {
                context.applicationContext.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, FullStageKeepAliveService::class.java)
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureNotificationChannel()
        promoteToForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? FullStageApp

        when (intent?.action) {
            ACTION_ROTATE_NOW -> {
                app?.forceController?.rotateActiveAppManually()
                promoteToForeground()
            }
            ACTION_TOGGLE_PAUSE -> {
                app?.forceController?.toggleMasterEnabled {
                    if (app.repository.settings.value.masterEnabled) {
                        promoteToForeground()
                    }
                }
            }
            ACTION_REFRESH -> {
                promoteToForeground()
            }
            else -> {
                app?.shizukuEngine?.refreshStatus()
                promoteToForeground()
            }
        }

        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // User swiped FullStage away from Recent Apps — keep Shizuku active, and only restart
        // the foreground notification service if the user explicitly enabled Background Notification.
        super.onTaskRemoved(rootIntent)
        val app = application as? FullStageApp ?: return
        val s = app.repository.settings.value
        if (s.masterEnabled) {
            app.shizukuEngine.refreshStatus()
            if (s.persistentNotificationEnabled) {
                start(this)
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        val app = application as? FullStageApp
        if (app != null && !app.repository.settings.value.masterEnabled) {
            app.forceController.restoreNormalStateSync()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground() {
        val notification = buildNotification()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { err ->
            Log.e(TAG, "startForeground failed", err)
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "FullStage Background Service",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Keeps FullStage fullscreen and rotation controls active even after clearing Recent Apps."
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val app = application as? FullStageApp
        val enabled = app?.repository?.settings?.value?.masterEnabled ?: true
        val forcedCount = app?.repository?.profiles?.value?.values?.count { it.enabled } ?: 0

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val rotateIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FullStageKeepAliveService::class.java).apply {
                action = ACTION_ROTATE_NOW
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pauseIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FullStageKeepAliveService::class.java).apply {
                action = ACTION_TOGGLE_PAUSE
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = if (enabled) {
            "FullStage active ($forcedCount app${if (forcedCount == 1) "" else "s"})"
        } else {
            "FullStage paused"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_fullscreen)
            .setContentTitle(title)
            .setContentText("Running quietly in background")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppIntent)
            .addAction(R.drawable.ic_tile_rotate, "Rotate Now", rotateIntent)
            .addAction(
                R.drawable.ic_tile_fullscreen,
                if (enabled) "Pause" else "Resume",
                pauseIntent
            )
            .build()
    }
}
