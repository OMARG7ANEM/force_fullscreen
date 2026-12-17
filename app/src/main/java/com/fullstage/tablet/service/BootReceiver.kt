package com.fullstage.tablet.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.fullstage.tablet.FullStageApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Re-initializes Shizuku connection after reboot/app update, recovers App Monitor Accessibility
 * if Auto-Recover is enabled, and only starts the foreground notification service if enabled.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return

        val app = ctx.applicationContext as? FullStageApp
        app?.shizukuEngine?.refreshStatus()

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (app != null && !app.repository.isLoaded.value) {
                    withTimeoutOrNull(2000L) {
                        app.repository.isLoaded.first { it }
                    }
                }
                val s = app?.repository?.settings?.value
                if (s != null && s.masterEnabled && s.persistentNotificationEnabled) {
                    FullStageKeepAliveService.start(ctx)
                }

                val shouldRecover = s == null || (s.masterEnabled && s.autoRecoverAccessibility)
                if (shouldRecover && AccessibilityKeeper.hasWriteSecureSettings(ctx)) {
                    AccessibilityKeeper.ensureEnabled(ctx.applicationContext)
                    AccessibilityKeeper.scheduleWatchdog(ctx.applicationContext)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
