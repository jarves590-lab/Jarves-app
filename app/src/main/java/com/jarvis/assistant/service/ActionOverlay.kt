package com.jarvis.assistant.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Lightweight, non-touchable visual overlay drawn by JarvisAccessibilityService
 * (TYPE_ACCESSIBILITY_OVERLAY requires no extra "draw over other apps" permission)
 * so the user can clearly see every tap, type, and scroll Jarvis performs on screen.
 */
class ActionOverlay(private val service: AccessibilityService) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var overlayView: HighlightView? = null
    private var attached = false
    private val hideRunnable = Runnable { detachOverlay() }

    fun showTap(bounds: Rect, label: String, longPress: Boolean = false) {
        val shortLabel = label.take(28).ifBlank { "element" }
        val caption = if (longPress) "hold: $shortLabel" else "tap: $shortLabel"
        show(
            mode = Mode.TAP,
            bounds = Rect(bounds),
            caption = caption,
            accentColor = if (longPress) Color.rgb(255, 193, 7) else Color.rgb(0, 229, 255)
        )
    }

    fun showType(bounds: Rect, label: String) {
        val shortLabel = label.take(28).ifBlank { "input" }
        // Never display the typed text itself — only the field label.
        show(
            mode = Mode.TYPE,
            bounds = Rect(bounds),
            caption = "type: $shortLabel",
            accentColor = Color.rgb(105, 240, 174)
        )
    }

    fun showScroll(direction: String) {
        show(
            mode = Mode.SCROLL,
            bounds = Rect(),
            caption = "scroll $direction",
            accentColor = Color.rgb(179, 136, 255)
        )
    }

    /**
     * Shows a crisp floating status pill at the top of the screen for any non-element command
     * (open_app, create_file, call_contact, set_alarm, media_control, press_key, etc.).
     */
    fun showAction(caption: String, accentColor: Int = Color.rgb(0, 229, 255)) {
        val cleaned = caption.replace('\n', ' ').trim().take(42)
        if (cleaned.isEmpty()) return
        show(
            mode = Mode.SCROLL,
            bounds = Rect(),
            caption = cleaned,
            accentColor = accentColor
        )
    }

    fun clear() {
        mainHandler.post {
            mainHandler.removeCallbacks(hideRunnable)
            detachOverlay()
        }
    }

    private fun show(mode: Mode, bounds: Rect, caption: String, accentColor: Int) {
        mainHandler.post {
            mainHandler.removeCallbacks(hideRunnable)
            val view = ensureAttached() ?: return@post
            view.update(mode, bounds, caption, accentColor)
            mainHandler.postDelayed(hideRunnable, SHOW_DURATION_MS)
        }
    }

    private fun ensureAttached(): HighlightView? {
        if (attached && overlayView != null) return overlayView
        val view = HighlightView(service)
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

    private enum class Mode { TAP, TYPE, SCROLL }

    private class HighlightView(context: Context) : View(context) {
        private var mode: Mode = Mode.TAP
        private var targetBounds = Rect()
        private var caption: String = ""
        private var accentColor: Int = Color.rgb(0, 229, 255)
        private var startTimeMs: Long = 0L

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 14, 16, 20)
            style = Paint.Style.FILL
        }
        private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 34f
        }

        private val rectF = RectF()
        private val pillRect = RectF()

        fun update(newMode: Mode, bounds: Rect, newCaption: String, newAccent: Int) {
            mode = newMode
            targetBounds.set(bounds)
            caption = newCaption
            accentColor = newAccent
            startTimeMs = System.currentTimeMillis()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val elapsed = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
            val progress = (elapsed.toFloat() / SHOW_DURATION_MS.toFloat()).coerceIn(0f, 1f)
            val fade = if (progress > 0.65f) {
                (1f - (progress - 0.65f) / 0.35f).coerceIn(0f, 1f)
            } else {
                1f
            }

            val r = Color.red(accentColor)
            val g = Color.green(accentColor)
            val b = Color.blue(accentColor)

            if (mode == Mode.TAP || mode == Mode.TYPE) {
                if (!targetBounds.isEmpty) {
                    val pad = 8f
                    rectF.set(
                        targetBounds.left - pad,
                        targetBounds.top - pad,
                        targetBounds.right + pad,
                        targetBounds.bottom + pad
                    )
                    boxPaint.color = Color.argb((210 * fade).toInt(), r, g, b)
                    canvas.drawRoundRect(rectF, 18f, 18f, boxPaint)

                    fillPaint.color = Color.argb((42 * fade).toInt(), r, g, b)
                    canvas.drawRoundRect(rectF, 18f, 18f, fillPaint)

                    if (mode == Mode.TAP) {
                        val cx = targetBounds.exactCenterX()
                        val cy = targetBounds.exactCenterY()
                        val pulseRadius = 26f + 42f * progress
                        ringPaint.color = Color.argb((220 * (1f - progress)).toInt(), r, g, b)
                        canvas.drawCircle(cx, cy, pulseRadius, ringPaint)

                        fillPaint.color = Color.argb((230 * fade).toInt(), r, g, b)
                        canvas.drawCircle(cx, cy, 12f, fillPaint)
                    }
                }
            }

            // Draw compact status pill near top-center (or just above target) so user sees the action clearly.
            if (caption.isNotEmpty()) {
                val textW = textPaint.measureText(caption)
                val padH = 26f
                val padV = 14f
                val pillW = textW + padH * 2
                val pillH = 34f + padV * 2

                val centerX = width / 2f
                val pillTop = if ((mode == Mode.TAP || mode == Mode.TYPE) && targetBounds.top > 240) {
                    (targetBounds.top - pillH - 28f).coerceAtLeast(120f)
                } else {
                    140f
                }
                pillRect.set(centerX - pillW / 2f, pillTop, centerX + pillW / 2f, pillTop + pillH)

                pillBgPaint.color = Color.argb((225 * fade).toInt(), 14, 16, 20)
                pillBorderPaint.color = Color.argb((220 * fade).toInt(), r, g, b)
                textPaint.color = Color.argb((255 * fade).toInt(), 255, 255, 255)

                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)
                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBorderPaint)
                val baseline = pillRect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(caption, pillRect.left + padH, baseline, textPaint)
            }

            if (progress < 1f) {
                postInvalidateOnAnimation()
            }
        }
    }

    companion object {
        private const val SHOW_DURATION_MS = 950L
    }
}
