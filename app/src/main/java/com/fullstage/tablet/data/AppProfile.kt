package com.fullstage.tablet.data

import android.content.pm.ActivityInfo
import kotlinx.serialization.Serializable

@Serializable
enum class ForceMode(val label: String, val description: String) {
    AUTO_HYBRID(
        label = "HyperOS / Shizuku (Auto)",
        description = "Uses Xiaomi HyperOS native fullscreen with ZERO overlays (full 120Hz/144Hz smoothness). Falls back to overlay only if Shizuku is disconnected."
    ),
    SHIZUKU_NATIVE(
        label = "Shizuku Only",
        description = "Applies persistent Shizuku fullscreen rules with zero runtime overlays."
    ),
    OVERLAY_ONLY(
        label = "Overlay Only",
        description = "Fallback mode using an orientation overlay (no Shizuku required)."
    )
}

@Serializable
enum class FullscreenStrategy(
    val label: String,
    val description: String,
    val visibleInUi: Boolean = true
) {
    HYPEROS_NATIVE(
        label = "HyperOS Native (120Hz)",
        description = "Uses Xiaomi's native `miui_embedding_window` (`enable` + `set-fixedOri disable::true`) + Android 17 adaptive override. Zero overlays, full 120Hz smoothness."
    ),
    NATIVE_COMPAT(
        label = "Android 17 Compat Only",
        description = "Uses Android 16/17 `UNIVERSAL_RESIZABLE_BY_DEFAULT` without modifying Xiaomi's `miui_embedding_window`."
    ),
    FREEFORM_FULLSCREEN(
        label = "Freeform Maximize",
        description = "Launches the app in Freeform mode resized to full landscape screen bounds."
    ),
    LETTERBOX_EXPAND(
        label = "Expand Letterbox",
        description = "Widens Android's letterbox style via `cmd window set-letterbox-style`.",
        visibleInUi = false
    ),
    FIXED_ROTATION(
        label = "Fixed Landscape Lock",
        description = "Deprecated on HyperOS (automatically migrated to HyperOS Native).",
        visibleInUi = false
    )
}

@Serializable
enum class OrientationMode(
    val label: String,
    val activityInfoOrientation: Int
) {
    SENSOR_LANDSCAPE("Auto Landscape (Flip)", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE),
    FULL_SENSOR("Free Rotate (All 4 Ways)", ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR),
    LANDSCAPE("Landscape Left", ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE),
    REVERSE_LANDSCAPE("Landscape Right", ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE)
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
    val strategy: FullscreenStrategy = FullscreenStrategy.HYPEROS_NATIVE,
    val orientationMode: OrientationMode = OrientationMode.FULL_SENSOR,
    /**
     * Percentage of the tablet's base DPI (65..115).
     * Default 100% = untouched (zero wm density transitions = zero lag).
     * Lower to 80%-90% only for apps whose buttons clip vertically in landscape.
     */
    val dpiScalePercent: Int = 100,
    val aspectRatioMode: AspectRatioMode = AspectRatioMode.FULLSCREEN,
    val forceResizable: Boolean = true,
    /**
     * Locks display 0 to landscape via Shizuku (`wm fixed-to-user-rotation` + `wm user-rotation lock`)
     * ONLY while this app is in the foreground, and automatically unlocks rotation the moment you exit.
     * Required alongside `cmd miui_embedding_window` so portrait-locked apps stay horizontal at 120Hz.
     */
    val lockLandscapeWhileOpen: Boolean = true,
    val disableTabletLetterbox: Boolean = false,
    /**
     * Off by default to keep 120Hz/144Hz hardware scanout untouched.
     */
    val showFloatingToggle: Boolean = false
)

@Serializable
data class GlobalSettings(
    val masterEnabled: Boolean = true,
    val defaultOrientationMode: OrientationMode = OrientationMode.FULL_SENSOR,
    val defaultDpiScalePercent: Int = 100,
    val restoreDelayMs: Long = 250L,
    val floatingBubbleEnabled: Boolean = true,
    val instantLaunchEnabled: Boolean = true,
    val persistentNotificationEnabled: Boolean = false,
    val developerToolsEnabled: Boolean = false
)

@Serializable
data class FullStageBackup(
    val version: Int = 1,
    val settings: GlobalSettings = GlobalSettings(),
    val profiles: Map<String, AppProfile> = emptyMap()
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
