package com.fullstage.tablet.engine

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import com.fullstage.tablet.BuildConfig
import com.fullstage.tablet.IShellService
import com.fullstage.tablet.data.AspectRatioMode
import com.fullstage.tablet.data.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import kotlin.math.roundToInt

/**
 * Zero-lag privileged (no-root) windowing engine via Shizuku:
 * 1. Direct Android 14+ IPackageManager.setUserMinAspectRatio() (native WMS fullscreen, 0 overlays)
 * 2. Batched Android 13–16 `am compat` per-app overrides (applied ONCE on save, never polled)
 * 3. Optional per-app DPI scaling (`wm density`) — untouched when 100% for zero frame drops
 * 4. Optional tablet letterbox toggle (`wm set-ignore-orientation-request`) for stubborn HyperOS apps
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
     * Persists ALL native fullscreen overrides for [packageName] in one shot:
     * 1. Direct IPackageManager.setUserMinAspectRatio(pkg, userId, aspectRatio)
     * 2. Single batched `am compat` command for:
     *    - FORCE_RESIZE_APP
     *    - OVERRIDE_ANY_ORIENTATION
     *    - OVERRIDE_ANY_ORIENTATION_TO_USER (key for large-screen landscape fullscreen!)
     *    - OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION (blocks programmatic portrait locks!)
     *    - OVERRIDE_MIN_ASPECT_RATIO (disabled so narrow phone aspect boxes are removed)
     *    - OVERRIDE_MIN_ASPECT_RATIO_EXCLUDE_PORTRAIT_APP
     *
     * Applied ONCE when saved/toggled — zero background runtime cost while using the app.
     */
    suspend fun applyPersistentFullscreenOverrides(
        packageName: String,
        mode: AspectRatioMode,
        forceResizable: Boolean
    ): String = withContext(Dispatchers.IO) {
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext "Invalid package"
        val svc = shellService ?: return@withContext "Shizuku not connected"

        val report = StringBuilder()

        // 1. Official Android 14+ per-app aspect ratio via IPackageManager binder
        val apiResult = runCatching {
            svc.setUserMinAspectRatio(packageName, mode.androidApiValue)
        }.getOrElse { "ERR:${it.message}" }
        report.appendLine("IPackageManager.setUserMinAspectRatio(${mode.androidApiValue}): $apiResult")

        // 2. Single batched shell command for am compat + global force_resizable_activities
        val batchCmd = if (mode == AspectRatioMode.UNSET) {
            listOf(
                "am compat reset FORCE_RESIZE_APP $packageName",
                "am compat reset OVERRIDE_ANY_ORIENTATION $packageName",
                "am compat reset OVERRIDE_ANY_ORIENTATION_TO_USER $packageName",
                "am compat reset OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION $packageName",
                "am compat reset OVERRIDE_MIN_ASPECT_RATIO $packageName",
                "am compat reset OVERRIDE_MIN_ASPECT_RATIO_EXCLUDE_PORTRAIT_APP $packageName"
            ).joinToString("; ")
        } else {
            buildList {
                if (forceResizable) {
                    add("settings put global force_resizable_activities 1")
                    add("am compat enable FORCE_RESIZE_APP $packageName")
                }
                add("am compat enable OVERRIDE_ANY_ORIENTATION $packageName")
                add("am compat enable OVERRIDE_ANY_ORIENTATION_TO_USER $packageName")
                add("am compat enable OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION $packageName")
                add("am compat disable OVERRIDE_MIN_ASPECT_RATIO $packageName")
                add("am compat enable OVERRIDE_MIN_ASPECT_RATIO_EXCLUDE_PORTRAIT_APP $packageName")
            }.joinToString("; ")
        }

        val compatRes = exec(batchCmd)
        report.appendLine("am compat batch: ${compatRes.getOrElse { it.message }}")
        report.toString().trim()
    }

    /**
     * Collects diagnostic info for [packageName] so the user can see exact device/HyperOS
     * override states if an OEM ROM restricts a specific app.
     */
    suspend fun runDiagnostics(packageName: String): String = withContext(Dispatchers.IO) {
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext "Invalid package"
        val svc = shellService ?: return@withContext "Shizuku not connected"

        val setRes = runCatching { svc.setUserMinAspectRatio(packageName, 6) }
            .getOrElse { "EXC:${it.message}" }
        val ratio = runCatching { svc.getUserMinAspectRatio(packageName) }.getOrDefault(-1)
        val ignoreOri = exec("wm get-ignore-orientation-request -d 0").getOrElse { it.message ?: "err" }
        val miuiCmdHelp = exec("cmd miui_embedding_window help 2>&1 || cmd miui_embedding_window 2>&1")
            .getOrElse { it.message ?: "err" }
        val miuiMethods = runCatching { svc.inspectMiuiEmbeddingService() }
            .getOrElse { "ERR:${it.message}" }
        val miuiDump = exec("dumpsys miui_embedding_window | grep -iE '$packageName|fixedOri|ratio|compat|embedded' | head -n 15")
            .getOrElse { "" }

        buildString {
            appendLine("Package: $packageName")
            appendLine("setUserMinAspectRatio(6): $setRes")
            appendLine("getUserMinAspectRatio: $ratio")
            appendLine("ignoreOri: ${ignoreOri.ifBlank { "empty" }}")
            appendLine("--- cmd miui_embedding_window ---")
            appendLine(miuiCmdHelp.take(700).ifBlank { "(empty)" })
            appendLine("--- IMiuiEmbeddingWindow ---")
            appendLine(miuiMethods.take(700))
            if (miuiDump.isNotBlank()) {
                appendLine("--- dumpsys miui_embedding_window ---")
                appendLine(miuiDump.take(500))
            }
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

    suspend fun disableLetterboxForSession(): Boolean {
        if (!isReady()) return false
        return mutex.withLock {
            if (originalIgnoreOrientationRequest == null) {
                val currentOut = exec("wm get-ignore-orientation-request -d 0").getOrNull().orEmpty()
                originalIgnoreOrientationRequest = when {
                    currentOut.contains("true", ignoreCase = true) -> true
                    currentOut.contains("false", ignoreCase = true) -> false
                    else -> true
                }
            }
            if (hasChangedIgnoreOrientationRequest) return@withLock true
            val ok = exec("wm set-ignore-orientation-request -d 0 false").isSuccess
            if (ok) {
                hasChangedIgnoreOrientationRequest = true
            }
            ok
        }
    }

    suspend fun restoreLetterboxSetting() {
        if (!hasChangedIgnoreOrientationRequest) return
        if (!isReady()) {
            hasChangedIgnoreOrientationRequest = false
            return
        }
        mutex.withLock {
            if (!hasChangedIgnoreOrientationRequest) return@withLock
            val restoreVal = if (originalIgnoreOrientationRequest != false) "true" else "false"
            exec("wm set-ignore-orientation-request -d 0 $restoreVal")
            hasChangedIgnoreOrientationRequest = false
        }
    }

    suspend fun forceStopApp(packageName: String): Boolean {
        if (!SAFE_PKG_REGEX.matches(packageName)) return false
        if (!isReady()) return false
        return exec("am force-stop $packageName").isSuccess
    }

    /**
     * Applies per-app DPI scale ONLY when scalePercent != 100.
     * When 100%, does nothing if no override is active (zero frame drop!).
     */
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
