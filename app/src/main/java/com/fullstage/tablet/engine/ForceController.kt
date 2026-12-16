package com.fullstage.tablet.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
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
 * Zero-delay, zero-lag orchestrator for Xiaomi HyperOS / Android 13–17 tablets:
 * 1. Persistent native rules (applied in background BEFORE launch):
 *    `cmd miui_embedding_window enable <pkg>` + `set-fixedOri <pkg> disable::true`
 *    + Android 16/17 `UNIVERSAL_RESIZABLE_BY_DEFAULT`
 * 2. Instant Zero-Flash Launch (Pre-Arm on Home Screen):
 *    While on the tablet's Home Screen (screen ON, >=1 forced app enabled), keeps live rotation
 *    pre-armed via ~1ms direct IWindowManager binder calls + 4-way sensor tracking, so tapping
 *    a portrait-locked app like Fiverr opens on Frame #1 ALREADY horizontal (if horizontal) or
 *    vertical (if vertical) with ZERO delay or vertical flash!
 *    Opening any non-forced app (Chrome, YouTube, Games, FullStage) or turning off the screen
 *    immediately unlocks in ~1ms.
 * 3. Live DisplayListener keeps `lastNonForcedRotation` fresh at 0% CPU.
 * 4. Universal `Rotate Now` support on any app (forced or non-forced), auto-unlocking on exit.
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

    private val homeLauncherPackages: Set<String> by lazy { resolveHomeLauncherPackages() }

    private var pendingTransitionJob: Job? = null
    @Volatile
    private var activeForcedPackage: String? = null
    @Volatile
    private var manualRotationPackage: String? = null
    @Volatile
    private var isPreArmedOnHome: Boolean = false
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
            if ((hasAnyRuntimeOverrideActive || isPreArmedOnHome) && shizukuEngine.isReady()) {
                shizukuEngine.enableFixedLandscapeRotation(targetRot)
                if (isPreArmedOnHome) {
                    lastNonForcedRotation = targetRot
                }
            }
        }
    }

    // Zero-CPU DisplayListener: always keeps `lastNonForcedRotation` live whenever display 0 rotates
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            if (activeForcedPackage == null) {
                lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
            }
        }
    }

    init {
        lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        runCatching {
            val dm = context.getSystemService(DisplayManager::class.java)
            dm?.registerDisplayListener(displayListener, mainHandler)
        }

        shizukuEngine.isSessionActiveProvider = {
            activeForcedPackage != null || manualRotationPackage != null || isPreArmedOnHome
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

    private fun resolveHomeLauncherPackages(): Set<String> {
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            @Suppress("DEPRECATION")
            val resolved = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            val pkgs = resolved.mapNotNull { it.activityInfo?.packageName }.toMutableSet()
            pkgs.add("com.miui.home")
            pkgs
        }.getOrDefault(setOf("com.miui.home"))
    }

    private fun shouldPreArmOnHome(): Boolean {
        val s = repository.settings.value
        if (!s.masterEnabled || !s.instantLaunchEnabled) return false
        if (!shizukuEngine.isReady()) return false
        return repository.profiles.value.values.any {
            it.enabled && it.forceMode != ForceMode.OVERLAY_ONLY && it.lockLandscapeWhileOpen
        }
    }

    /**
     * Pre-arms rotation on the Home Screen in the tablet's EXACT current live orientation
     * (horizontal if horizontal, vertical if vertical) with 4-way sensor tracking, so tapping
     * any forced portrait-only app starts on Frame #1 in the right orientation with 0ms flash!
     */
    private suspend fun enterHomePreArm() {
        overlayEngine.clear()
        floatingOverlay.hide()
        shizukuEngine.restoreDensity()

        val curRot = shizukuEngine.getCurrentDisplayRotation()
        lastNonForcedRotation = curRot

        val wasAlreadyLocked = shizukuEngine.getCurrentLockedRotation() != null
        val userAutoRotateOn = if (wasAlreadyLocked) {
            true
        } else {
            runCatching {
                Settings.System.getInt(
                    context.contentResolver,
                    Settings.System.ACCELEROMETER_ROTATION,
                    1
                ) == 1
            }.getOrDefault(true)
        }

        val locked = shizukuEngine.enableFixedLandscapeRotation(curRot)
        isPreArmedOnHome = locked != null
        hasAnyRuntimeOverrideActive = isPreArmedOnHome

        if (isPreArmedOnHome && userAutoRotateOn) {
            val (land1, land2) = shizukuEngine.getLandscapeRotations()
            val (port1, port2) = shizukuEngine.getPortraitRotations()
            sensorRotationTracker.start(setOf(land1, land2, port1, port2), locked ?: curRot)
        } else {
            sensorRotationTracker.stop()
        }

        _session.value = ActiveSessionState(baseDpi = shizukuEngine.getCachedBaseDpi())
    }

    fun onInstantLaunchSettingChanged(enabled: Boolean) {
        if (!enabled && isPreArmedOnHome) {
            isPreArmedOnHome = false
            restoreNormalState(forceUnlock = true)
        }
    }

    fun onReturnedToFullStage() {
        if (SystemClock.elapsedRealtime() < launchGraceUntilMs) {
            Log.d(TAG, "Ignoring FullStage window event during launch grace window")
            return
        }
        activeForcedPackage = null
        manualRotationPackage = null
        isPreArmedOnHome = false
        pendingLaunchPackage = null
        lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        restoreNormalState(forceUnlock = true)
    }

    fun onScreenOff() {
        launchGraceUntilMs = 0L
        pendingLaunchPackage = null
        activeForcedPackage = null
        manualRotationPackage = null
        isPreArmedOnHome = false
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

        // Already pre-armed on Home Screen and another Home Screen event fired -> stay pre-armed!
        if (isPreArmedOnHome && packageName in homeLauncherPackages) {
            return
        }

        pendingTransitionJob?.cancel()
        pendingTransitionJob = scope.launch {
            val settings = repository.settings.value
            val profile = repository.getProfile(packageName)

            // 1. Entering a forced app!
            if (settings.masterEnabled && profile != null && profile.enabled) {
                val cameFromPreArm = isPreArmedOnHome
                isPreArmedOnHome = false
                manualRotationPackage = null
                activeForcedPackage = packageName
                applyRuntimeSession(profile, keepCurrentLockedOrientation = cameFromPreArm)
                return@launch
            }

            // 2. User just left Pre-Armed Home Screen into a NORMAL non-forced app (Chrome, YouTube, etc.)
            //    -> Immediately unlock in ~1ms with ZERO delay so normal apps behave 100% natively!
            if (isPreArmedOnHome && packageName !in homeLauncherPackages) {
                isPreArmedOnHome = false
                activeForcedPackage = null
                manualRotationPackage = null
                restoreNormalState(forceUnlock = true)
                return@launch
            }

            // 3. Entering Home Screen while idle (from a normal app or unlock) -> Pre-Arm for 0ms next launch!
            val trackedPkg = activeForcedPackage ?: manualRotationPackage
            if (trackedPkg == null && !hasAnyRuntimeOverrideActive) {
                lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
                if (packageName in homeLauncherPackages && shouldPreArmOnHome()) {
                    enterHomePreArm()
                }
                return@launch
            }

            // 4. A forced (or manually-rotated) app IS active: debounce briefly, then verify against
            //    WindowManager/ActivityManager's REAL foreground app so transient Xiaomi overlays/popups
            //    never falsely unlock rotation.
            delay(settings.restoreDelayMs.coerceIn(160L, 300L))
            val realTopPkg = shizukuEngine.getTopResumedPackage()
            if (trackedPkg != null && realTopPkg == trackedPkg) {
                Log.d(TAG, "Ignored transient window event from $packageName; $trackedPkg is still focused")
                return@launch
            }

            // Switched directly to ANOTHER forced app
            if (realTopPkg != null && settings.masterEnabled) {
                val realProfile = repository.getProfile(realTopPkg)
                if (realProfile != null && realProfile.enabled) {
                    isPreArmedOnHome = false
                    manualRotationPackage = null
                    activeForcedPackage = realTopPkg
                    applyRuntimeSession(realProfile)
                    return@launch
                }
            }

            // User genuinely exited the forced app!
            activeForcedPackage = null
            manualRotationPackage = null

            // If user exited to Home Screen and Instant Launch is enabled -> smoothly enter Home Pre-Arm
            // (all 4 physical rotations free, zero lock feel, and next forced app opens at 0ms!).
            val landedOnHome = (realTopPkg ?: packageName) in homeLauncherPackages
            if (landedOnHome && shouldPreArmOnHome()) {
                enterHomePreArm()
            } else {
                isPreArmedOnHome = false
                restoreNormalState(forceUnlock = true)
                delay(120L)
                lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
            }
        }
    }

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

    fun prepareAndRelaunch(profile: AppProfile, onStandardLaunch: () -> Unit) {
        lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        pendingLaunchPackage = profile.packageName
        launchGraceUntilMs = SystemClock.elapsedRealtime() + 3000L
        activeForcedPackage = profile.packageName
        manualRotationPackage = null
        isPreArmedOnHome = false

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
                    applyShizukuRotationForProfile(profile, keepCurrentLockedOrientation = false)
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
                        delay(140L)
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
                isPreArmedOnHome = false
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

    fun rotateActiveAppManually(onComplete: (() -> Unit)? = null) {
        scope.launch {
            if (!shizukuEngine.isReady()) {
                if (onComplete != null) mainHandler.post(onComplete)
                return@launch
            }
            sensorRotationTracker.stop()
            isPreArmedOnHome = false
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

    private suspend fun applyShizukuRotationForProfile(
        profile: AppProfile,
        keepCurrentLockedOrientation: Boolean
    ) {
        val (landPrimary, landReverse) = shizukuEngine.getLandscapeRotations()
        val (portPrimary, portReverse) = shizukuEngine.getPortraitRotations()

        val preferredRot = if (keepCurrentLockedOrientation) {
            shizukuEngine.getCurrentLockedRotation() ?: lastNonForcedRotation ?: shizukuEngine.getCurrentDisplayRotation()
        } else {
            lastNonForcedRotation ?: shizukuEngine.getCurrentDisplayRotation()
        }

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
        val trackerSeed = if (profile.orientationMode == OrientationMode.FULL_SENSOR && !keepCurrentLockedOrientation) {
            null
        } else {
            locked ?: initialRot
        }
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

    private suspend fun applyRuntimeSession(
        profile: AppProfile,
        keepCurrentLockedOrientation: Boolean = false
    ) {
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

        hasAnyRuntimeOverrideActive = needsOverlay || needsLandscapeLock || needsDpiChange || showPill

        var appliedDpi: Int? = null
        var baseDpi: Int? = shizukuEngine.getCachedBaseDpi()

        if (useShizuku) {
            if (needsLandscapeLock) {
                applyShizukuRotationForProfile(profile, keepCurrentLockedOrientation)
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
        isPreArmedOnHome = false
        hasAnyRuntimeOverrideActive = false
    }

    fun restoreNormalState(forceUnlock: Boolean = false) {
        sensorRotationTracker.stop()
        if (!forceUnlock && !hasAnyRuntimeOverrideActive && !isPreArmedOnHome && !overlayEngine.isActive()) return
        isPreArmedOnHome = false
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
