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
     * Applies Android 14+ per-app aspect ratio override (native system fullscreen).
     * Safe no-op on Android 12/13 or if OEM doesn't expose the subcommand.
     */
    suspend fun applyAspectRatio(packageName: String, mode: AspectRatioMode): Boolean {
        if (!SAFE_PKG_REGEX.matches(packageName)) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        if (!isReady()) return false

        val cmd = "wm set-user-aspect-ratio $packageName ${mode.wmArg}"
        val res = exec(cmd)
        if (res.isSuccess) return true

        // Fallback syntax used on some Android 14/15 builds
        val fallbackCmd = "cmd window set-user-aspect-ratio $packageName ${mode.wmArg}"
        return exec(fallbackCmd).isSuccess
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
