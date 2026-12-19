package com.jarvis.assistant.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Small floating mini-orb popup anchored near the top-center of the screen while
 * Jarvis is thinking or executing a command. Mirrors the Home screen Fibonacci dot-sphere.
 * Uses TYPE_ACCESSIBILITY_OVERLAY so no extra "draw over other apps" permission is needed.
 */
class StatusOrbOverlay(private val service: AccessibilityService) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var orbView: MiniOrbView? = null
    private var attached = false

    fun setVisible(visible: Boolean, isWorking: Boolean = false) {
        mainHandler.post {
            if (visible) {
                val view = ensureAttached() ?: return@post
                view.setWorkingMode(isWorking)
            } else {
                detach()
            }
        }
    }

    fun clear() {
        mainHandler.post { detach() }
    }

    private fun ensureAttached(): MiniOrbView? {
        if (attached && orbView != null) return orbView
        val density = service.resources.displayMetrics.density
        val sizePx = (50f * density).toInt()
        val topMarginPx = (36f * density).toInt()

        val view = MiniOrbView(service)
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topMarginPx
        }
        return runCatching {
            windowManager.addView(view, params)
            orbView = view
            attached = true
            view
        }.getOrNull()
    }

    private fun detach() {
        val view = orbView ?: return
        if (attached) {
            runCatching { windowManager.removeView(view) }
        }
        attached = false
        orbView = null
    }

    private class MiniOrbView(context: Context) : View(context) {

        private data class Vec3(val x: Float, val y: Float, val z: Float)

        private val points: List<Vec3> = buildFibonacciSphere(48)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 10, 12, 16)
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(120, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private var angle = 0f
        private var working = false
        private var lastFrameMs = System.currentTimeMillis()

        fun setWorkingMode(isWorking: Boolean) {
            working = isWorking
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = System.currentTimeMillis()
            val dt = ((now - lastFrameMs).coerceIn(1L, 60L)) / 1000f
            lastFrameMs = now

            val speed = if (working) 2.4f else 1.15f
            angle += speed * dt

            val cx = width / 2f
            val cy = height / 2f
            val bgRadius = (minOf(width, height) / 2f) - 2f
            val orbRadius = bgRadius * 0.72f

            canvas.drawCircle(cx, cy, bgRadius, bgPaint)
            canvas.drawCircle(cx, cy, bgRadius, borderPaint)

            val cosY = cos(angle)
            val sinY = sin(angle)
            val tilt = 0.35f
            val cosX = cos(tilt)
            val sinX = sin(tilt)
            val pulse = 1f + 0.08f * sin(angle * 2.5f)

            for (p in points) {
                // Rotate around Y axis
                val x1 = p.x * cosY + p.z * sinY
                val z1 = -p.x * sinY + p.z * cosY
                // Slight X tilt for 3D depth
                val y2 = p.y * cosX - z1 * sinX
                val z2 = p.y * sinX + z1 * cosX

                val depth = ((z2 + 1f) * 0.5f).coerceIn(0f, 1f)
                val sx = cx + x1 * orbRadius * pulse
                val sy = cy + y2 * orbRadius * pulse
                val dotRadius = 1.6f + depth * 2.4f
                val alpha = (65 + (190 * depth)).toInt().coerceIn(40, 255)

                dotPaint.color = if (working) {
                    // Subtle crisp white-cyan glow while actively thinking/working.
                    Color.argb(alpha, (180 + (75 * depth)).toInt(), (235 + (20 * depth)).toInt(), 255)
                } else {
                    Color.argb(alpha, 255, 255, 255)
                }
                canvas.drawCircle(sx, sy, dotRadius, dotPaint)
            }

            postInvalidateOnAnimation()
        }

        private fun buildFibonacciSphere(count: Int): List<Vec3> {
            val goldenAngle = PI * (3.0 - sqrt(5.0))
            return List(count) { i ->
                val y = 1.0 - (i.toDouble() / (count - 1).coerceAtLeast(1)) * 2.0
                val r = sqrt((1.0 - y * y).coerceAtLeast(0.0))
                val theta = goldenAngle * i
                Vec3(
                    x = (cos(theta) * r).toFloat(),
                    y = y.toFloat(),
                    z = (sin(theta) * r).toFloat()
                )
            }
        }
    }
}
