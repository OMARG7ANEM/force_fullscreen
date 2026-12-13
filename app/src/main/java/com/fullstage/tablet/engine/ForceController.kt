package com.fullstage.tablet.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Full-functionality zero-lag orchestrator for Xiaomi HyperOS / Android 13–17 tablets:
 * 1. Persistent native rule (applied in background BEFORE launch — NEVER while an app is launching
 *    in the foreground so HyperOS/Android never force-closes an app on first launch):
 *    `cmd miui_embedding_window enable <pkg>` + `set-fixedOri <pkg> disable::true`
 *    + Android 16/17 `UNIVERSAL_RESIZABLE_BY_DEFAULT`
 * 2. Scoped foreground rotation control (zero overlays -> full 120Hz/144Hz smoothness):
 *    `wm user-rotation -d 0 lock <rot>` + `wm fixed-to-user-rotation -d 0 enabled` + `SensorRotationTracker`
 * 3. Universal `Rotate Now` support: works on ANY app (forced or non-forced) and auto-unlocks on exit.
 * 4. Guaranteed automatic unlock on exit (Home, Recents, other apps, FullStage, Screen Off, Pause).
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
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _session = MutableStateFlow(ActiveSessionState())
    val session: StateFlow<ActiveSessionState> = _session.asStateFlow()

    private var pendingTransitionJob: Job? = null
    @Volatile
    private var activeForcedPackage: String? = null
    @Volatile
    private var manualRotationPackage: String? = null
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
        shizukuEngine.isSessionActiveProvider = {
            activeForcedPackage != null || manualRotationPackage != null
        }

        // Wait until BOTH Shizuku is READY AND DataStore has finished loading profiles,
        // then sync all enabled apps cleanly in the background (skipping any currently-foreground
        // app so we never kill an app the user already has open).
        scope.launch {
            combine(shizukuEngine.status, repository.isLoaded) { status, loaded ->
                status == ShizukuStatus.READY && loaded
            }.collect { readyAndLoaded ->
                if (!readyAndLoaded) return@collect
                if (!repository.settings.value.masterEnabled) return@collect

                val currentTop = shizukuEngine.getTopResumedPackage()
                val enabledProfiles = repository.profiles.value.values.filter {
                    it.enabled && it.forceMode != ForceMode.OVERLAY_ONLY
                }
                for (profile in enabledProfiles) {
                    if (profile.packageName in appliedHyperOsThisBoot) continue
                    // Never apply `miui_embedding_window` / `am compat` while that app is actively open
                    if (profile.packageName == currentTop) {
                        if (shizukuEngine.isHyperOsEmbeddingEnabled(profile.packageName)) {
                            appliedHyperOsThisBoot.add(profile.packageName)
                        }
                        continue
                    }
                    val useHyperOs = profile.strategy != FullscreenStrategy.NATIVE_COMPAT
                    shizukuEngine.applyPersistentFullscreenOverrides(
                        packageName = profile.packageName,
                        enabled = true,
                        useHyperOsNative = useHyperOs,
                        forceResizable = profile.forceResizable
                    )
                    appliedHyperOsThisBoot.add(profile.packageName)
                }
                FullStageKeepAliveService.refreshNotification(context)
            }
        }
    }

    fun onReturnedToFullStage() {
        if (SystemClock.elapsedRealtime() < launchGraceUntilMs) {
            Log.d(TAG, "Ignoring FullStage window event during launch grace window")
            return
        }
        activeForcedPackage = null
        manualRotationPackage = null
        pendingLaunchPackage = null
        lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        restoreNormalState(forceUnlock = true)
    }

    fun onScreenOff() {
        launchGraceUntilMs = 0L
        pendingLaunchPackage = null
        activeForcedPackage = null
        manualRotationPackage = null
        restoreNormalState(forceUnlock = true)
    }

    fun onForegroundPackageChanged(packageName: String) {
        repository.recordRecentPackage(packageName)

        val now = SystemClock.elapsedRealtime()
        if (now < launchGraceUntilMs) {
            if (packageName == pendingLaunchPackage) {
                launchGraceUntilMs = 0L
                pendingLaunchPackage = null
            } else {
                return
            }
        }

        // Still inside the active forced or manually-rotated app (e.g., switching tabs) -> keep active!
        if (hasAnyRuntimeOverrideActive &&
            (packageName == activeForcedPackage || packageName == manualRotationPackage)
        ) {
            return
        }

        pendingTransitionJob?.cancel()
        pendingTransitionJob = scope.launch {
            val settings = repository.settings.value
            val profile = repository.getProfile(packageName)

            if (settings.masterEnabled && profile != null && profile.enabled) {
                manualRotationPackage = null
                activeForcedPackage = packageName
                applyRuntimeSession(profile)
                return@launch
            }

            // Incoming event is NOT a forced app.
            val trackedPkg = activeForcedPackage ?: manualRotationPackage
            if (trackedPkg == null && !hasAnyRuntimeOverrideActive) {
                lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
                return@launch
            }

            // Debounce briefly, then verify against WindowManager/ActivityManager's REAL foreground app
            // so transient Xiaomi overlays/popups/webviews never falsely unlock rotation.
            delay(settings.restoreDelayMs.coerceIn(180L, 350L))
            val realTopPkg = shizukuEngine.getTopResumedPackage()
            if (trackedPkg != null && realTopPkg == trackedPkg) {
                Log.d(TAG, "Ignored transient window event from $packageName; $trackedPkg is still focused")
                return@launch
            }

            // If user switched directly to another forced app, activate that one smoothly
            if (realTopPkg != null && settings.masterEnabled) {
                val realProfile = repository.getProfile(realTopPkg)
                if (realProfile != null && realProfile.enabled) {
                    manualRotationPackage = null
                    activeForcedPackage = realTopPkg
                    applyRuntimeSession(realProfile)
                    return@launch
                }
            }

            // User genuinely exited -> restore normal tablet rotation cleanly!
            activeForcedPackage = null
            manualRotationPackage = null
            restoreNormalState(forceUnlock = true)
            delay(150L)
            lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        }
    }

    /**
     * Persists or reverts native HyperOS / Android 17 fullscreen rules ONCE when a profile
     * is toggled or edited inside FullStage (while the target app is in the background),
     * then cleanly stops the background process so its very next launch opens smoothly without closing.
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
     * Applies persistent HyperOS rules + foreground rotation lock, cleanly stops any old instance,
     * and launches the app directly into full-screen landscape.
     */
    fun prepareAndRelaunch(profile: AppProfile, onStandardLaunch: () -> Unit) {
        lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        pendingLaunchPackage = profile.packageName
        launchGraceUntilMs = SystemClock.elapsedRealtime() + 3000L
        activeForcedPackage = profile.packageName
        manualRotationPackage = null

        scope.launch {
            val shizukuReady = shizukuEngine.isReady()
            val useShizuku = shizukuReady && profile.forceMode != ForceMode.OVERLAY_ONLY
            val appLabel = resolveAppLabel(profile.packageName)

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
                appliedHyperOsThisBoot.add(profile.packageName)

                hasAnyRuntimeOverrideActive = true

                if (profile.lockLandscapeWhileOpen && profile.strategy != FullscreenStrategy.FREEFORM_FULLSCREEN) {
                    applyShizukuRotationForProfile(profile)
                }

                var appliedDpi: Int? = null
                var baseDpi: Int? = shizukuEngine.getCachedBaseDpi()
                if (profile.dpiScalePercent != 100) {
                    val (t, b) = shizukuEngine.applyDpiScale(profile.dpiScalePercent)
                    appliedDpi = t
                    baseDpi = b
                }

                if (profile.showFloatingToggle && repository.settings.value.floatingBubbleEnabled) {
                    floatingOverlay.showOrUpdate(
                        isPaused = false,
                        dpiScalePercent = profile.dpiScalePercent,
                        shizukuReady = true
                    )
                } else {
                    floatingOverlay.hide()
                }

                // Populate active session state so Floating Pill A-/A+ and Pause work immediately
                _session.value = ActiveSessionState(
                    activePackage = profile.packageName,
                    activeAppName = appLabel,
                    isPausedForCurrentApp = false,
                    usingShizuku = true,
                    usingOverlay = false,
                    appliedDpi = appliedDpi,
                    baseDpi = baseDpi,
                    currentDpiScalePercent = profile.dpiScalePercent
                )

                FullStageKeepAliveService.refreshNotification(context)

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
                _session.value = ActiveSessionState(
                    activePackage = profile.packageName,
                    activeAppName = appLabel,
                    isPausedForCurrentApp = false,
                    usingShizuku = false,
                    usingOverlay = true,
                    currentDpiScalePercent = profile.dpiScalePercent
                )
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
            val currentTop = shizukuEngine.getTopResumedPackage()
            val profiles = repository.profiles.value.values.filter {
                it.forceMode != ForceMode.OVERLAY_ONLY
            }
            for (profile in profiles) {
                if (profile.packageName == currentTop) continue
                val useHyperOs = profile.strategy != FullscreenStrategy.NATIVE_COMPAT
                val shouldEnable = masterOn && profile.enabled
                shizukuEngine.applyPersistentFullscreenOverrides(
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
            }
            FullStageKeepAliveService.refreshNotification(context)
        }
    }

    fun setMasterEnabled(enabled: Boolean, onComplete: (() -> Unit)? = null) {
        scope.launch {
            repository.updateSettings { it.copy(masterEnabled = enabled) }

            if (shizukuEngine.isReady()) {
                val currentTop = shizukuEngine.getTopResumedPackage()
                val enabledProfiles = repository.profiles.value.values.filter {
                    it.enabled && it.forceMode != ForceMode.OVERLAY_ONLY
                }
                for (profile in enabledProfiles) {
                    val useHyperOs = profile.strategy != FullscreenStrategy.NATIVE_COMPAT
                    // Avoid force-killing an app currently on screen if enabling
                    if (enabled && profile.packageName == currentTop &&
                        profile.packageName in appliedHyperOsThisBoot
                    ) {
                        continue
                    }
                    shizukuEngine.applyPersistentFullscreenOverrides(
                        packageName = profile.packageName,
                        enabled = enabled,
                        useHyperOsNative = useHyperOs,
                        forceResizable = profile.forceResizable
                    )
                    if (enabled) {
                        appliedHyperOsThisBoot.add(profile.packageName)
                    } else {
                        appliedHyperOsThisBoot.remove(profile.packageName)
                    }
                }
            }

            if (!enabled) {
                FullStageKeepAliveService.stop(context)
                activeForcedPackage = null
                manualRotationPackage = null
                appliedHyperOsThisBoot.clear()
                restoreNormalState(forceUnlock = true)
            } else {
                if (repository.settings.value.persistentNotificationEnabled) {
                    FullStageKeepAliveService.start(context)
                    FullStageKeepAliveService.refreshNotification(context)
                } else {
                    FullStageKeepAliveService.stop(context)
                }
                val activePkg = activeForcedPackage ?: shizukuEngine.getTopResumedPackage()
                if (activePkg != null) {
                    val profile = repository.getProfile(activePkg)
                    if (profile != null && profile.enabled) {
                        activeForcedPackage = activePkg
                        applyRuntimeSession(profile)
                    }
                }
            }

            if (onComplete != null) {
                mainHandler.post(onComplete)
            }
        }
    }

    fun toggleMasterEnabled(onComplete: (() -> Unit)? = null) {
        setMasterEnabled(!repository.settings.value.masterEnabled, onComplete)
    }

    /**
     * Universal 1-tap rotation flip (works in BOTH forced apps AND any regular app on the tablet!).
     * Auto-unlocks cleanly when you leave that app.
     */
    fun rotateActiveAppManually(onComplete: (() -> Unit)? = null) {
        scope.launch {
            if (!shizukuEngine.isReady()) {
                if (onComplete != null) mainHandler.post(onComplete)
                return@launch
            }
            // Pause sensor auto-flip for this manual choice so it doesn't fight the user's tap
            sensorRotationTracker.stop()
            val topPkg = activeForcedPackage ?: shizukuEngine.getTopResumedPackage()
            val newRot = shizukuEngine.toggleLandscapePortrait()
            if (newRot != null) {
                hasAnyRuntimeOverrideActive = true
                if (activeForcedPackage == null && topPkg != null && topPkg != context.packageName) {
                    manualRotationPackage = topPkg
                }
            }
            if (onComplete != null) {
                mainHandler.post(onComplete)
            }
        }
    }

    private suspend fun applyShizukuRotationForProfile(profile: AppProfile) {
        val (landPrimary, landReverse) = shizukuEngine.getLandscapeRotations()
        val (portPrimary, portReverse) = shizukuEngine.getPortraitRotations()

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
        val pkg = _session.value.activePackage ?: activeForcedPackage ?: return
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
     * IMPORTANT: Never runs `cmd miui_embedding_window enable` or `am compat` here while
     * the app is actively launching (those are applied in background on save/boot) —
     * this prevents HyperOS/Android from closing apps like Snaptube on their first launch!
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
        activeForcedPackage = null
        manualRotationPackage = null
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
