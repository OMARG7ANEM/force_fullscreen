package com.fullstage.tablet.service

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.fullstage.tablet.FullStageApp

/**
 * Second Quick Settings Tile: flips the current screen cleanly between Landscape and Portrait
 * using Shizuku with ZERO floating overlays.
 */
class RotateNowTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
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
