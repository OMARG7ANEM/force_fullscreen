package com.fullstage.tablet.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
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
            val expected = "${context.packageName}/${AppMonitorAccessibilityService::class.java.name}"
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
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
        (application as? FullStageApp)?.forceController?.restoreNormalStateSync()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isRunning = false
        (application as? FullStageApp)?.forceController?.restoreNormalStateSync()
        super.onDestroy()
    }

    private fun refreshImePackages() {
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            cachedImePackages = imm.enabledInputMethodList.map { it.packageName }.toSet()
        }
    }
}
