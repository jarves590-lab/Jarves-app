package com.jarvis.assistant.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Minimal dot-only visual overlay drawn by JarvisAccessibilityService
 * (TYPE_ACCESSIBILITY_OVERLAY requires no extra permission) showing exactly where
 * Jarvis clicks, types, or scrolls using a clean glowing dot + subtle ripple ring.
 */
class ActionOverlay(private val service: AccessibilityService) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var overlayView: DotView? = null
    private var attached = false
    private val hideRunnable = Runnable { detachOverlay() }

    fun showTap(bounds: Rect, label: String, longPress: Boolean = false) {
        val color = if (longPress) Color.rgb(255, 193, 7) else Color.rgb(0, 229, 255)
        showDotAt(bounds.exactCenterX(), bounds.exactCenterY(), color, label)
    }

    fun showType(bounds: Rect, label: String) {
        showDotAt(bounds.exactCenterX(), bounds.exactCenterY(), Color.rgb(105, 240, 174), label)
    }

    fun showScroll(direction: String) {
        // Subtle indicator dot near center for scroll actions.
        val metrics = service.resources.displayMetrics
        showDotAt(metrics.widthPixels * 0.5f, metrics.heightPixels * 0.5f, Color.rgb(179, 136, 255), "scroll: $direction")
    }

    fun showAction(caption: String, accentColor: Int = Color.rgb(0, 229, 255)) {
        val metrics = service.resources.displayMetrics
        showDotAt(metrics.widthPixels * 0.5f, metrics.heightPixels * 0.10f, accentColor, caption)
    }

    fun clear() {
        mainHandler.post {
            mainHandler.removeCallbacks(hideRunnable)
            detachOverlay()
        }
    }

    private fun showDotAt(cx: Float, cy: Float, color: Int, @Suppress("UNUSED_PARAMETER") label: String = "") {
        if (cx <= 0f && cy <= 0f) return
        mainHandler.post {
            mainHandler.removeCallbacks(hideRunnable)
            val view = ensureAttached() ?: return@post
            view.update(cx, cy, color)
            mainHandler.postDelayed(hideRunnable, SHOW_DURATION_MS)
        }
    }

    private fun ensureAttached(): DotView? {
        if (attached && overlayView != null) return overlayView
        val view = DotView(service)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        return runCatching {
            windowManager.addView(view, params)
            overlayView = view
            attached = true
            view
        }.getOrNull()
    }

    private fun detachOverlay() {
        val view = overlayView ?: return
        if (attached) {
            runCatching { windowManager.removeView(view) }
        }
        attached = false
        overlayView = null
    }

    private class DotView(context: Context) : View(context) {
        private var cx: Float = 0f
        private var cy: Float = 0f
        private var accentColor: Int = Color.rgb(0, 229, 255)
        private var startTimeMs: Long = 0L

        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
        }

        fun update(x: Float, y: Float, color: Int) {
            cx = x
            cy = y
            accentColor = color
            startTimeMs = System.currentTimeMillis()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (cx <= 0f && cy <= 0f) return
            val elapsed = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
            val progress = (elapsed.toFloat() / SHOW_DURATION_MS.toFloat()).coerceIn(0f, 1f)
            val fade = (1f - progress).coerceIn(0f, 1f)

            val r = Color.red(accentColor)
            val g = Color.green(accentColor)
            val b = Color.blue(accentColor)

            // Expanding ripple ring + crisp solid dot only.
            val ringRadius = 18f + 36f * progress
            ringPaint.color = Color.argb((220 * fade).toInt(), r, g, b)
            canvas.drawCircle(cx, cy, ringRadius, ringPaint)

            dotPaint.color = Color.argb((240 * fade).toInt(), r, g, b)
            canvas.drawCircle(cx, cy, 13f, dotPaint)

            if (progress < 1f) {
                postInvalidateOnAnimation()
            }
        }
    }

    companion object {
        private const val SHOW_DURATION_MS = 750L
    }
}
