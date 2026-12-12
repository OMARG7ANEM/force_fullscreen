package com.fullstage.tablet.engine

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fullstage.tablet.data.ActiveSessionState
import com.fullstage.tablet.data.AppProfile
import com.fullstage.tablet.data.ForceMode
import com.fullstage.tablet.data.FullscreenStrategy
import com.fullstage.tablet.data.OrientationMode
import com.fullstage.tablet.data.ProfileRepository
import com.fullstage.tablet.data.ShizukuStatus
import com.fullstage.tablet.service.FullStageKeepAliveService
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
 * Full-functionality zero-lag orchestrator for Xiaomi HyperOS / Android 13–17 tablets:
 * 1. Persistent native rule (applied once on toggle/save):
 *    `cmd miui_embedding_window enable <pkg>` + `set-fixedOri <pkg> disable::true`
 *    + Android 16/17 `UNIVERSAL_RESIZABLE_BY_DEFAULT`
 * 2. Scoped foreground landscape lock (applied ONLY while a forced app is open):
 *    `wm user-rotation -d 0 lock <landscapeRot>` + `wm fixed-to-user-rotation -d 0 enabled`
 *    (zero overlays -> full 120Hz/144Hz smoothness)
 * 3. Guaranteed automatic unlock on exit (Home, Recents, other apps, FullStage, Screen Off, Pause):
 *    `wm fixed-to-user-rotation -d 0 default` + `wm user-rotation -d 0 free` + original auto-rotate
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
    @Volatile
    private var activeForcedPackage: String? = null
    @Volatile
    private var lastNonForcedRotation: Int? = null
    private var hasAnyRuntimeOverrideActive: Boolean = false
    @Volatile
    private var launchGraceUntilMs: Long = 0L
    @Volatile
    private var pendingLaunchPackage: String? = null
    private val pausedPackages = mutableSetOf<String>()
    private val appliedHyperOsThisBoot = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private val floatingOverlay = FloatingControlOverlay(
        context = context,
        onTogglePause = { togglePauseForActiveApp() },
        onAdjustDpi = { delta -> adjustActiveAppDpi(delta) },
        onRotateToggle = { rotateActiveAppManually() }
    )

    private val sensorRotationTracker = SensorRotationTracker(context) { targetRot ->
        scope.launch {
            if (hasAnyRuntimeOverrideActive && shizukuEngine.isReady()) {
                shizukuEngine.enableFixedLandscapeRotation(targetRot)
            }
        }
    }

    init {
        // Auto-sync all enabled HyperOS rules whenever Shizuku connects (e.g. after tablet reboot)
        scope.launch {
            shizukuEngine.status.collect { status ->
                if (status == ShizukuStatus.READY && repository.settings.value.masterEnabled) {
                    delay(400L)
                    val enabledProfiles = repository.profiles.value.values.filter {
                        it.enabled && it.forceMode != ForceMode.OVERLAY_ONLY
                    }
                    for (profile in enabledProfiles) {
                        val useHyperOs = profile.strategy != FullscreenStrategy.NATIVE_COMPAT
                        shizukuEngine.applyPersistentFullscreenOverrides(
                            packageName = profile.packageName,
                            enabled = true,
                            useHyperOsNative = useHyperOs,
                            forceResizable = profile.forceResizable
                        )
                    }
                }
            }
        }
    }

    fun onReturnedToFullStage() {
        if (SystemClock.elapsedRealtime() < launchGraceUntilMs) {
            Log.d(TAG, "Ignoring FullStage window event during launch grace window")
            return
        }
        activeForcedPackage = null
        pendingLaunchPackage = null
        lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        restoreNormalState(forceUnlock = true)
    }

    fun onScreenOff() {
        launchGraceUntilMs = 0L
        pendingLaunchPackage = null
        activeForcedPackage = null
        restoreNormalState(forceUnlock = true)
    }

    fun onForegroundPackageChanged(packageName: String) {
        repository.recordRecentPackage(packageName)

        val now = SystemClock.elapsedRealtime()
        if (now < launchGraceUntilMs) {
            if (packageName == pendingLaunchPackage) {
                // Target app actually opened! End grace window immediately so exiting anytime unlocks rotation.
                launchGraceUntilMs = 0L
                pendingLaunchPackage = null
            } else {
                return
            }
        }

        // Already running this forced app (e.g., user tapped a tab or dialog inside Fiverr) -> keep active!
        if (packageName == activeForcedPackage && hasAnyRuntimeOverrideActive) {
            return
        }

        pendingTransitionJob?.cancel()
        pendingTransitionJob = scope.launch {
            val settings = repository.settings.value
            val profile = repository.getProfile(packageName)

            if (settings.masterEnabled && profile != null && profile.enabled) {
                activeForcedPackage = packageName
                applyRuntimeSession(profile)
                return@launch
            }

            // Incoming event is NOT a forced app.
            // If no forced app is active, just record the tablet's current physical/display rotation
            // (e.g., Landscape on Home Screen) so launching a forced app next knows the real orientation!
            val currentForced = activeForcedPackage
            if (currentForced == null && !hasAnyRuntimeOverrideActive) {
                lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
                return@launch
            }

            // A forced app IS active: debounce briefly, then verify against Android's REAL
            // `topResumedActivity` via Shizuku so Xiaomi overlays / popups / webviews NEVER
            // falsely unlock rotation and snap the app back to portrait!
            delay(settings.restoreDelayMs.coerceIn(180L, 350L))
            val realTopPkg = shizukuEngine.getTopResumedPackage()
            if (realTopPkg == currentForced) {
                Log.d(TAG, "Ignored transient window event from $packageName; $currentForced is still topResumedActivity")
                return@launch
            }

            // If real top switched directly to ANOTHER forced app, activate that one instead!
            if (realTopPkg != null && settings.masterEnabled) {
                val realProfile = repository.getProfile(realTopPkg)
                if (realProfile != null && realProfile.enabled) {
                    activeForcedPackage = realTopPkg
                    applyRuntimeSession(realProfile)
                    return@launch
                }
            }

            // User genuinely exited the forced app -> restore normal tablet rotation cleanly!
            activeForcedPackage = null
            restoreNormalState(forceUnlock = true)
            delay(150L)
            lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        }
    }

    /**
     * Persists or reverts native HyperOS / Android 17 fullscreen rules ONCE when a profile
     * is toggled or edited, and force-stops the app so the change applies cleanly on next launch.
     */
    fun onProfileSaved(profile: AppProfile) {
        scope.launch {
            if (shizukuEngine.isReady()) {
                val masterOn = repository.settings.value.masterEnabled
                val shouldEnable = masterOn && profile.enabled && profile.forceMode != ForceMode.OVERLAY_ONLY
                val useHyperOs = profile.strategy == FullscreenStrategy.HYPEROS_NATIVE ||
                    profile.strategy == FullscreenStrategy.FIXED_ROTATION ||
                    profile.strategy == FullscreenStrategy.LETTERBOX_EXPAND

                val report = shizukuEngine.applyPersistentFullscreenOverrides(
                    packageName = profile.packageName,
                    enabled = shouldEnable,
                    useHyperOsNative = useHyperOs,
                    forceResizable = profile.forceResizable
                )
                if (shouldEnable) {
                    appliedHyperOsThisBoot.add(profile.packageName)
                } else {
                    appliedHyperOsThisBoot.remove(profile.packageName)
                }
                shizukuEngine.forceStopApp(profile.packageName)
                Log.d(TAG, "Saved persistent overrides for ${profile.packageName}:\n$report")
            }
            FullStageKeepAliveService.refreshNotification(context)

            if (activeForcedPackage == profile.packageName) {
                if (profile.enabled && repository.settings.value.masterEnabled) {
                    applyRuntimeSession(profile)
                } else {
                    activeForcedPackage = null
                    restoreNormalState(forceUnlock = true)
                }
            }
        }
    }

    /**
     * Applies persistent HyperOS rules + foreground landscape lock, force-stops the app
     * for a clean start, and launches it into full-screen landscape.
     */
    fun prepareAndRelaunch(profile: AppProfile, onStandardLaunch: () -> Unit) {
        lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        pendingLaunchPackage = profile.packageName
        launchGraceUntilMs = SystemClock.elapsedRealtime() + 3000L
        activeForcedPackage = profile.packageName

        scope.launch {
            val shizukuReady = shizukuEngine.isReady()
            val useShizuku = shizukuReady && profile.forceMode != ForceMode.OVERLAY_ONLY

            if (useShizuku) {
                val useHyperOs = profile.strategy == FullscreenStrategy.HYPEROS_NATIVE ||
                    profile.strategy == FullscreenStrategy.FIXED_ROTATION ||
                    profile.strategy == FullscreenStrategy.LETTERBOX_EXPAND

                shizukuEngine.applyPersistentFullscreenOverrides(
                    packageName = profile.packageName,
                    enabled = true,
                    useHyperOsNative = useHyperOs,
                    forceResizable = profile.forceResizable
                )

                if (profile.lockLandscapeWhileOpen && profile.strategy != FullscreenStrategy.FREEFORM_FULLSCREEN) {
                    applyShizukuRotationForProfile(profile)
                    hasAnyRuntimeOverrideActive = true
                }

                if (profile.dpiScalePercent != 100) {
                    shizukuEngine.applyDpiScale(profile.dpiScalePercent)
                    hasAnyRuntimeOverrideActive = true
                }

                if (profile.showFloatingToggle && repository.settings.value.floatingBubbleEnabled) {
                    floatingOverlay.showOrUpdate(
                        isPaused = false,
                        dpiScalePercent = profile.dpiScalePercent,
                        shizukuReady = true
                    )
                    hasAnyRuntimeOverrideActive = true
                }

                when (profile.strategy) {
                    FullscreenStrategy.FREEFORM_FULLSCREEN -> {
                        val launched = shizukuEngine.launchInMaximizedFreeform(profile.packageName)
                        if (!launched) {
                            onStandardLaunch()
                        }
                    }

                    else -> {
                        shizukuEngine.forceStopApp(profile.packageName)
                        delay(160L)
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

    fun syncAllEnabledProfiles() {
        scope.launch {
            if (!shizukuEngine.isReady()) return@launch
            val masterOn = repository.settings.value.masterEnabled
            val profiles = repository.profiles.value.values.filter {
                it.forceMode != ForceMode.OVERLAY_ONLY
            }
            for (profile in profiles) {
                val useHyperOs = profile.strategy != FullscreenStrategy.NATIVE_COMPAT
                shizukuEngine.applyPersistentFullscreenOverrides(
                    packageName = profile.packageName,
                    enabled = masterOn && profile.enabled,
                    useHyperOsNative = useHyperOs,
                    forceResizable = profile.forceResizable
                )
            }
            FullStageKeepAliveService.refreshNotification(context)
        }
    }

    fun setMasterEnabled(enabled: Boolean) {
        scope.launch {
            repository.updateSettings { it.copy(masterEnabled = enabled) }

            if (shizukuEngine.isReady()) {
                val enabledProfiles = repository.profiles.value.values.filter {
                    it.enabled && it.forceMode != ForceMode.OVERLAY_ONLY
                }
                for (profile in enabledProfiles) {
                    val useHyperOs = profile.strategy != FullscreenStrategy.NATIVE_COMPAT
                    shizukuEngine.applyPersistentFullscreenOverrides(
                        packageName = profile.packageName,
                        enabled = enabled,
                        useHyperOsNative = useHyperOs,
                        forceResizable = profile.forceResizable
                    )
                }
            }

            if (!enabled) {
                FullStageKeepAliveService.stop(context)
                activeForcedPackage = null
                appliedHyperOsThisBoot.clear()
                restoreNormalState(forceUnlock = true)
            } else {
                FullStageKeepAliveService.start(context)
                val activePkg = activeForcedPackage ?: shizukuEngine.getTopResumedPackage() ?: return@launch
                val profile = repository.getProfile(activePkg)
                if (profile != null && profile.enabled) {
                    activeForcedPackage = activePkg
                    applyRuntimeSession(profile)
                }
            }
        }
    }

    fun toggleMasterEnabled() {
        setMasterEnabled(!repository.settings.value.masterEnabled)
    }

    fun rotateActiveAppManually() {
        scope.launch {
            if (!shizukuEngine.isReady()) return@launch
            // Pause sensor auto-flip for this manual choice so it doesn't fight the user's button tap
            sensorRotationTracker.stop()
            val newRot = shizukuEngine.toggleLandscapePortrait()
            if (newRot != null) {
                hasAnyRuntimeOverrideActive = true
            }
        }
    }

    private suspend fun applyShizukuRotationForProfile(profile: AppProfile) {
        val (landPrimary, landReverse) = shizukuEngine.getLandscapeRotations()
        val (portPrimary, portReverse) = shizukuEngine.getPortraitRotations()

        // Use the tablet's real pre-launch orientation (e.g., Landscape on Home Screen) instead of
        // the brief Portrait rotation that a portrait-locked app forces before Accessibility fires!
        val preferredRot = lastNonForcedRotation ?: shizukuEngine.getCurrentDisplayRotation()

        val initialRot = when (profile.orientationMode) {
            OrientationMode.LANDSCAPE -> landPrimary
            OrientationMode.REVERSE_LANDSCAPE -> landReverse
            OrientationMode.SENSOR_LANDSCAPE -> {
                if (preferredRot == landReverse) landReverse else landPrimary
            }
            OrientationMode.FULL_SENSOR -> {
                preferredRot
            }
        }

        val locked = shizukuEngine.enableFixedLandscapeRotation(initialRot)
        val allowedSet = when (profile.orientationMode) {
            OrientationMode.SENSOR_LANDSCAPE -> setOf(landPrimary, landReverse)
            OrientationMode.FULL_SENSOR -> setOf(landPrimary, landReverse, portPrimary, portReverse)
            OrientationMode.LANDSCAPE -> setOf(landPrimary)
            OrientationMode.REVERSE_LANDSCAPE -> setOf(landReverse)
        }
        // Pass null as initialRotation in FULL_SENSOR so the physical accelerometer immediately
        // corrects the screen to match how the user is actually holding the tablet!
        val trackerSeed = if (profile.orientationMode == OrientationMode.FULL_SENSOR) null else (locked ?: initialRot)
        sensorRotationTracker.start(allowedSet, trackerSeed)
    }

    fun togglePauseForActiveApp() {
        val pkg = _session.value.activePackage ?: activeForcedPackage ?: return
        scope.launch {
            val profile = repository.getProfile(pkg) ?: return@launch
            if (pausedPackages.contains(pkg)) {
                pausedPackages.remove(pkg)
                applyRuntimeSession(profile)
            } else {
                pausedPackages.add(pkg)
                sensorRotationTracker.stop()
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

    /**
     * Runs when switching into a forced app from anywhere (Home Screen, Recents, etc.).
     * Locks display 0 to landscape (zero overlays, full 120Hz) and applies optional DPI/pill.
     */
    private suspend fun applyRuntimeSession(profile: AppProfile) {
        val isPaused = pausedPackages.contains(profile.packageName)
        val settings = repository.settings.value
        val shizukuReady = shizukuEngine.isReady()
        val appLabel = resolveAppLabel(profile.packageName)

        if (isPaused) {
            sensorRotationTracker.stop()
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

        val needsLandscapeLock = useShizuku &&
            profile.lockLandscapeWhileOpen &&
            profile.strategy != FullscreenStrategy.FREEFORM_FULLSCREEN
        val needsDpiChange = useShizuku && profile.dpiScalePercent != 100
        val showPill = profile.showFloatingToggle && settings.floatingBubbleEnabled

        // Set runtime active flag BEFORE starting SensorRotationTracker so sensor callbacks never get skipped
        hasAnyRuntimeOverrideActive = needsOverlay || needsLandscapeLock || needsDpiChange || showPill

        var appliedDpi: Int? = null
        var baseDpi: Int? = shizukuEngine.getCachedBaseDpi()

        if (useShizuku) {
            if (needsLandscapeLock) {
                // Ensure HyperOS embedding rule is applied even when launched directly from Home Screen
                val useHyperOs = profile.strategy == FullscreenStrategy.HYPEROS_NATIVE ||
                    profile.strategy == FullscreenStrategy.FIXED_ROTATION ||
                    profile.strategy == FullscreenStrategy.LETTERBOX_EXPAND
                if (useHyperOs && appliedHyperOsThisBoot.add(profile.packageName)) {
                    shizukuEngine.applyPersistentFullscreenOverrides(
                        packageName = profile.packageName,
                        enabled = true,
                        useHyperOsNative = true,
                        forceResizable = profile.forceResizable
                    )
                }
                applyShizukuRotationForProfile(profile)
            } else {
                sensorRotationTracker.stop()
                shizukuEngine.forceUnlockRotation()
            }

            if (needsDpiChange) {
                val (target, base) = shizukuEngine.applyDpiScale(profile.dpiScalePercent)
                appliedDpi = target
                baseDpi = base
            } else {
                shizukuEngine.restoreDensity()
            }
        } else {
            sensorRotationTracker.stop()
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

        hasAnyRuntimeOverrideActive = overlayApplied || needsLandscapeLock || needsDpiChange || showPill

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

    fun restoreNormalStateSync() {
        sensorRotationTracker.stop()
        overlayEngine.clear()
        floatingOverlay.hide()
        shizukuEngine.forceUnlockRotationBlocking()
        hasAnyRuntimeOverrideActive = false
    }

    fun restoreNormalState(forceUnlock: Boolean = false) {
        sensorRotationTracker.stop()
        if (!forceUnlock && !hasAnyRuntimeOverrideActive && !overlayEngine.isActive()) return
        scope.launch {
            overlayEngine.clear()
            floatingOverlay.hide()
            if (forceUnlock) {
                shizukuEngine.forceUnlockRotation()
            }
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
