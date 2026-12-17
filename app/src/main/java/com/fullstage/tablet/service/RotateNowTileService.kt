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
 * Second Quick Settings Tile: flips the current screen cleanly between Landscape and Portrait
 * using Shizuku with ZERO floating overlays.
 */
class RotateNowTileService : TileService() {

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
        app.forceController.rotateActiveAppManually {
            syncTile()
        }
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val app = application as? FullStageApp ?: return
        val shizukuReady = app.shizukuEngine.isReady()

        tile.state = if (shizukuReady) Tile.STATE_ACTIVE else Tile.STATE_UNAVAILABLE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val locked = app.shizukuEngine.getCurrentLockedRotation()
            val (landPrimary, landReverse) = app.shizukuEngine.getLandscapeRotations()
            tile.subtitle = when {
                !shizukuReady -> "Needs Shizuku"
                locked == null -> "Tap to flip"
                locked == landPrimary || locked == landReverse -> "Landscape"
                else -> "Portrait"
            }
        }
        tile.updateTile()
    }
}
