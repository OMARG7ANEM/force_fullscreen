package com.fullstage.tablet.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Compact, draggable floating pill shown while a forced app is active.
 * Lets the user instantly pause forcing or tune per-app DPI scale (+/- 5%)
 * without leaving the app if any screen or button looks cramped.
 */
class FloatingControlOverlay(
    private val context: Context,
    private val onTogglePause: () -> Unit,
    private val onAdjustDpi: (deltaPercent: Int) -> Unit,
    private val onRotateToggle: () -> Unit
) {

    companion object {
        private const val TAG = "FullStage.FloatingPill"
    }

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootContainer: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isExpanded = false

    private var lastPaused = false
    private var lastDpiPercent = 100
    private var lastShizukuReady = false

    fun showOrUpdate(
        isPaused: Boolean,
        dpiScalePercent: Int,
        shizukuReady: Boolean
    ) {
        if (!Settings.canDrawOverlays(context)) return

        lastPaused = isPaused
        lastDpiPercent = dpiScalePercent
        lastShizukuReady = shizukuReady

        mainHandler.post {
            try {
                if (rootContainer == null) {
                    attachView()
                }
                rebuildContents()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed updating floating control overlay", t)
            }
        }
    }

    fun hide() {
        mainHandler.post {
            val view = rootContainer ?: return@post
            try {
                windowManager.removeViewImmediate(view)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed removing floating pill", t)
            } finally {
                rootContainer = null
                layoutParams = null
                isExpanded = false
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachView() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(120)
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#FF111827"))
                setStroke(dp(1), Color.parseColor("#FF3B82F6"))
            }
        }

        // Allow dragging the pill along the screen edge
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false

        container.setOnTouchListener { _, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragging = false
                    false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchX - event.rawX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > dp(4) || abs(dy) > dp(4)) {
                        dragging = true
                        lp.x = (initialX + dx).coerceAtLeast(0)
                        lp.y = (initialY + dy).coerceAtLeast(dp(24))
                        runCatching { windowManager.updateViewLayout(container, lp) }
                    }
                    dragging
                }

                else -> dragging
            }
        }

        windowManager.addView(container, params)
        rootContainer = container
        layoutParams = params
    }

    private fun rebuildContents() {
        val container = rootContainer ?: return
        container.removeAllViews()

        if (!isExpanded) {
            val badgeText = when {
                lastPaused -> "FS ⏸"
                lastDpiPercent == 100 -> "FS ↻"
                else -> "FS ${lastDpiPercent}%"
            }
            val pill = makeChip(
                text = badgeText,
                textColor = if (lastPaused) Color.parseColor("#FBBF24") else Color.parseColor("#93C5FD")
            ) {
                isExpanded = true
                rebuildContents()
            }
            container.addView(pill)
            return
        }

        // 1-tap Rotate button (Landscape <-> Portrait)
        if (lastShizukuReady) {
            container.addView(
                makeChip(text = "↻ Rotate", textColor = Color.parseColor("#93C5FD")) {
                    onRotateToggle()
                }
            )
            container.addView(makeDivider())
        }

        // Pause / Resume button
        val pauseBtn = makeChip(
            text = if (lastPaused) "Resume" else "Pause",
            textColor = if (lastPaused) Color.parseColor("#34D399") else Color.parseColor("#FBBF24")
        ) {
            onTogglePause()
        }
        container.addView(pauseBtn)

        // DPI - / + controls (available when Shizuku is active)
        if (lastShizukuReady) {
            container.addView(makeDivider())
            container.addView(
                makeChip(text = "A-", textColor = Color.WHITE) {
                    onAdjustDpi(-5)
                }
            )
            container.addView(
                TextView(context).apply {
                    text = "${lastDpiPercent}%"
                    setTextColor(Color.parseColor("#93C5FD"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                }
            )
            container.addView(
                makeChip(text = "A+", textColor = Color.WHITE) {
                    onAdjustDpi(+5)
                }
            )
        }

        container.addView(makeDivider())
        container.addView(
            makeChip(text = "×", textColor = Color.parseColor("#9CA3AF")) {
                isExpanded = false
                rebuildContents()
            }
        )
    }

    private fun makeChip(
        text: String,
        textColor: Int,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun makeDivider(): View {
        return View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(16)).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            setBackgroundColor(Color.parseColor("#33FFFFFF"))
        }
    }
}
