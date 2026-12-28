package com.jarvis.assistant.ui.orb

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.ui.theme.LocalJarvisPalette
import kotlin.math.PI
import kotlin.math.sin

/**
 * Native Jetpack Compose Canvas 3D Fibonacci dot-sphere orb.
 */
@Composable
fun JarvisOrb(
    state: OrbState,
    audioLevel: Float,
    pulseEnabled: Boolean = true,
    size: Dp = 260.dp,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val palette = LocalJarvisPalette.current
    val sphere = remember { FibonacciSphere() }

    val currentState by rememberUpdatedState(state)
    val currentAudio by rememberUpdatedState(audioLevel.coerceIn(0f, 1f))
    val currentPulse by rememberUpdatedState(pulseEnabled)

    var angleY by remember { mutableFloatStateOf(0f) }
    var angleX by remember { mutableFloatStateOf(0.22f) }
    var smoothedAudio by remember { mutableFloatStateOf(0f) }
    var radiusScale by remember { mutableFloatStateOf(1f) }
    var dotScale by remember { mutableFloatStateOf(1f) }
    var orbAlpha by remember { mutableFloatStateOf(0.42f) }
    var elapsedTime by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos == 0L) {
                    lastNanos = frameNanos
                    return@withFrameNanos
                }
                val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastNanos = frameNanos
                elapsedTime += dt

                // Smoothly damp audio and state parameters.
                val audioDamp = (1f - kotlin.math.exp(-14f * dt))
                smoothedAudio += (currentAudio - smoothedAudio) * audioDamp

                val activePulse = if (currentPulse) 1f else 0f
                val targetSpeedY: Float
                val targetRadiusScale: Float
                val targetDotScale: Float
                val targetAlpha: Float

                when (currentState) {
                    OrbState.STANDBY -> {
                        val breath = sin(elapsedTime * 1.6f) * 0.025f * activePulse
                        targetSpeedY = 0.22f
                        targetRadiusScale = 1f + breath
                        targetDotScale = 1f
                        targetAlpha = 0.42f
                    }
                    OrbState.LISTENING -> {
                        val spread = smoothedAudio * 0.24f * activePulse
                        targetSpeedY = 0.55f + smoothedAudio * 0.35f
                        targetRadiusScale = 1.03f + spread
                        targetDotScale = 1.0f + smoothedAudio * 0.18f * activePulse
                        targetAlpha = 0.92f
                    }
                    OrbState.THINKING -> {
                        val subtle = sin(elapsedTime * 4.5f) * 0.03f * activePulse
                        targetSpeedY = 1.65f
                        targetRadiusScale = 0.94f + subtle
                        targetDotScale = 0.72f
                        targetAlpha = 0.85f
                    }
                    OrbState.SPEAKING -> {
                        val pulse = smoothedAudio * 0.34f * activePulse
                        targetSpeedY = 0.75f + smoothedAudio * 0.45f
                        targetRadiusScale = 1.04f + pulse
                        targetDotScale = 1.0f + smoothedAudio * 0.55f * activePulse
                        targetAlpha = 1.0f
                    }
                }

                val paramDamp = 1f - kotlin.math.exp(-8f * dt)
                radiusScale += (targetRadiusScale - radiusScale) * paramDamp
                dotScale += (targetDotScale - dotScale) * paramDamp
                orbAlpha += (targetAlpha - orbAlpha) * paramDamp

                angleY = (angleY + targetSpeedY * dt) % (2f * PI.toFloat())
                angleX = 0.22f + sin(elapsedTime * 0.4f) * 0.08f
            }
        }
    }

    val tapModifier = if (onClick != null) {
        Modifier.pointerInput(onClick) {
            detectTapGestures(onTap = { onClick() })
        }
    } else {
        Modifier
    }

    Canvas(
        modifier = modifier
            .size(size)
            .then(tapModifier)
    ) {
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val baseRadius = (this.size.minDimension * 0.33f) * radiusScale
        val baseDotPx = this.size.minDimension * 0.0068f * dotScale

        val projected = ArrayList<FibonacciSphere.ProjectedPoint>(sphere.points.size)
        for (p in sphere.points) {
            projected.add(sphere.project(p, angleY, angleX, baseRadius, cx, cy))
        }
        projected.sortBy { it.depth }

        for (pt in projected) {
            // Normalize depth (-1..+1) -> (0..1) so front dots are larger and brighter.
            val depthNorm = ((pt.depth + 1f) * 0.5f).coerceIn(0f, 1f)
            val radius = baseDotPx * (0.45f + 0.85f * depthNorm) * pt.perspective
            val alpha = ((0.18f + 0.82f * depthNorm) * orbAlpha).coerceIn(0.05f, 1f)
            // --- FULL SPECTRUM RGB GRADIENT ---
            // Hue cycles 0-360 over time + depth → includes ALL colors (red, orange, yellow, green, cyan, blue, violet, magenta)
            val hue = ((elapsedTime * 0.14f + depthNorm * 0.45f) % 1f) * 360f
            val sat = 0.5f + 0.5f * depthNorm
            val value = 0.6f + 0.4f * depthNorm
            val rgbColor = Color.hsv(hue, sat, value, alpha)
            drawCircle(
                color = rgbColor,
                radius = radius,
                center = Offset(pt.screenX, pt.screenY)
            )
        }
    }
}
