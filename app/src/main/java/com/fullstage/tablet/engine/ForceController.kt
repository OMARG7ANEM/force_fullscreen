package com.fullstage.tablet.engine

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fullstage.tablet.data.ActiveSessionState
import com.fullstage.tablet.data.AppProfile
import com.fullstage.tablet.data.AspectRatioMode
import com.fullstage.tablet.data.ForceMode
import com.fullstage.tablet.data.FullscreenStrategy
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
 * Zero-lag orchestrator supporting 4 native Android 13–17 / HyperOS fullscreen strategies
 * with guaranteed automatic restoration when leaving forced apps.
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
    private var hasAnyRuntimeOverrideActive: Boolean = false
    @Volatile
    private var launchGraceUntilMs: Long = 0L
    @Volatile
    private var pendingLaunchPackage: String? = null
    private val pausedPackages = mutableSetOf<String>()

    private val floatingOverlay = FloatingControlOverlay(
        context = context,
        onTogglePause = { togglePauseForActiveApp() },
        onAdjustDpi = { delta -> adjustActiveAppDpi(delta) }
    )

    fun onReturnedToFullStage() {
        if (SystemClock.elapsedRealtime() < launchGraceUntilMs) {
            Log.d(TAG, "Ignoring FullStage window event during launch grace window")
            return
        }
        currentForegroundPackage = context.packageName
        restoreNormalState()
    }

    fun onForegroundPackageChanged(packageName: String) {
        if (SystemClock.elapsedRealtime() < launchGraceUntilMs && packageName != pendingLaunchPackage) {
            return
        }
        if (packageName == currentForegroundPackage) return
        currentForegroundPackage = packageName

        pendingTransitionJob?.cancel()
        pendingTransitionJob = scope.launch {
            val settings = repository.settings.value
            val profile = repository.getProfile(packageName)

            if (!settings.masterEnabled || profile == null || !profile.enabled) {
                if (hasAnyRuntimeOverrideActive) {
                    delay(settings.restoreDelayMs)
                    if (currentForegroundPackage == packageName) {
                        restoreNormalState()
                    }
                }
                return@launch
            }

            applyRuntimeSession(profile)
        }
    }

    fun onProfileSaved(profile: AppProfile) {
        scope.launch {
            if (shizukuEngine.isReady()) {
                val targetMode = if (profile.enabled && profile.forceMode != ForceMode.OVERLAY_ONLY) {
                    profile.aspectRatioMode
                } else {
                    AspectRatioMode.UNSET
                }
                val report = shizukuEngine.applyPersistentFullscreenOverrides(
                    packageName = profile.packageName,
                    mode = targetMode,
                    forceResizable = profile.forceResizable
                )
                Log.d(TAG, "Saved persistent overrides for ${profile.packageName}: $report")
            }

            if (currentForegroundPackage == profile.packageName) {
                if (profile.enabled && repository.settings.value.masterEnabled) {
                    applyRuntimeSession(profile)
                } else {
                    restoreNormalState()
                }
            }
        }
    }

    /**
     * Applies the chosen strategy, force-stops the app for a clean launch, and launches it
     * (either directly in Maximized Freeform mode or via standard intent).
     */
    fun prepareAndRelaunch(profile: AppProfile, onStandardLaunch: () -> Unit) {
        // Prevent dismissing ProfileEditorSheet from triggering restoreNormalState() before the target app opens
        pendingLaunchPackage = profile.packageName
        launchGraceUntilMs = SystemClock.elapsedRealtime() + 3500L
        currentForegroundPackage = profile.packageName

        scope.launch {
            val shizukuReady = shizukuEngine.isReady()
            val useShizuku = shizukuReady && profile.forceMode != ForceMode.OVERLAY_ONLY

            if (useShizuku) {
                shizukuEngine.applyPersistentFullscreenOverrides(
                    packageName = profile.packageName,
                    mode = profile.aspectRatioMode,
                    forceResizable = profile.forceResizable
                )

                if (profile.dpiScalePercent != 100) {
                    shizukuEngine.applyDpiScale(profile.dpiScalePercent)
                    hasAnyRuntimeOverrideActive = true
                }

                when (profile.strategy) {
                    FullscreenStrategy.FIXED_ROTATION -> {
                        shizukuEngine.enableFixedLandscapeRotation()
                        hasAnyRuntimeOverrideActive = true
                        shizukuEngine.forceStopApp(profile.packageName)
                        delay(180L)
                        onStandardLaunch()
                    }

                    FullscreenStrategy.FREEFORM_FULLSCREEN -> {
                        val launched = shizukuEngine.launchInMaximizedFreeform(profile.packageName)
                        if (!launched) {
                            onStandardLaunch()
                        }
                    }

                    FullscreenStrategy.LETTERBOX_EXPAND -> {
                        shizukuEngine.enableExpandedLetterboxStyle()
                        hasAnyRuntimeOverrideActive = true
                        shizukuEngine.forceStopApp(profile.packageName)
                        delay(180L)
                        onStandardLaunch()
                    }

                    FullscreenStrategy.NATIVE_COMPAT -> {
                        shizukuEngine.forceStopApp(profile.packageName)
                        delay(180L)
                        onStandardLaunch()
                    }
                }
            } else {
                overlayEngine.applyOrientation(profile.orientationMode)
                hasAnyRuntimeOverrideActive = true
                delay(120L)
                onStandardLaunch()
            }
        }
    }

    suspend fun runDiagnostics(packageName: String): String {
        return shizukuEngine.runDiagnostics(packageName)
    }

    suspend fun runMiuiCommandAndRelaunch(packageName: String, args: String): String {
        val output = shizukuEngine.runMiuiEmbeddingCommand(args)
        shizukuEngine.forceStopApp(packageName)
        return output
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
                    applyRuntimeSession(profile)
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
                applyRuntimeSession(profile)
            } else {
                pausedPackages.add(pkg)
                overlayEngine.clear()
                shizukuEngine.restoreAllDisplayOverrides()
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
                    hasAnyRuntimeOverrideActive = true
                }
            }
        }
    }

    fun adjustActiveAppDpi(deltaPercent: Int) {
        val pkg = _session.value.activePackage ?: return
        scope.launch {
            val updated = repository.adjustDpiScale(pkg, deltaPercent)
            if (!pausedPackages.contains(pkg)) {
                applyRuntimeSession(updated)
            } else {
                floatingOverlay.showOrUpdate(
                    isPaused = true,
                    dpiScalePercent = updated.dpiScalePercent,
                    shizukuReady = shizukuEngine.isReady()
                )
            }
        }
    }

    private suspend fun applyRuntimeSession(profile: AppProfile) {
        val isPaused = pausedPackages.contains(profile.packageName)
        val settings = repository.settings.value
        val shizukuReady = shizukuEngine.isReady()
        val appLabel = resolveAppLabel(profile.packageName)

        if (isPaused) {
            overlayEngine.clear()
            shizukuEngine.restoreAllDisplayOverrides()
            val showPill = profile.showFloatingToggle && settings.floatingBubbleEnabled
            if (showPill) {
                floatingOverlay.showOrUpdate(
                    isPaused = true,
                    dpiScalePercent = profile.dpiScalePercent,
                    shizukuReady = shizukuReady
                )
                hasAnyRuntimeOverrideActive = true
            } else {
                floatingOverlay.hide()
                hasAnyRuntimeOverrideActive = false
            }
            _session.value = ActiveSessionState(
                activePackage = profile.packageName,
                activeAppName = appLabel,
                isPausedForCurrentApp = true,
                currentDpiScalePercent = profile.dpiScalePercent,
                baseDpi = shizukuEngine.getCachedBaseDpi()
            )
            return
        }

        val useShizuku = shizukuReady && profile.forceMode != ForceMode.OVERLAY_ONLY
        val needsOverlay = profile.forceMode == ForceMode.OVERLAY_ONLY ||
            (profile.forceMode == ForceMode.AUTO_HYBRID && !shizukuReady)

        val needsDpiChange = useShizuku && profile.dpiScalePercent != 100
        val showPill = profile.showFloatingToggle && settings.floatingBubbleEnabled

        var appliedDpi: Int? = null
        var baseDpi: Int? = shizukuEngine.getCachedBaseDpi()
        var strategyActive = false

        if (useShizuku) {
            when (profile.strategy) {
                FullscreenStrategy.FIXED_ROTATION -> {
                    shizukuEngine.enableFixedLandscapeRotation()
                    strategyActive = true
                }
                FullscreenStrategy.LETTERBOX_EXPAND -> {
                    shizukuEngine.enableExpandedLetterboxStyle()
                    strategyActive = true
                }
                FullscreenStrategy.FREEFORM_FULLSCREEN,
                FullscreenStrategy.NATIVE_COMPAT -> {
                    // No global display lock needed at runtime
                }
            }

            if (needsDpiChange) {
                val (target, base) = shizukuEngine.applyDpiScale(profile.dpiScalePercent)
                appliedDpi = target
                baseDpi = base
            } else {
                shizukuEngine.restoreDensity()
            }
        } else {
            shizukuEngine.restoreAllDisplayOverrides()
        }

        val overlayApplied = if (needsOverlay) {
            overlayEngine.applyOrientation(profile.orientationMode)
        } else {
            overlayEngine.clear()
            false
        }

        if (showPill) {
            floatingOverlay.showOrUpdate(
                isPaused = false,
                dpiScalePercent = profile.dpiScalePercent,
                shizukuReady = shizukuReady
            )
        } else {
            floatingOverlay.hide()
        }

        hasAnyRuntimeOverrideActive = overlayApplied || needsDpiChange || strategyActive || showPill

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
    }

    fun restoreNormalState() {
        if (!hasAnyRuntimeOverrideActive && !overlayEngine.isActive()) return
        scope.launch {
            overlayEngine.clear()
            floatingOverlay.hide()
            shizukuEngine.restoreAllDisplayOverrides()
            hasAnyRuntimeOverrideActive = false
            _session.value = ActiveSessionState(
                baseDpi = shizukuEngine.getCachedBaseDpi()
            )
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
