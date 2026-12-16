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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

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
    private var pendingDpiApplyJob: Job? = null
    private val isRestoringDpi = AtomicBoolean(false)

    @Volatile
    private var activeForcedPackage: String? = null
    @Volatile
    private var activeDpiPackage: String? = null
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
    @Volatile
    private var densitySettlingUntilMs: Long = 0L
    @Volatile
    private var recentlyExitedDpiPackage: String? = null
    @Volatile
    private var suppressDpiReenterUntilMs: Long = 0L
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
    private suspend fun enterHomePreArm(skipDensityRestore: Boolean = false) {
        overlayEngine.clear()
        floatingOverlay.hide()
        if (!skipDensityRestore) {
            shizukuEngine.restoreDensity()
        }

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
        val now = SystemClock.elapsedRealtime()
        if (now < launchGraceUntilMs) {
            Log.d(TAG, "Ignoring FullStage window event during launch grace window")
            return
        }
        pendingTransitionJob?.cancel()
        pendingDpiApplyJob?.cancel()
        val exitedDpi = activeDpiPackage
        if (exitedDpi != null || shizukuEngine.hasCustomDpiApplied()) {
            recentlyExitedDpiPackage = exitedDpi ?: activeForcedPackage
            suppressDpiReenterUntilMs = now + 2600L
            densitySettlingUntilMs = now + 1800L
        }
        activeForcedPackage = null
        activeDpiPackage = null
        manualRotationPackage = null
        isPreArmedOnHome = false
        pendingLaunchPackage = null
        lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        restoreNormalState(forceUnlock = true)
    }

    fun onScreenOff() {
        pendingTransitionJob?.cancel()
        pendingDpiApplyJob?.cancel()
        launchGraceUntilMs = 0L
        pendingLaunchPackage = null
        activeForcedPackage = null
        activeDpiPackage = null
        manualRotationPackage = null
        recentlyExitedDpiPackage = null
        suppressDpiReenterUntilMs = 0L
        densitySettlingUntilMs = 0L
        isPreArmedOnHome = false
        restoreNormalState(forceUnlock = true)
    }

    suspend fun emergencyResetDisplay(): Boolean {
        pendingTransitionJob?.cancel()
        pendingDpiApplyJob?.cancel()
        sensorRotationTracker.stop()
        overlayEngine.clear()
        floatingOverlay.hide()
        launchGraceUntilMs = 0L
        pendingLaunchPackage = null
        activeForcedPackage = null
        activeDpiPackage = null
        manualRotationPackage = null
        recentlyExitedDpiPackage = null
        suppressDpiReenterUntilMs = 0L
        densitySettlingUntilMs = 0L
        isPreArmedOnHome = false
        hasAnyRuntimeOverrideActive = false
        val ok = shizukuEngine.emergencyResetDisplay()
        _session.value = ActiveSessionState(baseDpi = shizukuEngine.getCachedBaseDpi())
        return ok
    }

    fun onForegroundPackageChanged(packageName: String) {
        repository.recordRecentPackage(packageName)

        val now = SystemClock.elapsedRealtime()
        if (now < launchGraceUntilMs) {
            if (packageName == pendingLaunchPackage) {
                pendingLaunchPackage = null
                launchGraceUntilMs = 0L
                pendingTransitionJob?.cancel()
                return
            } else {
                return
            }
        }

        // Still inside the active forced or manually-rotated app (e.g., switching tabs) -> keep active
        // and cancel any pending exit check immediately without touching staged DPI work.
        if (hasAnyRuntimeOverrideActive &&
            (packageName == activeForcedPackage || packageName == manualRotationPackage)
        ) {
            pendingTransitionJob?.cancel()
            return
        }

        // Already pre-armed on Home Screen and another Home Screen event fired -> stay pre-armed!
        if (isPreArmedOnHome && packageName in homeLauncherPackages) {
            pendingTransitionJob?.cancel()
            return
        }

        pendingTransitionJob?.cancel()
        pendingTransitionJob = scope.launch {
            val settings = repository.settings.value
            val profile = repository.getProfile(packageName)

            // 0. Anti-reopen guard for a DPI-scaled app we JUST exited:
            //    When `wm density reset` runs on Home, the background app & launcher recreate
            //    their Activities and emit phantom TYPE_WINDOW_STATE_CHANGED events. Wait for
            //    restore + launcher redraw to settle and confirm the app is genuinely focused!
            if (packageName == recentlyExitedDpiPackage &&
                SystemClock.elapsedRealtime() < suppressDpiReenterUntilMs
            ) {
                while (isRestoringDpi.get()) {
                    delay(80L)
                }
                delay(750L)
                val confirmedTop = shizukuEngine.getTopResumedPackage()
                if (confirmedTop != packageName) {
                    Log.d(TAG, "Suppressed phantom DPI re-entry for $packageName (top=$confirmedTop)")
                    return@launch
                }
                recentlyExitedDpiPackage = null
                suppressDpiReenterUntilMs = 0L
            }

            // 1. Entering a forced app!
            if (settings.masterEnabled && profile != null && profile.enabled) {
                while (isRestoringDpi.get()) {
                    delay(60L)
                }
                val cameFromPreArm = isPreArmedOnHome
                isPreArmedOnHome = false
                manualRotationPackage = null
                activeForcedPackage = packageName
                applyRuntimeSession(
                    profile = profile,
                    keepCurrentLockedOrientation = cameFromPreArm,
                    stageDpiApply = true
                )
                return@launch
            }

            // 2. User just left Pre-Armed Home Screen into a NORMAL non-forced app (Chrome, YouTube, etc.)
            //    -> Immediately unlock in ~1ms with ZERO delay so normal apps behave 100% natively!
            if (isPreArmedOnHome && packageName !in homeLauncherPackages) {
                while (isRestoringDpi.get()) {
                    delay(60L)
                }
                isPreArmedOnHome = false
                activeForcedPackage = null
                activeDpiPackage = null
                manualRotationPackage = null
                restoreNormalState(forceUnlock = true)
                return@launch
            }

            // 3. Entering Home Screen while idle (from a normal app or unlock) -> Pre-Arm for 0ms next launch!
            val trackedPkg = activeForcedPackage ?: manualRotationPackage
            if (trackedPkg == null && !hasAnyRuntimeOverrideActive) {
                if (isRestoringDpi.get()) return@launch
                lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
                if (packageName in homeLauncherPackages && shouldPreArmOnHome()) {
                    enterHomePreArm()
                }
                return@launch
            }

            // 4. A forced (or manually-rotated) app IS active: debounce cleanly, then verify against
            //    WindowManager/ActivityManager's REAL foreground app so transient overlays or
            //    DPI recreation ripples never falsely unlock or abort HyperOS swipe-to-Home gestures.
            val hasActiveDpi = activeDpiPackage != null || shizukuEngine.hasCustomDpiApplied()
            val baseDebounceMs = if (hasActiveDpi) {
                // Allow HyperOS swipe-up-to-Home / app-switch gesture animation (~400-500ms)
                // to complete 100% BEFORE restoring display density.
                700L
            } else {
                settings.restoreDelayMs.coerceIn(160L, 300L)
            }
            val settleRemainingMs = (densitySettlingUntilMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            val waitMs = if (settleRemainingMs > 0L) {
                maxOf(baseDebounceMs, settleRemainingMs.coerceAtMost(1200L) + 450L)
            } else {
                baseDebounceMs
            }
            delay(waitMs)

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
                    applyRuntimeSession(realProfile, stageDpiApply = true)
                    return@launch
                }
            }

            // User genuinely exited the forced app!
            val exitedDpiPkg = activeDpiPackage ?: if (shizukuEngine.hasCustomDpiApplied()) trackedPkg else null
            pendingDpiApplyJob?.cancel()
            activeForcedPackage = null
            activeDpiPackage = null
            manualRotationPackage = null

            val landedOnHome = (realTopPkg ?: packageName) in homeLauncherPackages

            if (exitedDpiPkg != null) {
                // Atomic, non-cancellable DPI restore so background recreation events can NEVER
                // interrupt cleanup or cause an infinite re-open loop on HyperOS Home.
                withContext(NonCancellable) {
                    isRestoringDpi.set(true)
                    try {
                        val exitNow = SystemClock.elapsedRealtime()
                        recentlyExitedDpiPackage = exitedDpiPkg
                        suppressDpiReenterUntilMs = exitNow + 2600L
                        densitySettlingUntilMs = exitNow + 1800L

                        sensorRotationTracker.stop()
                        overlayEngine.clear()
                        floatingOverlay.hide()
                        isPreArmedOnHome = false

                        shizukuEngine.forceUnlockRotation()
                        shizukuEngine.restoreDensity()
                        hasAnyRuntimeOverrideActive = false
                        _session.value = ActiveSessionState(baseDpi = shizukuEngine.getCachedBaseDpi())

                        // Give HyperOS Home Launcher time to rebuild cleanly at native DPI
                        delay(500L)

                        val postRestoreTop = shizukuEngine.getTopResumedPackage()
                        if (landedOnHome && postRestoreTop == exitedDpiPkg) {
                            // Safety guard: if launcher reload briefly exposed the exited app back over Home,
                            // bring Home cleanly back to front once so the user stays on Home Screen.
                            Log.w(TAG, "Post-DPI-restore guard: $exitedDpiPkg re-exposed over Home; returning to Home")
                            shizukuEngine.goHome()
                            delay(400L)
                        }

                        val finalTop = shizukuEngine.getTopResumedPackage()
                        if (finalTop != null && finalTop in homeLauncherPackages && shouldPreArmOnHome()) {
                            enterHomePreArm(skipDensityRestore = true)
                        } else {
                            lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
                        }
                    } finally {
                        isRestoringDpi.set(false)
                    }
                }
            } else {
                // Fast 100% DPI exit path (zero density change, zero extra latency!)
                if (landedOnHome && shouldPreArmOnHome()) {
                    enterHomePreArm(skipDensityRestore = true)
                } else {
                    isPreArmedOnHome = false
                    restoreNormalState(forceUnlock = true)
                    delay(120L)
                    lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
                }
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
        pendingTransitionJob?.cancel()
        pendingDpiApplyJob?.cancel()
        recentlyExitedDpiPackage = null
        suppressDpiReenterUntilMs = 0L
        lastNonForcedRotation = shizukuEngine.getCurrentDisplayRotation()
        pendingLaunchPackage = profile.packageName
        launchGraceUntilMs = SystemClock.elapsedRealtime() + 3500L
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
                    activeDpiPackage = profile.packageName
                    densitySettlingUntilMs = SystemClock.elapsedRealtime() + 2600L
                    val (t, b) = shizukuEngine.applyDpiScale(profile.dpiScalePercent)
                    appliedDpi = t
                    baseDpi = b
                } else {
                    activeDpiPackage = null
                    if (shizukuEngine.hasCustomDpiApplied()) {
                        densitySettlingUntilMs = SystemClock.elapsedRealtime() + 1800L
                        shizukuEngine.restoreDensity()
                    }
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
                pendingTransitionJob?.cancel()
                pendingDpiApplyJob?.cancel()
                FullStageKeepAliveService.stop(context)
                activeForcedPackage = null
                activeDpiPackage = null
                manualRotationPackage = null
                recentlyExitedDpiPackage = null
                suppressDpiReenterUntilMs = 0L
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
                applyRuntimeSession(profile, stageDpiApply = false)
            } else {
                pausedPackages.add(pkg)
                pendingDpiApplyJob?.cancel()
                sensorRotationTracker.stop()
                overlayEngine.clear()
                if (activeDpiPackage != null || shizukuEngine.hasCustomDpiApplied()) {
                    densitySettlingUntilMs = SystemClock.elapsedRealtime() + 1800L
                }
                activeDpiPackage = null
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
                applyRuntimeSession(updated, stageDpiApply = false)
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
        keepCurrentLockedOrientation: Boolean = false,
        stageDpiApply: Boolean = false
    ) {
        pendingDpiApplyJob?.cancel()
        val isPaused = pausedPackages.contains(profile.packageName)
        val settings = repository.settings.value
        val shizukuReady = shizukuEngine.isReady()
        val appLabel = resolveAppLabel(profile.packageName)

        if (isPaused) {
            sensorRotationTracker.stop()
            overlayEngine.clear()
            if (activeDpiPackage != null || shizukuEngine.hasCustomDpiApplied()) {
                densitySettlingUntilMs = SystemClock.elapsedRealtime() + 1800L
            }
            activeDpiPackage = null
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
                if (stageDpiApply) {
                    // Stage custom DPI cleanly AFTER Home's launch zoom animation finishes (~380ms)
                    // and confirm the app is truly in the foreground so mid-animation density changes
                    // never trigger glitches or ping-pong loops.
                    val targetPkg = profile.packageName
                    val targetPercent = profile.dpiScalePercent
                    pendingDpiApplyJob = scope.launch {
                        delay(380L)
                        if (activeForcedPackage != targetPkg || pausedPackages.contains(targetPkg)) {
                            return@launch
                        }
                        val realTop = shizukuEngine.getTopResumedPackage()
                        if (realTop != null && realTop != targetPkg) {
                            return@launch
                        }
                        activeDpiPackage = targetPkg
                        densitySettlingUntilMs = SystemClock.elapsedRealtime() + 2000L
                        val (t, b) = shizukuEngine.applyDpiScale(targetPercent)
                        if (activeForcedPackage == targetPkg) {
                            _session.value = _session.value.copy(
                                appliedDpi = t,
                                baseDpi = b ?: _session.value.baseDpi,
                                currentDpiScalePercent = targetPercent
                            )
                        }
                    }
                } else {
                    activeDpiPackage = profile.packageName
                    densitySettlingUntilMs = SystemClock.elapsedRealtime() + 2000L
                    val (target, base) = shizukuEngine.applyDpiScale(profile.dpiScalePercent)
                    appliedDpi = target
                    baseDpi = base
                }
            } else if (activeDpiPackage != null || shizukuEngine.hasCustomDpiApplied()) {
                // Switching from a custom-DPI app directly into a 100% DPI app
                val targetPkg = profile.packageName
                if (stageDpiApply) {
                    pendingDpiApplyJob = scope.launch {
                        delay(380L)
                        if (activeForcedPackage != targetPkg) return@launch
                        activeDpiPackage = null
                        densitySettlingUntilMs = SystemClock.elapsedRealtime() + 1800L
                        shizukuEngine.restoreDensity()
                    }
                } else {
                    activeDpiPackage = null
                    densitySettlingUntilMs = SystemClock.elapsedRealtime() + 1800L
                    shizukuEngine.restoreDensity()
                }
            }
        } else {
            sensorRotationTracker.stop()
            if (activeDpiPackage != null || shizukuEngine.hasCustomDpiApplied()) {
                densitySettlingUntilMs = SystemClock.elapsedRealtime() + 1800L
            }
            activeDpiPackage = null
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
        pendingTransitionJob?.cancel()
        pendingDpiApplyJob?.cancel()
        sensorRotationTracker.stop()
        overlayEngine.clear()
        floatingOverlay.hide()
        shizukuEngine.forceUnlockRotationBlocking()
        activeForcedPackage = null
        activeDpiPackage = null
        manualRotationPackage = null
        isPreArmedOnHome = false
        hasAnyRuntimeOverrideActive = false
    }

    fun restoreNormalState(forceUnlock: Boolean = false) {
        pendingDpiApplyJob?.cancel()
        sensorRotationTracker.stop()
        if (!forceUnlock && !hasAnyRuntimeOverrideActive && !isPreArmedOnHome && !overlayEngine.isActive() && !shizukuEngine.hasCustomDpiApplied()) return
        isPreArmedOnHome = false
        activeDpiPackage = null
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
