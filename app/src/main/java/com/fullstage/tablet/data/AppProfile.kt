package com.fullstage.tablet.data

import android.content.pm.ActivityInfo
import kotlinx.serialization.Serializable

@Serializable
enum class ForceMode(val label: String, val description: String) {
    AUTO_HYBRID(
        label = "Zero-Lag Native (Auto)",
        description = "Uses Android's native Shizuku fullscreen with ZERO overlays (full 120Hz/144Hz smoothness). Falls back to overlay only if Shizuku is disconnected."
    ),
    SHIZUKU_NATIVE(
        label = "Shizuku Native Only",
        description = "Applies persistent system fullscreen & orientation overrides via Shizuku with zero runtime overlays."
    ),
    OVERLAY_ONLY(
        label = "Overlay Only",
        description = "Standard mode using an invisible orientation overlay (no Shizuku required)."
    )
}

@Serializable
enum class OrientationMode(
    val label: String,
    val activityInfoOrientation: Int
) {
    SENSOR_LANDSCAPE("Auto Landscape", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE),
    LANDSCAPE("Landscape", ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE),
    REVERSE_LANDSCAPE("Reverse Landscape", ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE),
    FULL_SENSOR("Full Sensor (Any)", ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR)
}

@Serializable
enum class AspectRatioMode(val label: String, val androidApiValue: Int) {
    FULLSCREEN("Full Screen", 6),
    RATIO_16_9("16:9 Wide", 4),
    RATIO_4_3("4:3 Classic", 3),
    UNSET("System Default", 0)
}

@Serializable
data class AppProfile(
    val packageName: String,
    val enabled: Boolean = false,
    val forceMode: ForceMode = ForceMode.AUTO_HYBRID,
    val orientationMode: OrientationMode = OrientationMode.SENSOR_LANDSCAPE,
    /**
     * Percentage of the tablet's base DPI (65..115).
     * Default 100% = untouched (zero wm density transitions = zero lag).
     * Lower to 80%-90% only for apps whose buttons clip vertically in landscape.
     */
    val dpiScalePercent: Int = 100,
    val aspectRatioMode: AspectRatioMode = AspectRatioMode.FULLSCREEN,
    val forceResizable: Boolean = true,
    /**
     * Optional HyperOS/MIUI fallback: temporarily sets `wm set-ignore-orientation-request -d 0 false`
     * with an orientation overlay for stubborn apps that stay pillarboxed even after native overrides.
     */
    val disableTabletLetterbox: Boolean = false,
    /**
     * Off by default to keep 120Hz/144Hz hardware scanout untouched.
     * Turn on temporarily while dialing in DPI for a specific app.
     */
    val showFloatingToggle: Boolean = false
)

@Serializable
data class GlobalSettings(
    val masterEnabled: Boolean = true,
    val defaultDpiScalePercent: Int = 100,
    val restoreDelayMs: Long = 450L,
    val floatingBubbleEnabled: Boolean = true
)

enum class ShizukuStatus {
    NOT_INSTALLED_OR_STOPPED,
    PERMISSION_REQUIRED,
    CONNECTING,
    READY
}

data class ActiveSessionState(
    val activePackage: String? = null,
    val activeAppName: String? = null,
    val isPausedForCurrentApp: Boolean = false,
    val usingShizuku: Boolean = false,
    val usingOverlay: Boolean = false,
    val appliedDpi: Int? = null,
    val baseDpi: Int? = null,
    val currentDpiScalePercent: Int = 100
)
