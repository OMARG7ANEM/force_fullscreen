package com.fullstage.tablet

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.fullstage.tablet.data.ProfileRepository
import com.fullstage.tablet.engine.ForceController
import com.fullstage.tablet.engine.OverlayEngine
import com.fullstage.tablet.engine.ShizukuEngine

class FullStageApp : Application() {

    lateinit var repository: ProfileRepository
        private set

    lateinit var shizukuEngine: ShizukuEngine
        private set

    lateinit var overlayEngine: OverlayEngine
        private set

    lateinit var forceController: ForceController
        private set

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                forceController.onScreenOff()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = ProfileRepository(this)
        shizukuEngine = ShizukuEngine(this).also { it.init() }
        overlayEngine = OverlayEngine(this)
        forceController = ForceController(
            context = this,
            repository = repository,
            shizukuEngine = shizukuEngine,
            overlayEngine = overlayEngine
        )
        runCatching {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(screenOffReceiver, filter)
            }
        }
    }

    override fun onTerminate() {
        runCatching { unregisterReceiver(screenOffReceiver) }
        forceController.restoreNormalState(forceUnlock = true)
        shizukuEngine.release()
        super.onTerminate()
    }
}
