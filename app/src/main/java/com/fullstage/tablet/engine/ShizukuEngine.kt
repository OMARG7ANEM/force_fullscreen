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

    private var originalIgnoreOrientationRequest: Boolean? = null
    private var hasChangedIgnoreOrientationRequest: Boolean = false
    private var hasLockedFixedRotation: Boolean = false
    private var hasModifiedLetterboxStyle: Boolean = false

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
     * Persists native Android 13–17 & Xiaomi HyperOS overrides ONCE when saved/toggled.
     */
    suspend fun applyPersistentFullscreenOverrides(
        packageName: String,
        mode: AspectRatioMode,
        forceResizable: Boolean
    ): String = withContext(Dispatchers.IO) {
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext "Invalid package"
        if (shellService == null) return@withContext "Shizuku not connected"

        val batchCmd = if (mode == AspectRatioMode.UNSET) {
            listOf(
                "am compat reset UNIVERSAL_RESIZABLE_BY_DEFAULT $packageName",
                "am compat reset FORCE_RESIZE_APP $packageName",
                "am compat reset OVERRIDE_ANY_ORIENTATION $packageName",
                "am compat reset OVERRIDE_ANY_ORIENTATION_TO_USER $packageName",
                "am compat reset OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION $packageName",
                "am compat reset OVERRIDE_MIN_ASPECT_RATIO $packageName",
                "am compat reset OVERRIDE_MIN_ASPECT_RATIO_EXCLUDE_PORTRAIT_APP $packageName",
                "cmd miui_embedding_window clear-fixedOri $packageName 2>/dev/null || true"
            ).joinToString("; ")
        } else {
            val miuiScale = when (mode) {
                AspectRatioMode.FULLSCREEN -> 0
                AspectRatioMode.RATIO_16_9 -> 1
                AspectRatioMode.RATIO_4_3 -> 2
                AspectRatioMode.UNSET -> 0
            }
            buildList {
                add("am compat enable UNIVERSAL_RESIZABLE_BY_DEFAULT $packageName")
                if (forceResizable) {
                    add("settings put global force_resizable_activities 1")
                    add("settings put global enable_freeform_support 1")
                    add("am compat enable FORCE_RESIZE_APP $packageName")
                }
                add("am compat enable OVERRIDE_ANY_ORIENTATION $packageName")
                add("am compat enable OVERRIDE_ANY_ORIENTATION_TO_USER $packageName")
                add("am compat enable OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION $packageName")
                add("am compat disable OVERRIDE_MIN_ASPECT_RATIO $packageName")
                add("am compat enable OVERRIDE_MIN_ASPECT_RATIO_EXCLUDE_PORTRAIT_APP $packageName")
                add("cmd miui_embedding_window disable-system-override $packageName 2>/dev/null || true")
                add("cmd miui_embedding_window disable $packageName 2>/dev/null || true")
                add("cmd miui_embedding_window set-scale $packageName $miuiScale 2>/dev/null || true")
            }.joinToString("; ")
        }

        val res = exec(batchCmd)
        "Persistent batch: ${res.getOrElse { it.message }}"
    }

    /**
     * Strategy 1 (FIXED_ROTATION):
     * Locks display 0 directly in WindowManagerService to the current landscape rotation
     * (zero overlay needed!) AND turns off `ignoreOrientationRequest` so HyperOS/Android
     * stops pillarboxing the app while preventing the app from rotating the display to portrait.
     */
    suspend fun enableFixedLandscapeRotation(): Boolean {
        if (!isReady()) return false
        return mutex.withLock {
            cacheIgnoreOrientationDefault()
            val landscapeRot = detectLandscapeRotationValue()
            val cmd = listOf(
                "wm user-rotation -d 0 lock $landscapeRot",
                "wm fixed-to-user-rotation -d 0 enabled",
                "wm set-ignore-orientation-request -d 0 false"
            ).joinToString("; ")
            val ok = exec(cmd).isSuccess
            hasLockedFixedRotation = true
            hasChangedIgnoreOrientationRequest = true
            ok
        }
    }

    /**
     * Strategy 2 (FREEFORM_FULLSCREEN):
     * Launches [packageName] in Freeform windowing mode (`--windowingMode 5`) and resizes
     * its task directly to exact full landscape screen dimensions `0 0 W H`.
     * Completely bypasses fullscreen fixed-orientation letterboxing on HyperOS & Android 17!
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

        exec(
            "settings put global force_resizable_activities 1; " +
                "settings put global enable_freeform_support 1; " +
                "am force-stop $packageName"
        )
        delay(150L)

        // Launch directly into Freeform windowing mode (5)
        exec("am start --windowingMode 5 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $launchComponent")

        // Wait briefly for the task to appear, then find its taskId and resize to full screen
        repeat(6) {
            delay(180L)
            val taskId = findLatestTaskIdForPackage(packageName)
            if (taskId != null) {
                exec("am task resize $taskId 0 0 $landscapeW $landscapeH")
                return@withContext true
            }
        }
        false
    }

    private suspend fun findLatestTaskIdForPackage(packageName: String): Int? {
        val out = exec("dumpsys activity activities | grep -E 'Task\\{|taskId=' | grep '$packageName' | head -n 5")
            .getOrNull()
            .orEmpty()
        // Matches `#123` or `taskId=123` or `id=123`
        val regex = Regex("(?:taskId=|\\bid=|#)(\\d+)")
        return regex.find(out)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    /**
     * Strategy 3 (LETTERBOX_EXPAND):
     * Widens Android's letterbox aspect ratio configuration via `cmd window set-letterbox-style`.
     */
    suspend fun enableExpandedLetterboxStyle(): Boolean {
        if (!isReady()) return false
        return mutex.withLock {
            val cmd = listOf(
                "cmd window set-letterbox-style --aspectRatio 1.0",
                "cmd window set-letterbox-style --defaultMinAspectRatioForUnresizableApps 1.0",
                "cmd window set-letterbox-style --isUserAppAspectRatioFullscreenEnabled true",
                "cmd window set-letterbox-style --isSplitScreenAspectRatioForUnresizableAppsEnabled true"
            ).joinToString("; ")
            val ok = exec(cmd).isSuccess
            hasModifiedLetterboxStyle = true
            ok
        }
    }

    /**
     * Restores all temporary display/window overrides (rotation lock, letterbox, density)
     * back to the tablet's normal state.
     */
    suspend fun restoreAllDisplayOverrides() {
        if (!isReady()) {
            hasLockedFixedRotation = false
            hasChangedIgnoreOrientationRequest = false
            hasModifiedLetterboxStyle = false
            hasAppliedDpiOverride = false
            lastAppliedDpi = null
            return
        }
        mutex.withLock {
            val cmds = mutableListOf<String>()
            if (hasLockedFixedRotation) {
                cmds.add("wm fixed-to-user-rotation -d 0 default")
                cmds.add("wm user-rotation -d 0 free")
                hasLockedFixedRotation = false
            }
            if (hasChangedIgnoreOrientationRequest) {
                val restoreVal = if (originalIgnoreOrientationRequest != false) "true" else "false"
                cmds.add("wm set-ignore-orientation-request -d 0 $restoreVal")
                hasChangedIgnoreOrientationRequest = false
            }
            if (hasModifiedLetterboxStyle) {
                cmds.add("cmd window reset-letterbox-style")
                hasModifiedLetterboxStyle = false
            }
            if (hasAppliedDpiOverride) {
                val dpiCmd = if (originalOverrideDpi != null) {
                    "wm density $originalOverrideDpi"
                } else {
                    "wm density reset"
                }
                cmds.add(dpiCmd)
                hasAppliedDpiOverride = false
                lastAppliedDpi = null
            }
            if (cmds.isNotEmpty()) {
                exec(cmds.joinToString("; "))
            }
        }
    }

    private suspend fun cacheIgnoreOrientationDefault() {
        if (originalIgnoreOrientationRequest != null) return
        val currentOut = exec("wm get-ignore-orientation-request -d 0").getOrNull().orEmpty()
        originalIgnoreOrientationRequest = when {
            currentOut.contains("true", ignoreCase = true) -> true
            currentOut.contains("false", ignoreCase = true) -> false
            else -> true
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
        val actDump = exec("dumpsys activity activities | grep -iE '$packageName|mBounds=|inSizeCompat|requestedOrientation|letterbox' | head -n 20")
            .getOrElse { "err" }
        val (w, h) = getLandscapeScreenSize()

        buildString {
            appendLine("Package: $packageName | Landscape: ${w}x${h} (rot=${detectLandscapeRotationValue()})")
            appendLine("fixed-to-user-rotation: ${fixedRot.ifBlank { "empty" }}")
            appendLine("--- get-letterbox-style ---")
            appendLine(letterbox.take(600).ifBlank { "(empty)" })
            appendLine("--- dump-landscape ---")
            appendLine(dumpLandscape.take(500).ifBlank { "(empty)" })
            appendLine("--- activity bounds/compat ---")
            appendLine(actDump.take(900).ifBlank { "(empty)" })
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

    suspend fun applyDpiScale(scalePercent: Int): Pair<Int?, Int?> {
        if (scalePercent == 100) {
            if (hasAppliedDpiOverride) restoreDensity()
            return null to getCachedBaseDpi()
        }
        if (!isReady()) return null to null
        val base = ensureBaseDensityCached() ?: return null to null

        val clampedPercent = scalePercent.coerceIn(65, 115)
        val rawTarget = (base * clampedPercent / 100.0).roundToInt()
        val targetDpi = ((rawTarget + 2) / 4 * 4).coerceIn(120, 640)

        return mutex.withLock {
            if (lastAppliedDpi == targetDpi && hasAppliedDpiOverride) {
                return@withLock targetDpi to base
            }
            val result = exec("wm density $targetDpi")
            if (result.isSuccess) {
                hasAppliedDpiOverride = true
                lastAppliedDpi = targetDpi
                targetDpi to base
            } else {
                null to base
            }
        }
    }

    suspend fun restoreDensity() {
        if (!hasAppliedDpiOverride) return
        if (!isReady()) {
            hasAppliedDpiOverride = false
            lastAppliedDpi = null
            return
        }
        mutex.withLock {
            if (!hasAppliedDpiOverride) return@withLock
            val cmd = if (originalOverrideDpi != null) {
                "wm density $originalOverrideDpi"
            } else {
                "wm density reset"
            }
            exec(cmd)
            hasAppliedDpiOverride = false
            lastAppliedDpi = null
        }
    }

    fun getCachedBaseDpi(): Int? = originalOverrideDpi ?: basePhysicalDpi
}
