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
import com.fullstage.tablet.service.AccessibilityKeeper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class FullStageApp : Application() {

    lateinit var repository: ProfileRepository
        private set

    lateinit var shizukuEngine: ShizukuEngine
        private set

    lateinit var overlayEngine: OverlayEngine
        private set

    lateinit var forceController: ForceController
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

        AccessibilityKeeper.registerSettingsObserver(this)

        shizukuEngine.onShizukuConnectedCallback = {
            appScope.launch {
                repository.isLoaded.first { it }
                val s = repository.settings.value
                if (s.masterEnabled && s.autoRecoverAccessibility) {
                    if (AccessibilityKeeper.hasWriteSecureSettings(this@FullStageApp)) {
                        AccessibilityKeeper.scheduleWatchdog(this@FullStageApp)
                    }
                    AccessibilityKeeper.ensureEnabled(this@FullStageApp, forceRebindIfStale = true)
                }
            }
        }

        if (AccessibilityKeeper.hasWriteSecureSettings(this)) {
            AccessibilityKeeper.scheduleWatchdog(this)
        }

        appScope.launch {
            repository.isLoaded.first { it }
            val s = repository.settings.value
            if (s.masterEnabled && s.autoRecoverAccessibility &&
                AccessibilityKeeper.hasWriteSecureSettings(this@FullStageApp)
            ) {
                AccessibilityKeeper.scheduleWatchdog(this@FullStageApp)
                AccessibilityKeeper.ensureEnabled(this@FullStageApp, forceRebindIfStale = false)
            } else if (!s.autoRecoverAccessibility) {
                AccessibilityKeeper.cancelWatchdog(this@FullStageApp)
            }
        }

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
        AccessibilityKeeper.unregisterSettingsObserver(this)
        forceController.restoreNormalStateSync()
        shizukuEngine.release()
        super.onTerminate()
    }
}
