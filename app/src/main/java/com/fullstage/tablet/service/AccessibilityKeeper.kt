package com.fullstage.tablet.service

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.fullstage.tablet.FullStageApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Sensu-inspired Accessibility auto-recovery & watchdog for Xiaomi HyperOS / MIUI.
 *
 * How it defeats HyperOS background killing:
 * 1. Holds `WRITE_SECURE_SETTINGS` (granted once via Shizuku or ADB — survives reboots forever)
 *    so FullStage can re-enable `AppMonitorAccessibilityService` itself via `Settings.Secure`,
 *    preserving all other user accessibility services cleanly.
 * 2. Falls back to `ShizukuEngine` (`settings put secure`) if Shizuku is running before
 *    `WRITE_SECURE_SETTINGS` is granted.
 * 3. Detects "ghost / broken binding" states where Xiaomi killed the service process while leaving
 *    the component string stuck in Settings, and cleanly toggles off -> on to force re-bind.
 * 4. Runs via multiple wakeups: real-time `ContentObserver` (outside System Settings),
 *    15-minute `WorkManager` watchdog (survives reboots & process death), `BootReceiver`,
 *    Quick Settings tiles, `Shizuku` connect, and `MainActivity.onResume`.
 */
object AccessibilityKeeper {

    private const val TAG = "FullStage.AccKeeper"
    private const val PERIODIC_WORK_NAME = "fullstage_accessibility_watchdog"
    private const val ONESHOT_WORK_NAME = "fullstage_accessibility_recover_once"

    private val mutex = Mutex()
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var settingsObserver: ContentObserver? = null

    fun serviceComponent(context: Context): ComponentName =
        ComponentName(context.applicationContext, AppMonitorAccessibilityService::class.java)

    fun hasWriteSecureSettings(context: Context): Boolean {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * Checks if `AppMonitorAccessibilityService` is listed in `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`
     * (handles both short `pkg/.Service` and full `pkg/pkg.Service` ComponentName forms)
     * AND `ACCESSIBILITY_ENABLED` is turned on.
     */
    fun isServiceListedInSecureSettings(context: Context): Boolean {
        val accessibilityMaster = runCatching {
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        }.getOrDefault(0)
        if (accessibilityMaster != 1) return false

        val target = serviceComponent(context)
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        return raw.split(':').any { token ->
            val trimmed = token.trim()
            if (trimmed.isEmpty()) return@any false
            val parsed = ComponentName.unflattenFromString(trimmed)
            parsed == target ||
                trimmed.equals(target.flattenToString(), ignoreCase = true) ||
                trimmed.equals(target.flattenToShortString(), ignoreCase = true)
        }
    }

    /**
     * Checks if Android's `AccessibilityManager` confirms the service is actively bound right now.
     */
    fun isServiceActivelyBound(context: Context): Boolean {
        if (AppMonitorAccessibilityService.isRunning) return true
        return runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return false
            val target = serviceComponent(context)
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { info ->
                    val si = info.resolveInfo?.serviceInfo ?: return@any false
                    ComponentName(si.packageName, si.name) == target
                }
        }.getOrDefault(false)
    }

    /**
     * Ensures `AppMonitorAccessibilityService` is enabled and actively bound whenever
     * `masterEnabled && autoRecoverAccessibility` are both true.
     *
     * Returns true if the service is active (or was successfully recovered).
     */
    suspend fun ensureEnabled(
        context: Context,
        forceRebindIfStale: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val app = appCtx as? FullStageApp

        // Wait briefly on cold start so DataStore settings reflect the user's real choice
        if (app != null && !app.repository.isLoaded.value) {
            withTimeoutOrNull(2000L) {
                app.repository.isLoaded.first { it }
            }
        }

        val settings = app?.repository?.settings?.value
        if (settings != null && (!settings.masterEnabled || !settings.autoRecoverAccessibility)) {
            return@withContext false
        }

        mutex.withLock {
            val listed = isServiceListedInSecureSettings(appCtx)
            val bound = isServiceActivelyBound(appCtx)

            if (listed && bound) {
                return@withLock true
            }
            if (listed && !forceRebindIfStale) {
                return@withLock true
            }

            val target = serviceComponent(appCtx)
            val currentRaw = Settings.Secure.getString(
                appCtx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()

            // Parse all other existing services carefully so we never wipe TalkBack/Bitwarden/etc.
            val otherEntries = currentRaw.split(':')
                .map { it.trim() }
                .filter { token ->
                    if (token.isEmpty()) return@filter false
                    val parsed = ComponentName.unflattenFromString(token)
                    parsed != target &&
                        !token.equals(target.flattenToString(), ignoreCase = true) &&
                        !token.equals(target.flattenToShortString(), ignoreCase = true)
                }

            val withoutOurs = otherEntries.joinToString(":")
            val withOurs = (otherEntries + target.flattenToString()).joinToString(":")

            if (hasWriteSecureSettings(appCtx)) {
                val written = runCatching {
                    if (listed && !bound) {
                        // HyperOS killed the service while leaving the toggle stuck -> force clean re-bind
                        Settings.Secure.putString(
                            appCtx.contentResolver,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            withoutOurs
                        )
                        delay(180L)
                    }
                    val ok1 = Settings.Secure.putString(
                        appCtx.contentResolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        withOurs
                    )
                    val ok2 = Settings.Secure.putInt(
                        appCtx.contentResolver,
                        Settings.Secure.ACCESSIBILITY_ENABLED,
                        1
                    )
                    ok1 && ok2
                }.getOrElse { err ->
                    Log.w(TAG, "Direct Settings.Secure write failed: ${err.message}")
                    false
                }
                if (written) {
                    Log.i(TAG, "Recovered AppMonitorAccessibilityService via WRITE_SECURE_SETTINGS")
                    return@withLock true
                }
            }

            // Fallback: if Shizuku is running, recover as UID 2000 shell
            if (app != null && app.shizukuEngine.isReady()) {
                if (listed && !bound) {
                    app.shizukuEngine.putSecureAccessibilityServices(withoutOurs)
                    delay(180L)
                }
                val ok = app.shizukuEngine.putSecureAccessibilityServices(withOurs)
                if (ok) {
                    Log.i(TAG, "Recovered AppMonitorAccessibilityService via Shizuku fallback")
                    return@withLock true
                }
            }

            false
        }
    }

    /**
     * Registers a lightweight ContentObserver on `ENABLED_ACCESSIBILITY_SERVICES` so if HyperOS
     * strips FullStage's accessibility in the background while FullStage's process is alive,
     * FullStage restores it immediately — unless the user themselves just turned it off in System Settings.
     */
    fun registerSettingsObserver(context: Context) {
        if (settingsObserver != null) return
        val appCtx = context.applicationContext
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val app = appCtx as? FullStageApp ?: return
                val settings = app.repository.settings.value
                if (!settings.masterEnabled || !settings.autoRecoverAccessibility) return

                // Respect manual user toggle if they were actively inside System Settings in the last 4s
                val lastPkg = AppMonitorAccessibilityService.lastObservedAppPackage
                val lastAt = AppMonitorAccessibilityService.lastObservedAppTimeMs
                val recentlyInSettings = lastPkg == "com.android.settings" &&
                    (android.os.SystemClock.elapsedRealtime() - lastAt) < 4000L
                if (recentlyInSettings) {
                    Log.d(TAG, "Skipped immediate auto-recover during manual System Settings toggle")
                    return
                }

                if (!isServiceListedInSecureSettings(appCtx)) {
                    observerScope.launch {
                        delay(250L)
                        ensureEnabled(appCtx, forceRebindIfStale = false)
                    }
                }
            }
        }

        runCatching {
            appCtx.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                observer
            )
            appCtx.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
                false,
                observer
            )
            settingsObserver = observer
        }.onFailure { err ->
            Log.w(TAG, "Failed registering Accessibility ContentObserver: ${err.message}")
        }
    }

    fun unregisterSettingsObserver(context: Context) {
        val obs = settingsObserver ?: return
        settingsObserver = null
        runCatching {
            context.applicationContext.contentResolver.unregisterContentObserver(obs)
        }
    }

    fun scheduleWatchdog(context: Context) {
        val appCtx = context.applicationContext
        val request = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES)
            .build()
        runCatching {
            WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }.onFailure { err ->
            Log.w(TAG, "Failed scheduling Accessibility watchdog: ${err.message}")
        }
    }

    fun scheduleOneShotRecovery(context: Context, delaySeconds: Long = 2L) {
        val appCtx = context.applicationContext
        val request = OneTimeWorkRequestBuilder<WatchdogWorker>()
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .build()
        runCatching {
            WorkManager.getInstance(appCtx).enqueueUniqueWork(
                ONESHOT_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }.onFailure { err ->
            Log.w(TAG, "Failed scheduling one-shot Accessibility recovery: ${err.message}")
        }
    }

    fun cancelWatchdog(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            val wm = WorkManager.getInstance(appCtx)
            wm.cancelUniqueWork(PERIODIC_WORK_NAME)
            wm.cancelUniqueWork(ONESHOT_WORK_NAME)
        }.onFailure { err ->
            Log.w(TAG, "Failed cancelling Accessibility watchdog: ${err.message}")
        }
    }

    /**
     * Opens Xiaomi HyperOS / MIUI Autostart settings safely, falling back to App Info.
     */
    fun openHyperOsAutoStartSettings(context: Context) {
        val pm = context.packageManager
        val direct = Intent().apply {
            component = ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val fallbackAction = Intent("miui.intent.action.OP_AUTO_START").apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val target = when {
            pm.resolveActivity(direct, 0) != null -> direct
            pm.resolveActivity(fallbackAction, 0) != null -> fallbackAction
            else -> null
        }
        if (target != null) {
            runCatching { context.startActivity(target) }
                .onSuccess { return }
        }
        openAppInfoSettings(context)
    }

    fun openAppInfoSettings(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    class WatchdogWorker(
        appContext: Context,
        params: WorkerParameters
    ) : CoroutineWorker(appContext, params) {

        override suspend fun doWork(): Result {
            val app = applicationContext as? FullStageApp
            if (app != null && !app.repository.isLoaded.value) {
                withTimeoutOrNull(2000L) {
                    app.repository.isLoaded.first { it }
                }
            }
            val settings = app?.repository?.settings?.value
            if (settings != null && (!settings.masterEnabled || !settings.autoRecoverAccessibility)) {
                return Result.success()
            }
            ensureEnabled(applicationContext, forceRebindIfStale = true)
            if (settings != null && settings.masterEnabled && settings.persistentNotificationEnabled) {
                FullStageKeepAliveService.start(applicationContext)
            }
            return Result.success()
        }
    }
}
