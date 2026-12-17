package com.fullstage.tablet.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import com.fullstage.tablet.FullStageApp

/**
 * Privacy-first foreground app monitor.
 * Reads ONLY `event.packageName` from TYPE_WINDOW_STATE_CHANGED events and ignores
 * soft keyboards (IMEs), SystemUI, permission dialogs, and FullStage itself so
 * switching keyboards or opening notifications never causes layout flicker.
 */
class AppMonitorAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var lastObservedAppPackage: String? = null
            private set

        @Volatile
        var lastObservedAppTimeMs: Long = 0L
            private set

        private val IGNORED_PACKAGES = setOf(
            "com.android.systemui",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.miui.securitycenter",
            "com.miui.contentcatcher",
            "com.miui.freeform",
            "com.miui.notification",
            "com.miui.screenshot",
            "com.miui.voiceassist",
            "com.miui.touchassistant",
            "com.miui.dock",
            "com.miui.aod",
            "com.miui.hybrid",
            "com.miui.core",
            "com.xiaomi.joyose",
            "com.xiaomi.mirror",
            "com.xiaomi.aiasst.vision",
            "com.android.incallui",
            "com.google.android.gms",
            "com.google.android.webview",
            "com.android.webview",
            "android"
        )

        fun isEnabledInSettings(context: Context): Boolean {
            if (isRunning) return true
            val target = ComponentName(context.applicationContext, AppMonitorAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { token ->
                val trimmed = token.trim()
                if (trimmed.isEmpty()) return@any false
                val parsed = ComponentName.unflattenFromString(trimmed)
                parsed == target ||
                    trimmed.equals(target.flattenToString(), ignoreCase = true) ||
                    trimmed.equals(target.flattenToShortString(), ignoreCase = true)
            }
        }
    }

    private var cachedImePackages: Set<String> = emptySet()

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        refreshImePackages()
        val app = application as? FullStageApp
        if (app != null) {
            app.shizukuEngine.refreshStatus()
            val s = app.repository.settings.value
            if (s.masterEnabled && s.autoRecoverAccessibility &&
                AccessibilityKeeper.hasWriteSecureSettings(this)
            ) {
                AccessibilityKeeper.scheduleWatchdog(this)
            }
            if (s.masterEnabled && s.persistentNotificationEnabled) {
                FullStageKeepAliveService.start(this)
            } else {
                FullStageKeepAliveService.stop(this)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val pkg = event.packageName?.toString() ?: return
        if (pkg.isBlank()) return
        if (pkg in IGNORED_PACKAGES) return
        if (pkg in cachedImePackages) return

        lastObservedAppPackage = pkg
        lastObservedAppTimeMs = SystemClock.elapsedRealtime()

        val app = application as? FullStageApp ?: return

        // If user returns to FullStage itself, restore normal state (unless we're mid-launch)
        if (pkg == packageName) {
            app.forceController.onReturnedToFullStage()
            return
        }

        app.forceController.onForegroundPackageChanged(pkg)
    }

    override fun onInterrupt() {
        (application as? FullStageApp)?.forceController?.restoreNormalState(forceUnlock = true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isRunning = false
        val app = application as? FullStageApp
        app?.forceController?.restoreNormalStateSync()
        maybeScheduleRecoveryIfKilledUnexpectedly(app)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isRunning = false
        val app = application as? FullStageApp
        app?.forceController?.restoreNormalStateSync()
        maybeScheduleRecoveryIfKilledUnexpectedly(app)
        super.onDestroy()
    }

    private fun maybeScheduleRecoveryIfKilledUnexpectedly(app: FullStageApp?) {
        val settings = app?.repository?.settings?.value ?: return
        if (!settings.masterEnabled || !settings.autoRecoverAccessibility) return
        if (!AccessibilityKeeper.hasWriteSecureSettings(this)) return

        val recentlyInSettings = lastObservedAppPackage == "com.android.settings" &&
            (SystemClock.elapsedRealtime() - lastObservedAppTimeMs) < 4000L
        if (!recentlyInSettings) {
            AccessibilityKeeper.scheduleOneShotRecovery(this, delaySeconds = 2L)
        }
    }

    private fun refreshImePackages() {
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            cachedImePackages = imm.enabledInputMethodList.map { it.packageName }.toSet()
        }
    }
}
