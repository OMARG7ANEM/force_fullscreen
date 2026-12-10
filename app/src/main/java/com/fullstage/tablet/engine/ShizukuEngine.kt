package com.fullstage.tablet.engine

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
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
 * Manages privileged (no-root) windowing overrides via Shizuku:
 * 1. Android 14+ per-app aspect ratio overrides (`wm set-user-aspect-ratio`)
 * 2. Force resizable activities toggle (with original value restoration)
 * 3. Safe per-app DPI scaling (`wm density`) with guaranteed restoration to the tablet's base DPI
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
     * Reads and caches the tablet's baseline density before applying any overrides.
     */
    suspend fun ensureBaseDensityCached(): Int? = mutex.withLock {
        if (basePhysicalDpi != null) {
            return@withLock originalOverrideDpi ?: basePhysicalDpi
        }
        val output = exec("wm density").getOrNull() ?: return@withLock null
        parseDensityOutput(output)
        return@withLock originalOverrideDpi ?: basePhysicalDpi
    }

    private fun parseDensityOutput(output: String) {
        // Typical `wm density` output:
        // Physical density: 320
        // Override density: 280   (optional)
        val physRegex = Regex("Physical density:\\s*(\\d+)")
        val overRegex = Regex("Override density:\\s*(\\d+)")
        physRegex.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            basePhysicalDpi = it
        }
        overRegex.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            originalOverrideDpi = it
        }
    }

    /**
     * Applies real Android 13–16 per-app compatibility overrides via `am compat` so
     * portrait-locked and non-resizable apps can expand edge-to-edge in landscape.
     */
    suspend fun applyAspectRatio(packageName: String, mode: AspectRatioMode): Boolean {
        if (!SAFE_PKG_REGEX.matches(packageName)) return false
        if (!isReady()) return false

        return if (mode == AspectRatioMode.UNSET) {
            exec("am compat reset FORCE_RESIZE_APP $packageName")
            exec("am compat reset OVERRIDE_ANY_ORIENTATION $packageName")
            exec("am compat reset OVERRIDE_MIN_ASPECT_RATIO $packageName")
            true
        } else {
            val r1 = exec("am compat enable FORCE_RESIZE_APP $packageName").isSuccess
            val r2 = exec("am compat enable OVERRIDE_ANY_ORIENTATION $packageName").isSuccess
            exec("am compat disable OVERRIDE_MIN_ASPECT_RATIO $packageName")
            r1 || r2
        }
    }

    /**
     * Disables Android/HyperOS tablet letterboxing (`ignoreOrientationRequest`) while a
     * forced app is in the foreground so portrait-locked apps expand edge-to-edge instead
     * of sitting in a vertical pillarbox with blurred sidebars.
     * Remembers the tablet's original value so it is cleanly restored when leaving the app.
     */
    suspend fun disableLetterboxForSession(): Boolean {
        if (!isReady()) return false
        return mutex.withLock {
            if (originalIgnoreOrientationRequest == null) {
                val currentOut = exec("wm get-ignore-orientation-request -d 0").getOrNull().orEmpty()
                originalIgnoreOrientationRequest = when {
                    currentOut.contains("true", ignoreCase = true) -> true
                    currentOut.contains("false", ignoreCase = true) -> false
                    else -> true // Default on modern tablets (HyperOS, OneUI, Pixel Tablet)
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

    /**
     * Restores the tablet's original `ignoreOrientationRequest` setting.
     */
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

    /**
     * Force-stops an app so freshly applied `am compat` fullscreen overrides take effect
     * immediately on relaunch.
     */
    suspend fun forceStopApp(packageName: String): Boolean {
        if (!SAFE_PKG_REGEX.matches(packageName)) return false
        if (!isReady()) return false
        return exec("am force-stop $packageName").isSuccess
    }

    /**
     * Enables Android's global `force_resizable_activities` so legacy non-resizable
     * apps can expand cleanly to fill the tablet display.
     */
    suspend fun setForceResizable(enabled: Boolean): Boolean {
        if (!isReady()) return false
        val value = if (enabled) "1" else "0"
        return exec("settings put global force_resizable_activities $value").isSuccess
    }

    /**
     * Applies a safe, proportional DPI scale (e.g., 85% = slightly more compact UI so
     * buttons don't clip or overlap in landscape). Returns the applied DPI value.
     */
    suspend fun applyDpiScale(scalePercent: Int): Pair<Int?, Int?> {
        if (!isReady()) return null to null
        val base = ensureBaseDensityCached() ?: return null to null

        if (scalePercent == 100) {
            restoreDensity()
            return base to base
        }

        val clampedPercent = scalePercent.coerceIn(65, 115)
        // Round to nearest multiple of 4 for crisp dp->px scaling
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
                Log.w(TAG, "Failed to apply density $targetDpi: ${result.exceptionOrNull()?.message}")
                null to base
            }
        }
    }

    /**
     * Restores the tablet's original density (either reset or the user's pre-existing override).
     */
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
