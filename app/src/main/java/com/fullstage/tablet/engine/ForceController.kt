package com.fullstage.tablet.engine

import android.content.Context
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
 * Zero-lag orchestrator:
 * - Persistent Android 13–16 fullscreen overrides (`setUserMinAspectRatio` + `am compat`)
 *   are applied ONCE when saved/toggled, NOT repeated on every foreground switch.
 * - While using a forced app with default settings (100% DPI, no floating pill),
 *   ZERO overlays and ZERO shell commands run at runtime -> full 120Hz/144Hz smoothness.
 * - Optional per-app DPI, HyperOS letterbox override, or floating pill only run when
 *   explicitly enabled for that app, and auto-restore cleanly on exit.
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
    private val pausedPackages = mutableSetOf<String>()

    private val floatingOverlay = FloatingControlOverlay(
        context = context,
        onTogglePause = { togglePauseForActiveApp() },
        onAdjustDpi = { delta -> adjustActiveAppDpi(delta) }
    )

    fun onForegroundPackageChanged(packageName: String) {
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

    /**
     * Persists native Android overrides ONCE when user toggles or edits a profile.
     */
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
                Log.d(TAG, "Saved persistent overrides for ${profile.packageName}:\n$report")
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
     * Applies persistent overrides, force-stops the app so Android loads the new
     * aspect-ratio & compat flags immediately, and invokes [onReadyToLaunch].
     */
    fun prepareAndRelaunch(profile: AppProfile, onReadyToLaunch: () -> Unit) {
        scope.launch {
            val shizukuReady = shizukuEngine.isReady()
            val needsOverlay = profile.forceMode == ForceMode.OVERLAY_ONLY ||
                (profile.forceMode == ForceMode.AUTO_HYBRID && !shizukuReady) ||
                (shizukuReady && profile.disableTabletLetterbox)

            // 1. Lock landscape orientation overlay FIRST (before disabling tablet letterbox)
            //    so the display stays in landscape instead of snapping to portrait!
            if (needsOverlay) {
                overlayEngine.applyOrientation(profile.orientationMode)
                hasAnyRuntimeOverrideActive = true
                delay(120L)
            }

            // 2. Apply native overrides + optional letterbox removal + clean app restart
            if (shizukuReady && profile.forceMode != ForceMode.OVERLAY_ONLY) {
                shizukuEngine.applyPersistentFullscreenOverrides(
                    packageName = profile.packageName,
                    mode = profile.aspectRatioMode,
                    forceResizable = profile.forceResizable
                )
                if (profile.disableTabletLetterbox) {
                    shizukuEngine.disableLetterboxForSession()
                    hasAnyRuntimeOverrideActive = true
                }
                if (profile.dpiScalePercent != 100) {
                    shizukuEngine.applyDpiScale(profile.dpiScalePercent)
                    hasAnyRuntimeOverrideActive = true
                }
                shizukuEngine.forceStopApp(profile.packageName)
                delay(180L)
            }

            currentForegroundPackage = profile.packageName
            onReadyToLaunch()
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

    /**
     * Only activates runtime overlays / DPI / letterbox switches if this profile actually
     * needs them. For pure Shizuku Native profiles at 100% DPI with no floating pill,
     * this performs ZERO shell commands and adds ZERO overlays (native 120Hz speed).
     */
    private suspend fun applyRuntimeSession(profile: AppProfile) {
        val isPaused = pausedPackages.contains(profile.packageName)
        val settings = repository.settings.value
        val shizukuReady = shizukuEngine.isReady()
        val appLabel = resolveAppLabel(profile.packageName)

        if (isPaused) {
            overlayEngine.clear()
            shizukuEngine.restoreLetterboxSetting()
            shizukuEngine.restoreDensity()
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
        // Only attach orientation overlay if:
        // 1. User selected OVERLAY_ONLY, OR
        // 2. Shizuku is NOT connected (AUTO_HYBRID fallback), OR
        // 3. User explicitly enabled the HyperOS letterbox workaround for this app.
        val needsOverlay = profile.forceMode == ForceMode.OVERLAY_ONLY ||
            (profile.forceMode == ForceMode.AUTO_HYBRID && !shizukuReady) ||
            (useShizuku && profile.disableTabletLetterbox)

        val needsDpiChange = useShizuku && profile.dpiScalePercent != 100
        val needsLetterboxChange = useShizuku && profile.disableTabletLetterbox
        val showPill = profile.showFloatingToggle && settings.floatingBubbleEnabled

        var appliedDpi: Int? = null
        var baseDpi: Int? = shizukuEngine.getCachedBaseDpi()

        if (needsLetterboxChange) {
            shizukuEngine.disableLetterboxForSession()
        } else {
            shizukuEngine.restoreLetterboxSetting()
        }

        if (needsDpiChange) {
            val (target, base) = shizukuEngine.applyDpiScale(profile.dpiScalePercent)
            appliedDpi = target
            baseDpi = base
        } else {
            shizukuEngine.restoreDensity()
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

        hasAnyRuntimeOverrideActive = overlayApplied || needsDpiChange || needsLetterboxChange || showPill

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
            shizukuEngine.restoreLetterboxSetting()
            shizukuEngine.restoreDensity()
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
