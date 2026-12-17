package com.fullstage.tablet

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import com.fullstage.tablet.service.AccessibilityKeeper
import com.fullstage.tablet.service.FullStageKeepAliveService
import com.fullstage.tablet.ui.FullStageScreen
import com.fullstage.tablet.ui.MainViewModel
import com.fullstage.tablet.ui.theme.FullStageTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Allow FullStage's own UI to scroll at the tablet's full native refresh rate (e.g. 144Hz)
        runCatching {
            val dm = getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val maxHz = display?.supportedModes?.maxOfOrNull { it.refreshRate }
            if (maxHz != null && maxHz > 60f) {
                window.attributes = window.attributes.apply {
                    preferredRefreshRate = maxHz
                }
            }
        }
        val app = application as? FullStageApp
        val s = app?.repository?.settings?.value
        if (s != null && s.masterEnabled && s.persistentNotificationEnabled) {
            FullStageKeepAliveService.start(this)
        } else {
            FullStageKeepAliveService.stop(this)
        }
        setContent {
            FullStageTheme {
                FullStageScreen(
                    viewModel = viewModel,
                    onOpenOverlaySettings = { openOverlayPermissionSettings() },
                    onOpenAccessibilitySettings = { openAccessibilitySettings() },
                    onRequestIgnoreBatteryOptimizations = { openIgnoreBatteryOptimizations() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshSystemState()
        viewModel.forceController.onReturnedToFullStage()

        val app = application as? FullStageApp
        lifecycleScope.launch {
            viewModel.repository.isLoaded.first { it }
            val s = viewModel.repository.settings.value

            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            runCatching {
                am?.appTasks?.forEach { it.setExcludeFromRecents(s.hideFromRecents) }
            }

            if (s.masterEnabled && s.persistentNotificationEnabled) {
                FullStageKeepAliveService.start(this@MainActivity)
            } else {
                FullStageKeepAliveService.stop(this@MainActivity)
            }

            if (s.masterEnabled && s.autoRecoverAccessibility) {
                if (AccessibilityKeeper.hasWriteSecureSettings(this@MainActivity)) {
                    AccessibilityKeeper.scheduleWatchdog(applicationContext)
                }
                if (AccessibilityKeeper.hasWriteSecureSettings(this@MainActivity) ||
                    (app?.shizukuEngine?.isReady() == true)
                ) {
                    val recovered = AccessibilityKeeper.ensureEnabled(applicationContext)
                    if (recovered) {
                        viewModel.refreshSystemState()
                    }
                }
            }
        }
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    @SuppressLint("BatteryLife")
    private fun openIgnoreBatteryOptimizations() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }
}
