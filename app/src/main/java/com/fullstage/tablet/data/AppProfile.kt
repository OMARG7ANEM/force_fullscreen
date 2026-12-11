package com.fullstage.tablet.data

import android.content.pm.ActivityInfo
import kotlinx.serialization.Serializable

@Serializable
enum class ForceMode(val label: String, val description: String) {
    AUTO_HYBRID(
        label = "Zero-Lag Shizuku (Auto)",
        description = "Uses native Shizuku fullscreen strategies with ZERO overlays (full 120Hz smoothness). Falls back to overlay only if Shizuku is disconnected."
    ),
    SHIZUKU_NATIVE(
        label = "Shizuku Only",
        description = "Applies Shizuku strategies with zero runtime overlays."
    ),
    OVERLAY_ONLY(
        label = "Overlay Only",
        description = "Standard mode using an orientation overlay (no Shizuku required)."
    )
}

@Serializable
enum class FullscreenStrategy(val label: String, val description: String) {
    FIXED_ROTATION(
        label = "Fixed Landscape Lock",
        description = "Locks rotation + disables tablet letterbox. NOTE: HyperOS force-reverts the letterbox setting, so this usually has no effect on Xiaomi tablets."
    ),
    FREEFORM_FULLSCREEN(
        label = "Freeform Maximize",
        description = "Launches the app in Freeform mode resized to full landscape screen bounds — bypasses HyperOS & AOSP letterboxing completely."
    ),
    LETTERBOX_EXPAND(
        label = "Expand Letterbox",
        description = "Widens Android's letterbox style via `cmd window set-letterbox-style` and resets on exit."
    ),
    NATIVE_COMPAT(
        label = "Native Compat Only",
        description = "Pure Android 16/17 `UNIVERSAL_RESIZABLE_BY_DEFAULT` + `miui_embedding_window` flags (zero runtime changes)."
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
    val strategy: FullscreenStrategy = FullscreenStrategy.FREEFORM_FULLSCREEN,
    val orientationMode: OrientationMode = OrientationMode.SENSOR_LANDSCAPE,
    /**
     * Percentage of the tablet's base DPI (65..115).
     * Default 100% = untouched (zero wm density transitions = zero lag).
     * Lower to 80%-90% only for apps whose buttons clip vertically in landscape.
     */
    val dpiScalePercent: Int = 100,
    val aspectRatioMode: AspectRatioMode = AspectRatioMode.FULLSCREEN,
    val forceResizable: Boolean = true,
    val disableTabletLetterbox: Boolean = false,
    /**
     * Off by default to keep 120Hz/144Hz hardware scanout untouched.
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
