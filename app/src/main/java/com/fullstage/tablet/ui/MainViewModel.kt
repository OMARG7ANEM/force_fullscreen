package com.fullstage.tablet.ui

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.util.LruCache
import android.view.Display
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.fullstage.tablet.FullStageApp
import com.fullstage.tablet.data.AppProfile
import com.fullstage.tablet.data.OrientationMode
import com.fullstage.tablet.service.AccessibilityKeeper
import com.fullstage.tablet.service.AppMonitorAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Lightweight app metadata without eagerly decoded bitmaps.
 * Icons are loaded lazily and bounded in an LruCache as rows scroll into view.
 */
data class InstalledApp(
    val packageName: String,
    val label: String
)

data class PermissionState(
    val overlayGranted: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val batteryUnrestricted: Boolean = false,
    val writeSecureSettingsGranted: Boolean = false
) {
    val allCoreReady: Boolean
        get() = overlayGranted && accessibilityEnabled && batteryUnrestricted
}

enum class AppFilterTab(val label: String) {
    ALL("All Apps"),
    RECENT("Recent"),
    ENABLED("Forced Only")
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as FullStageApp
    val repository = app.repository
    val shizukuEngine = app.shizukuEngine
    val forceController = app.forceController

    val profiles = repository.profiles
    val settings = repository.settings
    val recentPackages = repository.recentPackages
    val shizukuStatus = shizukuEngine.status
    val activeSession = forceController.session

    // Detect the tablet's real peak panel refresh rate (e.g. 144Hz on Xiaomi Pad, 120Hz, 90Hz, etc.)
    val displayRefreshRateHz: Int = detectMaxRefreshRateHz()

    // Bounded lazy icon cache (max 96 icons at 72x72px ≈ <2MB RAM total)
    private val iconCache = LruCache<String, Bitmap>(96)

    private val _installedApps = MutableStateFlow<List<InstalledApp>>(emptyList())
    val installedApps: StateFlow<List<InstalledApp>> = _installedApps.asStateFlow()

    private val _isLoadingApps = MutableStateFlow(true)
    val isLoadingApps: StateFlow<Boolean> = _isLoadingApps.asStateFlow()

    private val _permissions = MutableStateFlow(PermissionState())
    val permissions: StateFlow<PermissionState> = _permissions.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _filterTab = MutableStateFlow(AppFilterTab.ALL)
    val filterTab: StateFlow<AppFilterTab> = _filterTab.asStateFlow()

    init {
        refreshSystemState()
        loadInstalledApps()
    }

    fun getCachedIcon(packageName: String): Bitmap? = iconCache.get(packageName)

    suspend fun loadIconAsync(packageName: String): Bitmap? {
        iconCache.get(packageName)?.let { return it }
        return withContext(Dispatchers.IO) {
            iconCache.get(packageName)?.let { return@withContext it }
            runCatching {
                val drawable = app.packageManager.getApplicationIcon(packageName)
                val bmp = drawableToSmallBitmap(drawable)
                iconCache.put(packageName, bmp)
                bmp
            }.getOrNull()
        }
    }

    fun refreshSystemState() {
        shizukuEngine.refreshStatus()
        val pm = app.getSystemService(PowerManager::class.java)
        val batteryOk = pm?.isIgnoringBatteryOptimizations(app.packageName) ?: false
        _permissions.value = PermissionState(
            overlayGranted = Settings.canDrawOverlays(app),
            accessibilityEnabled = AppMonitorAccessibilityService.isEnabledInSettings(app),
            batteryUnrestricted = batteryOk,
            writeSecureSettingsGranted = AccessibilityKeeper.hasWriteSecureSettings(app)
        )
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setFilterTab(tab: AppFilterTab) {
        _filterTab.value = tab
    }

    fun setMasterEnabled(enabled: Boolean) {
        forceController.setMasterEnabled(enabled)
    }

    fun setDeveloperToolsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(developerToolsEnabled = enabled) }
        }
    }

    fun setPersistentNotificationEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(persistentNotificationEnabled = enabled) }
            if (enabled && repository.settings.value.masterEnabled) {
                com.fullstage.tablet.service.FullStageKeepAliveService.start(app)
            } else {
                com.fullstage.tablet.service.FullStageKeepAliveService.stop(app)
            }
        }
    }

    fun setInstantLaunchEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(instantLaunchEnabled = enabled) }
            forceController.onInstantLaunchSettingChanged(enabled)
        }
    }

    fun setAutoRecoverAccessibility(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(autoRecoverAccessibility = enabled) }
            if (enabled && AccessibilityKeeper.hasWriteSecureSettings(app)) {
                AccessibilityKeeper.scheduleWatchdog(app)
                AccessibilityKeeper.ensureEnabled(app)
                refreshSystemState()
            } else {
                AccessibilityKeeper.cancelWatchdog(app)
            }
        }
    }

    fun setHideFromRecents(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(hideFromRecents = enabled) }
        }
    }

    suspend fun grantWriteSecureSettingsViaShizuku(): Boolean {
        val ok = shizukuEngine.grantWriteSecureSettings()
        refreshSystemState()
        return ok
    }

    fun setDefaultOrientationMode(mode: OrientationMode) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(defaultOrientationMode = mode) }
        }
    }

    suspend fun emergencyResetDisplay(): Boolean {
        return forceController.emergencyResetDisplay()
    }

    suspend fun exportBackupToUri(uri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = repository.exportBackupJson()
            val stream = app.contentResolver.openOutputStream(uri)
                ?: error("Could not open file for writing")
            stream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(payload)
            }
            repository.profiles.value.size
        }
    }

    suspend fun importBackupFromUri(uri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        val raw = runCatching {
            val stream = app.contentResolver.openInputStream(uri)
                ?: error("Could not open backup file")
            stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrElse { return@withContext Result.failure(it) }

        repository.importBackupJson(raw).onSuccess {
            forceController.syncAllEnabledProfiles()
        }
    }

    fun requestShizukuPermission() {
        shizukuEngine.refreshStatus()
        shizukuEngine.requestPermission()
    }

    fun openShizukuApp(): Boolean {
        val intent = app.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(intent)
        return true
    }

    fun toggleAppEnabled(packageName: String, enabled: Boolean) {
        viewModelScope.launch {
            val updated = repository.getOrCreateDefaultProfile(packageName).copy(enabled = enabled)
            repository.saveProfile(updated)
            forceController.onProfileSaved(updated)
        }
    }

    fun saveProfile(profile: AppProfile) {
        viewModelScope.launch {
            repository.saveProfile(profile)
            forceController.onProfileSaved(profile)
        }
    }

    fun resetProfile(packageName: String) {
        viewModelScope.launch {
            val defaultProfile = AppProfile(packageName = packageName, enabled = false)
            repository.removeProfile(packageName)
            forceController.onProfileSaved(defaultProfile)
        }
    }

    suspend fun runDiagnostics(packageName: String): String {
        return forceController.runDiagnostics(packageName)
    }

    suspend fun runMiuiTest(packageName: String, args: String): String {
        return forceController.runMiuiCommandAndRelaunch(packageName, args)
    }

    fun saveAndLaunchApp(profile: AppProfile) {
        viewModelScope.launch {
            repository.saveProfile(profile)
            forceController.prepareAndRelaunch(profile) {
                launchApp(profile.packageName)
            }
        }
    }

    fun launchApp(packageName: String) {
        val intent = app.packageManager.getLaunchIntentForPackage(packageName) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(intent)
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            _isLoadingApps.value = true
            val loaded = withContext(Dispatchers.IO) {
                val pm = app.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                @Suppress("DEPRECATION")
                val resolved = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)

                resolved
                    .mapNotNull { info ->
                        val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                        if (pkg == app.packageName) return@mapNotNull null
                        val label = info.loadLabel(pm)?.toString().orEmpty().ifBlank { pkg }
                        InstalledApp(packageName = pkg, label = label)
                    }
                    .distinctBy { it.packageName }
                    .sortedBy { it.label.lowercase() }
            }
            _installedApps.value = loaded
            _isLoadingApps.value = false
        }
    }

    private fun detectMaxRefreshRateHz(): Int {
        return runCatching {
            val dm = app.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val maxRate = display?.supportedModes?.maxOfOrNull { it.refreshRate }
                ?: display?.refreshRate
                ?: 120f
            maxRate.roundToInt().coerceAtLeast(60)
        }.getOrDefault(120)
    }

    private fun drawableToSmallBitmap(drawable: Drawable): Bitmap {
        val size = 72
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            val src = drawable.bitmap
            if (src.width <= size && src.height <= size) return src
            return Bitmap.createScaledBitmap(src, size, size, true)
        }
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        return bitmap
    }
}
