package com.fullstage.tablet.engine

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.fullstage.tablet.data.ActiveSessionState
import com.fullstage.tablet.data.AppProfile
import com.fullstage.tablet.data.AspectRatioMode
import com.fullstage.tablet.data.ForceMode
import com.fullstage.tablet.data.ProfileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Central orchestrator that coordinates:
 * - Foreground package changes (debounced to avoid flickering on dialogs/keyboards)
 * - Shizuku native aspect-ratio + force-resizable + per-app DPI scaling
 * - Standard overlay orientation forcing
 * - Floating quick-toggle pill & safe auto-restoration
 */
class ForceController(
    private val context: Context,
    val repository: ProfileRepository,
    val shizukuEngine: ShizukuEngine,
    val overlayEngine: OverlayEngine
) {
    companion object {
        private const val TAG = "FullStage.Controller"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _session = MutableStateFlow(ActiveSessionState())
    val session: StateFlow<ActiveSessionState> = _session.asStateFlow()

    private var pendingTransitionJob: Job? = null
    private var currentForegroundPackage: String? = null
    private val pausedPackages = mutableSetOf<String>()

    private val floatingOverlay = FloatingControlOverlay(
        context = context,
        onTogglePause = { togglePauseForActiveApp() },
        onAdjustDpi = { delta -> adjustActiveAppDpi(delta) }
    )

    /**
     * Called by AppMonitorAccessibilityService whenever a real app window becomes foreground.
     */
    fun onForegroundPackageChanged(packageName: String) {
        if (packageName == currentForegroundPackage) return
        currentForegroundPackage = packageName

        pendingTransitionJob?.cancel()
        pendingTransitionJob = scope.launch {
            val settings = repository.settings.value
            val profile = repository.getProfile(packageName)

            if (!settings.masterEnabled || profile == null || !profile.enabled) {
                // Slight debounce before restoring so transient system overlays don't flicker
                delay(settings.restoreDelayMs)
                if (currentForegroundPackage == packageName) {
                    restoreNormalState()
                }
                return@launch
            }

            applyProfile(profile)
        }
    }

    /**
     * Called when the user saves a profile in the UI — immediately syncs Android 14+
     * native aspect-ratio overrides via Shizuku so they take effect on next app launch.
     */
    fun onProfileSaved(profile: AppProfile) {
        scope.launch {
            if (shizukuEngine.isReady()) {
                if (profile.enabled && profile.forceMode != ForceMode.OVERLAY_ONLY) {
                    shizukuEngine.applyAspectRatio(profile.packageName, profile.aspectRatioMode)
                    if (profile.forceResizable) {
                        shizukuEngine.setForceResizable(true)
                    }
                } else {
                    shizukuEngine.applyAspectRatio(profile.packageName, AspectRatioMode.UNSET)
                }
            }

            // If this app is currently foreground, re-apply immediately
            if (currentForegroundPackage == profile.packageName) {
                if (profile.enabled && repository.settings.value.masterEnabled) {
                    applyProfile(profile)
                } else {
                    restoreNormalState()
                }
            }
        }
    }

    fun setMasterEnabled(enabled: Boolean) {
        scope.launch {
            repository.updateSettings { it.copy(masterEnabled = enabled) }
            if (!enabled) {
                restoreNormalState()
            } else {
                val activePkg = currentForegroundPackage ?: return@launch
                val profile = repository.getProfile(activePkg)
                if (profile != null && profile.enabled) {
                    applyProfile(profile)
                }
            }
        }
    }

    fun toggleMasterEnabled() {
        setMasterEnabled(!repository.settings.value.masterEnabled)
    }

    fun togglePauseForActiveApp() {
        val pkg = _session.value.activePackage ?: currentForegroundPackage ?: return
        scope.launch {
            val profile = repository.getProfile(pkg) ?: return@launch
            if (pausedPackages.contains(pkg)) {
                pausedPackages.remove(pkg)
                applyProfile(profile)
            } else {
                pausedPackages.add(pkg)
                overlayEngine.clear()
                shizukuEngine.restoreLetterboxSetting()
                shizukuEngine.restoreDensity()
                _session.value = _session.value.copy(
                    isPausedForCurrentApp = true,
                    usingOverlay = false,
                    usingShizuku = false,
                    appliedDpi = shizukuEngine.getCachedBaseDpi()
                )
                if (profile.showFloatingToggle && repository.settings.value.floatingBubbleEnabled) {
                    floatingOverlay.showOrUpdate(
                        isPaused = true,
                        dpiScalePercent = profile.dpiScalePercent,
                        shizukuReady = shizukuEngine.isReady()
                    )
                }
            }
        }
    }

    fun adjustActiveAppDpi(deltaPercent: Int) {
        val pkg = _session.value.activePackage ?: return
        scope.launch {
            val updated = repository.adjustDpiScale(pkg, deltaPercent)
            if (!pausedPackages.contains(pkg)) {
                applyProfile(updated)
            } else {
                floatingOverlay.showOrUpdate(
                    isPaused = true,
                    dpiScalePercent = updated.dpiScalePercent,
                    shizukuReady = shizukuEngine.isReady()
                )
            }
        }
    }

    private suspend fun applyProfile(profile: AppProfile) {
        val isPaused = pausedPackages.contains(profile.packageName)
        val settings = repository.settings.value
        val shizukuReady = shizukuEngine.isReady()
        val appLabel = resolveAppLabel(profile.packageName)

        if (isPaused) {
            overlayEngine.clear()
            shizukuEngine.restoreLetterboxSetting()
            shizukuEngine.restoreDensity()
            _session.value = ActiveSessionState(
                activePackage = profile.packageName,
                activeAppName = appLabel,
                isPausedForCurrentApp = true,
                currentDpiScalePercent = profile.dpiScalePercent,
                baseDpi = shizukuEngine.getCachedBaseDpi()
            )
            if (profile.showFloatingToggle && settings.floatingBubbleEnabled) {
                floatingOverlay.showOrUpdate(
                    isPaused = true,
                    dpiScalePercent = profile.dpiScalePercent,
                    shizukuReady = shizukuReady
                )
            } else {
                floatingOverlay.hide()
            }
            return
        }

        val useShizuku = shizukuReady && profile.forceMode != ForceMode.OVERLAY_ONLY
        val useOverlay = profile.forceMode == ForceMode.OVERLAY_ONLY ||
            profile.forceMode == ForceMode.AUTO_HYBRID

        var appliedDpi: Int? = null
        var baseDpi: Int? = shizukuEngine.getCachedBaseDpi()

        if (useShizuku) {
            shizukuEngine.applyAspectRatio(profile.packageName, profile.aspectRatioMode)
            if (profile.forceResizable) {
                shizukuEngine.setForceResizable(true)
            }
            if (profile.aspectRatioMode != AspectRatioMode.UNSET) {
                shizukuEngine.disableLetterboxForSession()
            } else {
                shizukuEngine.restoreLetterboxSetting()
            }
            val (target, base) = shizukuEngine.applyDpiScale(profile.dpiScalePercent)
            appliedDpi = target
            baseDpi = base
        } else {
            shizukuEngine.restoreLetterboxSetting()
            shizukuEngine.restoreDensity()
        }

        val overlayApplied = if (useOverlay) {
            overlayEngine.applyOrientation(profile.orientationMode)
        } else {
            overlayEngine.clear()
            false
        }

        _session.value = ActiveSessionState(
            activePackage = profile.packageName,
            activeAppName = appLabel,
            isPausedForCurrentApp = false,
            usingShizuku = useShizuku,
            usingOverlay = overlayApplied,
            appliedDpi = appliedDpi,
            baseDpi = baseDpi,
            currentDpiScalePercent = profile.dpiScalePercent
        )

        if (profile.showFloatingToggle && settings.floatingBubbleEnabled) {
            floatingOverlay.showOrUpdate(
                isPaused = false,
                dpiScalePercent = profile.dpiScalePercent,
                shizukuReady = shizukuReady
            )
        } else {
            floatingOverlay.hide()
        }

        Log.d(
            TAG,
            "Applied profile for ${profile.packageName}: shizuku=$useShizuku overlay=$overlayApplied dpi=$appliedDpi"
        )
    }

    fun restoreNormalState() {
        scope.launch {
            overlayEngine.clear()
            floatingOverlay.hide()
            shizukuEngine.restoreLetterboxSetting()
            shizukuEngine.restoreDensity()
            _session.value = ActiveSessionState(
                baseDpi = shizukuEngine.getCachedBaseDpi()
            )
        }
    }

    /**
     * Applies overrides, force-stops the target app (so Android's `am compat` flags take
     * effect on a clean launch), and invokes [onReadyToLaunch].
     */
    fun prepareAndRelaunch(profile: AppProfile, onReadyToLaunch: () -> Unit) {
        scope.launch {
            if (shizukuEngine.isReady() && profile.forceMode != ForceMode.OVERLAY_ONLY) {
                shizukuEngine.applyAspectRatio(profile.packageName, profile.aspectRatioMode)
                if (profile.forceResizable) {
                    shizukuEngine.setForceResizable(true)
                }
                if (profile.aspectRatioMode != AspectRatioMode.UNSET) {
                    shizukuEngine.disableLetterboxForSession()
                }
                shizukuEngine.forceStopApp(profile.packageName)
                delay(200L)
            }
            onReadyToLaunch()
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveAppLabel(packageName: String): String {
        return runCatching {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)
    }
}
