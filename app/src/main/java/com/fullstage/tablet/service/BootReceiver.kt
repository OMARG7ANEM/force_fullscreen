package com.fullstage.tablet.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts FullStage's quiet background service automatically after tablet reboot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            FullStageKeepAliveService.start(ctx)
        }
    }
}
