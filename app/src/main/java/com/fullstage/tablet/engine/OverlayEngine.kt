package com.fullstage.tablet.engine

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.fullstage.tablet.data.OrientationMode

/**
 * Standard (no-root, no-Shizuku) orientation forcing engine.
 * Attaches an invisible 0x0, non-touchable, non-focusable overlay window whose
 * LayoutParams.screenOrientation overrides portrait-locked foreground apps.
 */
class OverlayEngine(private val context: Context) {

    companion object {
        private const val TAG = "FullStage.Overlay"
    }

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: View? = null
    private var currentOrientation: OrientationMode? = null

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun isActive(): Boolean = overlayView != null

    fun applyOrientation(mode: OrientationMode): Boolean {
        if (!canDrawOverlays()) return false

        mainHandler.post {
            try {
                val params = WindowManager.LayoutParams(
                    0,
                    0,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    screenOrientation = mode.activityInfoOrientation
                }

                val existing = overlayView
                if (existing == null) {
                    val view = View(context)
                    windowManager.addView(view, params)
                    overlayView = view
                    currentOrientation = mode
                } else if (currentOrientation != mode) {
                    windowManager.updateViewLayout(existing, params)
                    currentOrientation = mode
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to apply orientation overlay", t)
            }
        }
        return true
    }

    fun clear() {
        mainHandler.post {
            val existing = overlayView ?: return@post
            try {
                windowManager.removeViewImmediate(existing)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed removing orientation overlay", t)
            } finally {
                overlayView = null
                currentOrientation = null
            }
        }
    }
}
