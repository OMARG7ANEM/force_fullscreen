package com.fullstage.tablet.service

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.fullstage.tablet.FullStageApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Quick Settings Tile allowing 1-tap toggle of FullStage from anywhere on the tablet,
 * and silently waking Accessibility auto-recovery when pulled down.
 */
class FullStageTileService : TileService() {

    private var tileScope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val app = application as? FullStageApp
        if (app != null && !AppMonitorAccessibilityService.isRunning) {
            val s = app.repository.settings.value
            if (s.masterEnabled && s.autoRecoverAccessibility) {
                tileScope?.launch {
                    AccessibilityKeeper.ensureEnabled(applicationContext, forceRebindIfStale = true)
                    syncTile()
                }
            }
        }
        syncTile()
    }

    override fun onStopListening() {
        super.onStopListening()
        tileScope?.cancel()
        tileScope = null
    }

    override fun onClick() {
        super.onClick()
        val app = application as? FullStageApp ?: return
        app.forceController.toggleMasterEnabled {
            if (app.repository.settings.value.masterEnabled &&
                app.repository.settings.value.autoRecoverAccessibility
            ) {
                tileScope?.launch {
                    AccessibilityKeeper.ensureEnabled(applicationContext, forceRebindIfStale = true)
                    syncTile()
                }
            }
            syncTile()
        }
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val app = application as? FullStageApp ?: return
        val enabled = app.repository.settings.value.masterEnabled
        val shizukuReady = app.shizukuEngine.isReady()

        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !enabled -> "Paused"
                shizukuReady -> "Active • Shizuku"
                else -> "Active • Overlay"
            }
        }
        tile.updateTile()
    }
}
