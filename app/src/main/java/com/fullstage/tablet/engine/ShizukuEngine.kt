package com.fullstage.tablet.engine

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.fullstage.tablet.BuildConfig
import com.fullstage.tablet.IShellService
import com.fullstage.tablet.data.AspectRatioMode
import com.fullstage.tablet.data.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Zero-lag privileged (no-root) windowing engine via Shizuku.
 * Supports 4 native strategies on Android 13–17 & Xiaomi HyperOS:
 * 1. FIXED_ROTATION: `wm fixed-to-user-rotation enabled` + `wm user-rotation lock` + `ignoreOrientationRequest false`
 * 2. FREEFORM_FULLSCREEN: launches app in `--windowingMode 5` and resizes task to exact landscape screen bounds
 * 3. LETTERBOX_EXPAND: `cmd window set-letterbox-style` wide aspect override
 * 4. NATIVE_COMPAT: Android 16/17 `UNIVERSAL_RESIZABLE_BY_DEFAULT` + `am compat` + `cmd miui_embedding_window`
 */
class ShizukuEngine(private val context: Context) {

    companion object {
        private const val TAG = "FullStage.Shizuku"
        const val REQUEST_CODE_PERMISSION = 4201
        private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")
        private const val RUNTIME_PREFS_NAME = "fullstage_runtime_state"
        private const val KEY_DPI_OVERRIDE_ACTIVE = "dpi_override_active"
        private const val KEY_ORIGINAL_OVERRIDE_DPI = "original_override_dpi"

        private val TRANSIENT_OVERLAY_PACKAGES = setOf(
            "com.android.systemui",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.miui.securitycenter",
            "com.miui.contentcatcher",
            "com.miui.freeform",
            "com.miui.notification",
            "com.miui.screenshot",
            "com.miui.voiceassist",
            "com.miui.touchassistant",
            "com.miui.dock",
            "com.miui.aod",
            "com.xiaomi.joyose",
            "com.xiaomi.mirror",
            "com.xiaomi.aiasst.vision",
            "android"
        )
    }

    private val runtimePrefs by lazy {
        context.applicationContext.getSharedPreferences(RUNTIME_PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val _status = MutableStateFlow(ShizukuStatus.NOT_INSTALLED_OR_STOPPED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val mutex = Mutex()
    @Volatile
    private var shellService: IShellService? = null

    private var basePhysicalDpi: Int? = null
    private var originalOverrideDpi: Int? = null
    private var hasAppliedDpiOverride: Boolean = false
    private var lastAppliedDpi: Int? = null

    private var hasLockedFixedRotation: Boolean = false
    @Volatile
    private var currentLockedRotation: Int? = null
    private var originalAccelerometerRotation: String? = null
    @Volatile
    private var hasRunStartupCleanup: Boolean = false
    @Volatile
    var isSessionActiveProvider: () -> Boolean = { false }

    @Volatile
    private var lastExecutionLog: String = "(no Save & Test run yet)"

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShellService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shell_service")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service != null && service.pingBinder()) {
                shellService = IShellService.Stub.asInterface(service)
                _status.value = ShizukuStatus.READY
                Log.i(TAG, "Shizuku ShellService connected")
                // Background setup: whitelist FullStage from Doze/HyperOS background killing,
                // and clear any leftover rotation lock or crashed FullStage DPI override
                // ONLY once on initial startup when idle.
                val svc = shellService
                val pkg = context.packageName
                val shouldUnlockLeftover = !hasRunStartupCleanup && !isSessionActiveProvider()
                val hadLeftoverDpi = shouldUnlockLeftover &&
                    runtimePrefs.getBoolean(KEY_DPI_OVERRIDE_ACTIVE, false)
                val savedOrigDpi = runtimePrefs.getInt(KEY_ORIGINAL_OVERRIDE_DPI, -1)
                hasRunStartupCleanup = true
                Thread {
                    runCatching {
                        val unlockPart = if (shouldUnlockLeftover) {
                            "wm fixed-to-user-rotation -d 0 default 2>/dev/null; " +
                                "wm user-rotation -d 0 free 2>/dev/null; "
                        } else {
                            ""
                        }
                        val dpiResetPart = if (hadLeftoverDpi) {
                            if (savedOrigDpi > 0) {
                                "wm density $savedOrigDpi 2>/dev/null; "
                            } else {
                                "wm density reset 2>/dev/null; "
                            }
                        } else {
                            ""
                        }
                        if (hadLeftoverDpi) {
                            runtimePrefs.edit()
                                .putBoolean(KEY_DPI_OVERRIDE_ACTIVE, false)
                                .apply()
                            basePhysicalDpi = null
                            originalOverrideDpi = null
                            hasAppliedDpiOverride = false
                            lastAppliedDpi = null
                        }
                        svc?.exec(
                            unlockPart +
                                dpiResetPart +
                                "dumpsys deviceidle whitelist +$pkg 2>/dev/null; " +
                                "am set-standby-bucket $pkg active 2>/dev/null; " +
                                "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null; " +
                                "cmd appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null"
                        )
                    }
                }.start()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            refreshStatus()
            Log.w(TAG, "Shizuku ShellService disconnected")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        _status.value = ShizukuStatus.NOT_INSTALLED_OR_STOPPED
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE_PERMISSION) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    bindShellService()
                } else {
                    _status.value = ShizukuStatus.PERMISSION_REQUIRED
                }
            }
        }

    fun init() {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        refreshStatus()
    }

    fun release() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
            if (shellService != null) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        }
        shellService = null
    }

    fun isReady(): Boolean = _status.value == ShizukuStatus.READY && shellService != null

    fun refreshStatus() {
        val pingOk = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!pingOk) {
            shellService = null
            _status.value = ShizukuStatus.NOT_INSTALLED_OR_STOPPED
            return
        }

        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (!granted) {
            _status.value = ShizukuStatus.PERMISSION_REQUIRED
            return
        }

        if (shellService != null) {
            _status.value = ShizukuStatus.READY
        } else {
            bindShellService()
        }
    }

    fun requestPermission() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            _status.value = ShizukuStatus.NOT_INSTALLED_OR_STOPPED
            return
        }
        if (Shizuku.isPreV11()) return
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            bindShellService()
        } else {
            Shizuku.requestPermission(REQUEST_CODE_PERMISSION)
        }
    }

    private fun bindShellService() {
        _status.value = ShizukuStatus.CONNECTING
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure { err ->
            Log.e(TAG, "Failed to bind Shizuku UserService", err)
            _status.value = ShizukuStatus.NOT_INSTALLED_OR_STOPPED
        }
    }

    private suspend fun exec(command: String): Result<String> = withContext(Dispatchers.IO) {
        val svc = shellService ?: return@withContext Result.failure(
            IllegalStateException("Shizuku service is not connected")
        )
        runCatching {
            val raw = svc.exec(command) ?: "ERR:-3:Null response"
            if (raw.startsWith("OK:")) {
                raw.removePrefix("OK:")
            } else {
                throw RuntimeException(raw)
            }
        }
    }

    /**
     * Applies or removes persistent native fullscreen rules for [packageName].
     *
     * On Xiaomi HyperOS tablets (HYPEROS_NATIVE):
     *   - Enable: `cmd miui_embedding_window enable <pkg>` + `set-fixedOri <pkg> disable::true`
     *             + Android 16/17 `am compat enable UNIVERSAL_RESIZABLE_BY_DEFAULT <pkg>`
     *   - Disable: `cmd miui_embedding_window disable <pkg>` + `clear-fixedOri <pkg>`
     *             + `am compat reset ...`
     *
     * Runs ONCE when toggled/saved — ZERO runtime overlays and full 120Hz/144Hz smoothness!
     */
    suspend fun applyPersistentFullscreenOverrides(
        packageName: String,
        enabled: Boolean,
        useHyperOsNative: Boolean,
        forceResizable: Boolean
    ): String = withContext(Dispatchers.IO) {
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext "Invalid package"
        if (shellService == null) return@withContext "Shizuku not connected"

        val batchCmd = if (!enabled) {
            listOf(
                "cmd miui_embedding_window disable $packageName 2>/dev/null || true",
                "cmd miui_embedding_window clear-fixedOri $packageName 2>/dev/null || true",
                "am compat reset UNIVERSAL_RESIZABLE_BY_DEFAULT $packageName 2>/dev/null || true",
                "am compat reset FORCE_RESIZE_APP $packageName 2>/dev/null || true",
                "am compat reset OVERRIDE_ANY_ORIENTATION $packageName 2>/dev/null || true",
                "am compat reset OVERRIDE_ANY_ORIENTATION_TO_USER $packageName 2>/dev/null || true",
                "am compat reset OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION $packageName 2>/dev/null || true",
                "am compat reset OVERRIDE_SANDBOX_VIEW_BOUNDS_APIS $packageName 2>/dev/null || true",
                "am compat reset OVERRIDE_MIN_ASPECT_RATIO $packageName 2>/dev/null || true",
                "am compat reset OVERRIDE_MIN_ASPECT_RATIO_EXCLUDE_PORTRAIT_APP $packageName 2>/dev/null || true"
            ).joinToString("; ")
        } else {
            buildList {
                add("am compat enable UNIVERSAL_RESIZABLE_BY_DEFAULT $packageName 2>/dev/null || true")
                if (forceResizable) {
                    add("settings put global force_resizable_activities 1")
                    add("am compat enable FORCE_RESIZE_APP $packageName 2>/dev/null || true")
                }
                add("am compat enable OVERRIDE_ANY_ORIENTATION_TO_USER $packageName 2>/dev/null || true")
                add("am compat enable OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION $packageName 2>/dev/null || true")
                if (useHyperOsNative) {
                    // Verified Xiaomi HyperOS native fullscreen (runs last so nothing overrides it)
                    add("cmd miui_embedding_window enable $packageName")
                    add("cmd miui_embedding_window set-fixedOri $packageName disable::true")
                }
            }.joinToString("; ")
        }

        val res = exec("{ $batchCmd ; } 2>&1")
        val state = exec("cmd miui_embedding_window list $packageName 2>&1").getOrElse { "" }
        val summary = buildString {
            appendLine("[${if (enabled) "ENABLE" else "DISABLE"} $packageName]")
            appendLine("result: ${res.getOrElse { it.message ?: "err" }.ifBlank { "OK" }}")
            if (state.isNotBlank()) appendLine("miui state: $state")
        }.trim()
        lastExecutionLog = summary
        summary
    }

    /**
     * Locks display 0 to landscape via WindowManagerService (zero overlay, 120Hz smooth)
     * while a forced portrait-only app is in the foreground.
     * Paired with `cmd miui_embedding_window enable` + `set-fixedOri disable::true` so
     * Xiaomi HyperOS renders the app full-screen horizontally without blurred sidebars.
     * Always paired with [restoreAllDisplayOverrides] on exit so the tablet never stays locked.
     */
    suspend fun enableFixedLandscapeRotation(targetRotation: Int? = null): Int? {
        if (!isReady()) return null
        return mutex.withLock {
            if (originalAccelerometerRotation == null) {
                val cur = runCatching {
                    android.provider.Settings.System.getInt(
                        context.contentResolver,
                        android.provider.Settings.System.ACCELEROMETER_ROTATION,
                        1
                    ).toString()
                }.getOrDefault("1")
                originalAccelerometerRotation = if (cur == "0" || cur == "1") cur else "1"
            }
            val rot = targetRotation ?: detectLandscapeRotationValue()
            if (hasLockedFixedRotation && currentLockedRotation == rot) {
                return@withLock rot
            }

            // Fast path (~1ms): direct IWindowManager binder call inside ShellService
            val fastRes = withContext(Dispatchers.IO) {
                runCatching { shellService?.lockRotationFast(rot) }.getOrNull()
            }
            val succeeded = if (fastRes != null && fastRes.startsWith("OK:")) {
                true
            } else {
                // Safe fallback: shell `wm` commands
                val cmd = "wm user-rotation -d 0 lock $rot; wm fixed-to-user-rotation -d 0 enabled"
                exec("$cmd 2>&1").isSuccess
            }

            hasLockedFixedRotation = true
            currentLockedRotation = rot
            lastExecutionLog = buildString {
                appendLine(lastExecutionLog)
                appendLine("[Lock Rotation rot=$rot] ${fastRes ?: "shell-fallback"}")
            }.trim()
            if (succeeded) rot else null
        }
    }

    /**
     * Toggles the active forced app cleanly between Landscape and Portrait (for the 1-tap Rotate button).
     */
    suspend fun toggleLandscapePortrait(): Int? {
        val current = currentLockedRotation ?: getCurrentDisplayRotation()
        val (landPrimary, landReverse) = getLandscapeRotations()
        val (portPrimary, _) = getPortraitRotations()
        val next = if (current == landPrimary || current == landReverse) {
            portPrimary
        } else {
            landPrimary
        }
        return enableFixedLandscapeRotation(next)
    }

    fun getCurrentLockedRotation(): Int? = currentLockedRotation

    fun getLandscapeRotations(): Pair<Int, Int> {
        return if (isNaturalOrientationPortrait()) {
            Surface.ROTATION_90 to Surface.ROTATION_270
        } else {
            Surface.ROTATION_0 to Surface.ROTATION_180
        }
    }

    fun getPortraitRotations(): Pair<Int, Int> {
        return if (isNaturalOrientationPortrait()) {
            Surface.ROTATION_0 to Surface.ROTATION_180
        } else {
            Surface.ROTATION_90 to Surface.ROTATION_270
        }
    }

    fun getCurrentDisplayRotation(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        return wm.defaultDisplay?.rotation ?: Surface.ROTATION_0
    }

    /**
     * Queries Android's ActivityManager for the REAL top resumed foreground app package.
     * Prevents transient Xiaomi overlays, toasts, gesture bars, or in-app webviews from
     * tricking FullStage into thinking the user exited a forced app.
     */
    suspend fun getTopResumedPackage(): String? = withContext(Dispatchers.IO) {
        if (!isReady()) return@withContext null
        // Fast path (~3ms): inspect WindowManager's mCurrentFocus (1 line instead of full activity dump)
        val focusOut = exec("dumpsys window displays | grep -m 1 'mCurrentFocus='").getOrNull().orEmpty()
        val pkgRegex = Regex("u\\d+\\s+([a-zA-Z0-9._]+)/")
        val focusPkg = pkgRegex.find(focusOut)?.groupValues?.getOrNull(1)
        if (focusPkg != null && focusPkg !in TRANSIENT_OVERLAY_PACKAGES) {
            return@withContext focusPkg
        }

        // Fallback: ActivityManager topResumedActivity (ignores SystemUI/Quick Ball/floating overlays)
        val actOut = exec(
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n 4"
        ).getOrNull().orEmpty()
        pkgRegex.find(actOut)?.groupValues?.getOrNull(1)
    }

    /**
     * Brings the tablet's Home Launcher back to front (used only as a safety guard if HyperOS's
     * launcher recreation after `wm density reset` momentarily exposes an exited app).
     */
    suspend fun goHome(): Boolean = withContext(Dispatchers.IO) {
        if (!isReady()) return@withContext false
        exec("am start -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null").isSuccess
    }

    private fun isNaturalOrientationPortrait(): Boolean {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        val rot = getCurrentDisplayRotation()
        val isLandNow = bounds.width() >= bounds.height()
        // If rotation 90 or 270 is landscape, then natural rotation 0 is portrait.
        return if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            isLandNow
        } else {
            !isLandNow
        }
    }

    /**
     * Synchronous rotation + DPI restoration for process teardown / service destroy hooks
     * so neither rotation nor custom DPI is EVER left stuck if the OS stops the service.
     */
    fun forceUnlockRotationBlocking() {
        val svc = shellService
        val restoreAccel = originalAccelerometerRotation ?: "1"
        val hadDpi = hasAppliedDpiOverride || runtimePrefs.getBoolean(KEY_DPI_OVERRIDE_ACTIVE, false)
        val restoreOrigDpi = originalOverrideDpi ?: runtimePrefs.getInt(KEY_ORIGINAL_OVERRIDE_DPI, -1).takeIf { it > 0 }
        hasLockedFixedRotation = false
        currentLockedRotation = null
        hasAppliedDpiOverride = false
        lastAppliedDpi = null
        if (svc == null) return

        val fast = runCatching { svc.unlockRotationFast() }.getOrNull()
        if (fast == null || !fast.startsWith("OK:")) {
            runCatching {
                svc.exec(
                    "wm fixed-to-user-rotation -d 0 default; " +
                        "wm user-rotation -d 0 free; " +
                        "settings put system accelerometer_rotation $restoreAccel"
                )
            }
        } else if (restoreAccel == "0") {
            runCatching { svc.exec("settings put system accelerometer_rotation 0") }
        }

        if (hadDpi) {
            val fastDpi = runCatching {
                if (restoreOrigDpi != null) {
                    svc.setDensityFast(restoreOrigDpi)
                } else {
                    svc.clearDensityFast()
                }
            }.getOrNull()
            if (fastDpi == null || !fastDpi.startsWith("OK:")) {
                val cmd = if (restoreOrigDpi != null) "wm density $restoreOrigDpi" else "wm density reset"
                runCatching { svc.exec(cmd) }
            }
            runtimePrefs.edit().putBoolean(KEY_DPI_OVERRIDE_ACTIVE, false).apply()
        }
    }

    /**
     * Manual 1-tap emergency reset: unconditionally clears display density override and unlocks rotation.
     */
    suspend fun emergencyResetDisplay(): Boolean {
        if (!isReady()) return false
        return mutex.withLock {
            val restoreAccel = originalAccelerometerRotation ?: "1"
            val fastRot = withContext(Dispatchers.IO) {
                runCatching { shellService?.unlockRotationFast() }.getOrNull()
            }
            if (fastRot == null || !fastRot.startsWith("OK:")) {
                exec(
                    "wm fixed-to-user-rotation -d 0 default; " +
                        "wm user-rotation -d 0 free; " +
                        "settings put system accelerometer_rotation $restoreAccel"
                )
            }
            val fastDpi = withContext(Dispatchers.IO) {
                runCatching { shellService?.clearDensityFast() }.getOrNull()
            }
            if (fastDpi == null || !fastDpi.startsWith("OK:")) {
                exec("wm density reset")
            }
            hasLockedFixedRotation = false
            currentLockedRotation = null
            hasAppliedDpiOverride = false
            lastAppliedDpi = null
            basePhysicalDpi = null
            originalOverrideDpi = null
            runtimePrefs.edit()
                .putBoolean(KEY_DPI_OVERRIDE_ACTIVE, false)
                .putInt(KEY_ORIGINAL_OVERRIDE_DPI, -1)
                .apply()
            true
        }
    }

    /**
     * Immediately unlocks display rotation (~1ms via direct IWindowManager binder, with shell fallback).
     */
    suspend fun forceUnlockRotation() {
        if (!isReady()) {
            hasLockedFixedRotation = false
            currentLockedRotation = null
            return
        }
        mutex.withLock {
            val restoreAccel = originalAccelerometerRotation ?: "1"
            val fast = withContext(Dispatchers.IO) {
                runCatching { shellService?.unlockRotationFast() }.getOrNull()
            }
            if (fast == null || !fast.startsWith("OK:")) {
                exec(
                    "wm fixed-to-user-rotation -d 0 default; " +
                        "wm user-rotation -d 0 free; " +
                        "settings put system accelerometer_rotation $restoreAccel"
                )
            } else if (restoreAccel == "0") {
                exec("settings put system accelerometer_rotation 0")
            }
            hasLockedFixedRotation = false
            currentLockedRotation = null
        }
    }

    /**
     * Strategy 2 (FREEFORM_FULLSCREEN):
     * Launches [packageName] in Freeform windowing mode (`--windowingMode 5`) and resizes
     * its task directly to exact full landscape screen dimensions `0 0 W H`.
     */
    suspend fun launchInMaximizedFreeform(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext false
        if (!isReady()) return@withContext false

        val launchComponent = context.packageManager
            .getLaunchIntentForPackage(packageName)
            ?.component
            ?.flattenToShortString()
            ?: return@withContext false

        val (landscapeW, landscapeH) = getLandscapeScreenSize()
        val log = StringBuilder("[Freeform Maximize ${landscapeW}x${landscapeH}]\n")

        exec("settings put global force_resizable_activities 1; settings put global enable_freeform_support 1")

        val startRes = exec(
            "am start -S --windowingMode 5 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $launchComponent 2>&1"
        )
        log.appendLine("am start: ${startRes.getOrElse { it.message ?: "err" }}")

        var resized = false
        var foundTaskId: Int? = null
        for (attempt in 1..8) {
            delay(220L)
            val taskId = findLatestTaskIdForPackage(packageName)
            if (taskId != null) {
                foundTaskId = taskId
                val r1 = exec("am task resize $taskId 0 0 $landscapeW $landscapeH 2>&1")
                log.appendLine("taskId=$taskId resize1: ${r1.getOrElse { it.message ?: "err" }.ifBlank { "OK" }}")
                // Second resize after splash/activity transition settles
                delay(450L)
                val r2 = exec("am task resize $taskId 0 0 $landscapeW $landscapeH 2>&1")
                log.appendLine("taskId=$taskId resize2: ${r2.getOrElse { it.message ?: "err" }.ifBlank { "OK" }}")
                resized = true
                break
            }
        }
        if (foundTaskId == null) {
            val sampleTasks = exec("am stack list 2>&1 | grep -i '$packageName' | head -n 5")
                .getOrElse { it.message ?: "err" }
            log.appendLine("taskId NOT FOUND. am stack list match: $sampleTasks")
        }
        lastExecutionLog = log.toString().trim()
        resized
    }

    private suspend fun findLatestTaskIdForPackage(packageName: String): Int? {
        // Method 1: `am stack list` (cleanest single-line taskId=... output across Android 12–17)
        val stackOut = exec("am stack list 2>&1 | grep '$packageName' | head -n 5")
            .getOrNull()
            .orEmpty()
        val idRegex = Regex("(?:taskId=|\\bid=|#)(\\d+)")
        idRegex.find(stackOut)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }

        // Method 2: `dumpsys activity tasks` (Task{hash #123 ... A=uid:packageName})
        val tasksOut = exec("dumpsys activity tasks 2>&1 | grep -E 'Task\\{.*$packageName' | head -n 5")
            .getOrNull()
            .orEmpty()
        idRegex.find(tasksOut)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }

        return null
    }

    /**
     * Checks if Xiaomi HyperOS `miui_embedding_window` already has [packageName] enabled (`->true`),
     * so we never unnecessarily re-apply it while the app is open in the foreground.
     */
    suspend fun isHyperOsEmbeddingEnabled(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (!SAFE_PKG_REGEX.matches(packageName) || !isReady()) return@withContext false
        val out = exec("cmd miui_embedding_window list $packageName 2>&1").getOrNull().orEmpty()
        out.contains("$packageName->true")
    }

    /**
     * Restores all temporary display/window overrides (rotation lock, density)
     * back to the tablet's normal state.
     */
    suspend fun restoreAllDisplayOverrides() {
        if (!isReady()) {
            hasLockedFixedRotation = false
            currentLockedRotation = null
            hasAppliedDpiOverride = false
            lastAppliedDpi = null
            return
        }
        mutex.withLock {
            if (hasLockedFixedRotation) {
                val restoreAccel = originalAccelerometerRotation ?: "1"
                val fast = withContext(Dispatchers.IO) {
                    runCatching { shellService?.unlockRotationFast() }.getOrNull()
                }
                if (fast == null || !fast.startsWith("OK:")) {
                    exec(
                        "wm fixed-to-user-rotation -d 0 default; " +
                            "wm user-rotation -d 0 free; " +
                            "settings put system accelerometer_rotation $restoreAccel"
                    )
                } else if (restoreAccel == "0") {
                    exec("settings put system accelerometer_rotation 0")
                }
                hasLockedFixedRotation = false
                currentLockedRotation = null
            }
            if (hasAppliedDpiOverride) {
                val origDpi = originalOverrideDpi
                val fastDpi = withContext(Dispatchers.IO) {
                    runCatching {
                        if (origDpi != null) {
                            shellService?.setDensityFast(origDpi)
                        } else {
                            shellService?.clearDensityFast()
                        }
                    }.getOrNull()
                }
                if (fastDpi == null || !fastDpi.startsWith("OK:")) {
                    val dpiCmd = if (origDpi != null) {
                        "wm density $origDpi"
                    } else {
                        "wm density reset"
                    }
                    exec(dpiCmd)
                }
                hasAppliedDpiOverride = false
                lastAppliedDpi = null
                runtimePrefs.edit().putBoolean(KEY_DPI_OVERRIDE_ACTIVE, false).apply()
            }
        }
    }

    /**
     * Determines which rotation constant (0..3) corresponds to landscape on this tablet.
     * Landscape-natural tablets (like Xiaomi Pad) use 0 (or 2); portrait-natural use 1 (or 3).
     */
    private fun detectLandscapeRotationValue(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        val isCurrentlyLandscape = bounds.width() >= bounds.height()
        @Suppress("DEPRECATION")
        val currentRot = wm.defaultDisplay?.rotation ?: Surface.ROTATION_0

        return if (isCurrentlyLandscape) {
            currentRot
        } else {
            // Rotate 90 degrees from portrait into landscape
            when (currentRot) {
                Surface.ROTATION_0, Surface.ROTATION_180 -> Surface.ROTATION_90
                else -> Surface.ROTATION_0
            }
        }
    }

    private fun getLandscapeScreenSize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        return max(bounds.width(), bounds.height()) to min(bounds.width(), bounds.height())
    }

    /**
     * Runs an arbitrary user-entered shell command via Shizuku and returns raw output
     * (including non-zero exit codes) for the in-app console.
     */
    suspend fun runConsoleCommand(command: String): String = withContext(Dispatchers.IO) {
        val svc = shellService ?: return@withContext "Shizuku not connected"
        val raw = runCatching { svc.exec("{ $command ; } 2>&1") }
            .getOrElse { "ERR:-9:${it.message}" } ?: "ERR:-3:null"
        when {
            raw.startsWith("OK:") -> raw.removePrefix("OK:").ifBlank { "(no output)" }
            raw.startsWith("ERR:") -> {
                val body = raw.removePrefix("ERR:")
                "[exit ${body.substringBefore(':')}] " + body.substringAfter(':').ifBlank { "(no output)" }
            }
            else -> raw
        }
    }

    /**
     * Discovers where HyperOS stores its per-app landscape/fullscreen list and whether
     * ignoreOrientationRequest is being force-reverted by the system.
     */
    suspend fun discoverHyperOs(packageName: String): String {
        if (!SAFE_PKG_REGEX.matches(packageName)) return "Invalid package"
        val pattern = "landscape|adapt|fixed|orient|aspect|embed|fullscreen|ratio|magic"
        val checks = listOf(
            "ignoreOri revert test" to
                "wm set-ignore-orientation-request -d 0 false; sleep 1; wm get-ignore-orientation-request -d 0; wm set-ignore-orientation-request -d 0 true",
            "settings secure" to "settings list secure | grep -iE '$pattern' | head -n 25",
            "settings system" to "settings list system | grep -iE '$pattern' | head -n 25",
            "settings global" to "settings list global | grep -iE '$pattern' | head -n 25",
            "dump-selfAdaption" to "cmd miui_embedding_window dump-selfAdaption | head -n 20",
            "dump-landscape" to "cmd miui_embedding_window dump-landscape | head -n 20",
            "sample rule (linkedin)" to "cmd miui_embedding_window list com.linkedin.android",
            "Settings landscape/aspect activities" to
                "dumpsys package com.android.settings | grep -iE 'landscape|aspect|fullscreen|ratio' | head -n 15",
            "freeform flags" to
                "settings get global enable_freeform_support; settings get global force_resizable_activities",
            "app task" to "am stack list | grep -i '$packageName' | head -n 3"
        )
        return buildString {
            appendLine("Package: $packageName")
            for ((label, cmd) in checks) {
                appendLine("=== $label ===")
                appendLine(runConsoleCommand(cmd).take(1200))
            }
        }.trim()
    }

    suspend fun runMiuiEmbeddingCommand(args: String): String = withContext(Dispatchers.IO) {
        if (!isReady()) return@withContext "Shizuku not connected"
        exec("cmd miui_embedding_window $args 2>&1")
            .getOrElse { it.message ?: "error" }
            .ifBlank { "(ok, empty output)" }
    }

    suspend fun runDiagnostics(packageName: String): String = withContext(Dispatchers.IO) {
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext "Invalid package"
        if (shellService == null) return@withContext "Shizuku not connected"

        val fixedRot = exec("wm fixed-to-user-rotation -d 0 2>&1").getOrElse { "err" }
        val letterbox = exec("cmd window get-letterbox-style 2>&1 | head -n 15").getOrElse { "err" }
        val dumpLandscape = exec("cmd miui_embedding_window dump-landscape 2>&1 | head -n 15")
            .getOrElse { "err" }
        val (w, h) = getLandscapeScreenSize()

        buildString {
            appendLine("Package: $packageName | Landscape: ${w}x${h} (rot=${detectLandscapeRotationValue()})")
            appendLine("--- Last Save & Test Log ---")
            appendLine(lastExecutionLog)
            appendLine("--- Current Display State ---")
            appendLine("fixed-to-user-rotation: ${fixedRot.ifBlank { "empty" }}")
            appendLine("--- get-letterbox-style ---")
            appendLine(letterbox.take(400).ifBlank { "(empty)" })
            appendLine("--- dump-landscape ---")
            appendLine(dumpLandscape.take(300).ifBlank { "(empty)" })
        }.trim()
    }

    suspend fun ensureBaseDensityCached(): Int? = mutex.withLock {
        if (basePhysicalDpi != null) {
            return@withLock originalOverrideDpi ?: basePhysicalDpi
        }
        val output = exec("wm density").getOrNull() ?: return@withLock null
        parseDensityOutput(output)
        return@withLock originalOverrideDpi ?: basePhysicalDpi
    }

    private fun parseDensityOutput(output: String) {
        val physRegex = Regex("Physical density:\\s*(\\d+)")
        val overRegex = Regex("Override density:\\s*(\\d+)")
        physRegex.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            basePhysicalDpi = it
        }
        overRegex.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            originalOverrideDpi = it
        }
    }

    suspend fun forceStopApp(packageName: String): Boolean {
        if (!SAFE_PKG_REGEX.matches(packageName)) return false
        if (!isReady()) return false
        return exec("am force-stop $packageName").isSuccess
    }

    fun hasCustomDpiApplied(): Boolean = hasAppliedDpiOverride

    suspend fun applyDpiScale(scalePercent: Int): Pair<Int?, Int?> {
        if (scalePercent == 100) {
            if (hasAppliedDpiOverride) restoreDensity()
            return null to getCachedBaseDpi()
        }
        if (!isReady()) return null to null
        val base = ensureBaseDensityCached() ?: return null to null

        val clampedPercent = scalePercent.coerceIn(65, 115)
        val rawTarget = (base * clampedPercent / 100.0).roundToInt()
        val targetDpi = ((rawTarget + 2) / 4 * 4).coerceIn(180, 640)

        return mutex.withLock {
            if (lastAppliedDpi == targetDpi && hasAppliedDpiOverride) {
                return@withLock targetDpi to base
            }
            // Fast ~1ms direct IWindowManager binder path with safe `wm density` shell fallback
            val fastRes = withContext(Dispatchers.IO) {
                runCatching { shellService?.setDensityFast(targetDpi) }.getOrNull()
            }
            val succeeded = if (fastRes != null && fastRes.startsWith("OK:")) {
                true
            } else {
                exec("wm density $targetDpi").isSuccess
            }
            if (succeeded) {
                hasAppliedDpiOverride = true
                lastAppliedDpi = targetDpi
                runtimePrefs.edit()
                    .putBoolean(KEY_DPI_OVERRIDE_ACTIVE, true)
                    .putInt(KEY_ORIGINAL_OVERRIDE_DPI, originalOverrideDpi ?: -1)
                    .apply()
                targetDpi to base
            } else {
                null to base
            }
        }
    }

    suspend fun restoreDensity(): Boolean {
        if (!hasAppliedDpiOverride) return false
        if (!isReady()) {
            hasAppliedDpiOverride = false
            lastAppliedDpi = null
            return false
        }
        return mutex.withLock {
            if (!hasAppliedDpiOverride) return@withLock false
            val origDpi = originalOverrideDpi
            val fastRes = withContext(Dispatchers.IO) {
                runCatching {
                    if (origDpi != null) {
                        shellService?.setDensityFast(origDpi)
                    } else {
                        shellService?.clearDensityFast()
                    }
                }.getOrNull()
            }
            if (fastRes == null || !fastRes.startsWith("OK:")) {
                val cmd = if (origDpi != null) {
                    "wm density $origDpi"
                } else {
                    "wm density reset"
                }
                exec(cmd)
            }
            hasAppliedDpiOverride = false
            lastAppliedDpi = null
            runtimePrefs.edit().putBoolean(KEY_DPI_OVERRIDE_ACTIVE, false).apply()
            true
        }
    }

    fun getCachedBaseDpi(): Int? = originalOverrideDpi ?: basePhysicalDpi
}
