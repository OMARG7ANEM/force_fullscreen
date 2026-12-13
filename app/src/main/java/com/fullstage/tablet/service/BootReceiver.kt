package com.fullstage.tablet.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.fullstage.tablet.FullStageApp

/**
 * Re-initializes Shizuku connection after reboot and only starts the foreground
 * notification service if the user explicitly enabled Persistent Notification.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val app = ctx.applicationContext as? FullStageApp
            app?.shizukuEngine?.refreshStatus()
            val s = app?.repository?.settings?.value
            if (s != null && s.masterEnabled && s.persistentNotificationEnabled) {
                FullStageKeepAliveService.start(ctx)
            }
        }
    }
}
