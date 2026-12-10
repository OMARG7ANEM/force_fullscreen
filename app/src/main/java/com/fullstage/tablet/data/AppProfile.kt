package com.fullstage.tablet.data

import android.content.pm.ActivityInfo
import kotlinx.serialization.Serializable

@Serializable
enum class ForceMode(val label: String, val description: String) {
    AUTO_HYBRID(
        label = "Auto Hybrid",
        description = "Uses Shizuku native fullscreen + DPI scaling when available, with overlay orientation support."
    ),
    SHIZUKU_NATIVE(
        label = "Shizuku Native Only",
        description = "Uses Android's native aspect ratio & DPI APIs via Shizuku without an orientation overlay."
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
enum class AspectRatioMode(val label: String, val wmArg: String) {
    FULLSCREEN("Full Screen", "fullscreen"),
    RATIO_16_9("16:9 Wide", "16:9"),
    RATIO_4_3("4:3 Classic", "4:3"),
    UNSET("System Default", "unset")
}

@Serializable
data class AppProfile(
    val packageName: String,
    val enabled: Boolean = false,
    val forceMode: ForceMode = ForceMode.AUTO_HYBRID,
    val orientationMode: OrientationMode = OrientationMode.SENSOR_LANDSCAPE,
    /**
     * Percentage of the tablet's base DPI (65..115).
     * Values below 100% scale UI down proportionally so tall portrait layouts fit
     * cleanly in landscape without buttons overlapping or getting cut off.
     */
    val dpiScalePercent: Int = 90,
    val aspectRatioMode: AspectRatioMode = AspectRatioMode.FULLSCREEN,
    val forceResizable: Boolean = true,
    val showFloatingToggle: Boolean = true
)

@Serializable
data class GlobalSettings(
    val masterEnabled: Boolean = true,
    val defaultDpiScalePercent: Int = 90,
    val restoreDelayMs: Long = 350L,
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
