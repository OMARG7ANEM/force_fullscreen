package com.fullstage.tablet.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.OrientationEventListener
import android.view.Surface

/**
 * Lightweight physical orientation listener used ONLY while a forced app is in the foreground.
 * Uses a ±25° capture zone + 220ms stability debounce so lying flat on a table or slight tilts
 * never cause flicker, and automatically stops when leaving the app (0% idle CPU/battery).
 */
class SensorRotationTracker(
    context: Context,
    private val onRotationStable: (surfaceRotation: Int) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var active = false
    private var allowedRotations: Set<Int> = emptySet()
    private var lastReportedRotation: Int? = null
    private var pendingRotation: Int? = null

    private val commitRunnable = Runnable {
        val target = pendingRotation ?: return@Runnable
        if (!active) return@Runnable
        if (target != lastReportedRotation && target in allowedRotations) {
            lastReportedRotation = target
            onRotationStable(target)
        }
    }

    private val listener = object : OrientationEventListener(context.applicationContext) {
        override fun onOrientationChanged(orientation: Int) {
            if (!active || orientation == ORIENTATION_UNKNOWN) return
            val detected = mapDegreesToSurfaceRotation(orientation) ?: return
            if (detected !in allowedRotations) return
            if (detected == lastReportedRotation) {
                pendingRotation = null
                mainHandler.removeCallbacks(commitRunnable)
                return
            }
            if (detected != pendingRotation) {
                pendingRotation = detected
                mainHandler.removeCallbacks(commitRunnable)
                mainHandler.postDelayed(commitRunnable, 220L)
            }
        }
    }

    fun start(allowed: Set<Int>, initialRotation: Int?) {
        mainHandler.post {
            allowedRotations = allowed
            lastReportedRotation = initialRotation
            pendingRotation = null
            mainHandler.removeCallbacks(commitRunnable)
            if (allowed.size <= 1) {
                if (active) {
                    active = false
                    listener.disable()
                }
                return@post
            }
            if (!active && listener.canDetectOrientation()) {
                active = true
                listener.enable()
            }
        }
    }

    fun updateCurrentRotation(rotation: Int) {
        mainHandler.post {
            lastReportedRotation = rotation
            pendingRotation = null
            mainHandler.removeCallbacks(commitRunnable)
        }
    }

    fun stop() {
        mainHandler.post {
            active = false
            pendingRotation = null
            lastReportedRotation = null
            mainHandler.removeCallbacks(commitRunnable)
            runCatching { listener.disable() }
        }
    }

    /**
     * Converts clockwise sensor degrees (0..359) into Android's counter-clockwise Surface.ROTATION_*.
     * Returns null in the dead-zone between orientations for clean hysteresis.
     */
    private fun mapDegreesToSurfaceRotation(deg: Int): Int? = when {
        deg >= 335 || deg <= 25 -> Surface.ROTATION_0
        deg in 65..115 -> Surface.ROTATION_270
        deg in 155..205 -> Surface.ROTATION_180
        deg in 245..295 -> Surface.ROTATION_90
        else -> null
    }
}
