package com.fullstage.tablet.service

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.fullstage.tablet.FullStageApp

/**
 * Quick Settings Tile allowing 1-tap toggle of FullStage from anywhere on the tablet.
 */
class FullStageTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val app = application as? FullStageApp ?: return
        app.forceController.toggleMasterEnabled {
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
