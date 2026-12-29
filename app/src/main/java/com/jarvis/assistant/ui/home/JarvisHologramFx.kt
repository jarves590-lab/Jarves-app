package com.jarvis.assistant.ui.home

import android.content.Context
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.jarvis.assistant.ui.orb.OrbState

/**
 * Cinema-grade JARVIS holographic color tokens.
 */
object HologramPalette {
    val VoidObsidian = Color(0xFF050814)      // Deep Midnight Obsidian
    val DeepCore = Color(0xFF0A1128)          // Subtle radial nebula core
    val GlassSurface = Color(0x8C0F172A)      // rgba(15,23,42,0.55) frosted glass
    val GlassBorderSubtle = Color(0x2494A3B8) // rgba(148,163,184,0.14) hairline

    // Anatomical neural engine accents
    val MemorySapphire = Color(0xFF0EA5E9)    // Chest / Core
    val SkillsEmerald = Color(0xFF10B981)     // Arms / Reach
    val SoulViolet = Color(0xFF8B5CF6)        // Crown / Head (start)
    val SoulCyan = Color(0xFF00F0FF)          // Electric Cyan (AI Active / Logic)
    val SystemIceWhite = Color(0xFFE2E8F0)    // Spine / Base
    val ExecutingAmber = Color(0xFFF59E0B)    // Amber-Gold action flash

    // CTA & Persona accents
    val CtaCyan = Color(0xFF00B4FF)
    val CtaViolet = Color(0xFF7C3AED)
    val CtaMagenta = Color(0xFFC800FF)
    val FemalePearl = Color(0xFFE879F9)
    val MaleIndigo = Color(0xFF6366F1)

    val TextPrimary = Color(0xFFF8FAFC)
    val TextMuted = Color(0xFF94A3B8)
}

/**
 * Centralized motion & timing tokens for consistent 60fps spatial choreography.
 */
object JarvisMotionTokens {
    const val MICRO_MS = 180
    const val PANEL_MS = 380
    const val DISSOLVE_IN_MS = 680
    const val DISSOLVE_OUT_MS = 560
    const val STAGGER_STEP_MS = 48
    const val AMBIENT_RING_MS = 22_000
    const val DOT_PULSE_MS = 1_200
}

/**
 * Adaptive rendering quality tier to guarantee 60fps across flagship and battery-saver devices.
 */
enum class VisualQualityTier(
    val particleCount: Int,
    val enableAgslShader: Boolean,
    val enableWaveformBars: Boolean
) {
    HIGH(particleCount = 24, enableAgslShader = true, enableWaveformBars = true),
    BALANCED(particleCount = 14, enableAgslShader = true, enableWaveformBars = true),
    LOW_BATTERY(particleCount = 0, enableAgslShader = false, enableWaveformBars = false)
}

@Composable
fun rememberVisualQualityTier(reducedMotion: Boolean): VisualQualityTier {
    val context = LocalContext.current
    return remember(context, reducedMotion) {
        if (reducedMotion) return@remember VisualQualityTier.LOW_BATTERY
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        when {
            pm?.isPowerSaveMode == true -> VisualQualityTier.LOW_BATTERY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> VisualQualityTier.HIGH
            else -> VisualQualityTier.BALANCED
        }
    }
}

/**
 * Automatic circadian night luminance multiplier (softens neon glow late at night: 22:00–06:00).
 */
@Composable
fun rememberCircadianGlowScale(): Float {
    return remember {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        if (hour >= 22 || hour < 6) 0.72f else 1.0f
    }
}

/**
 * Respects OS accessibility reduced-motion settings (ANIMATOR_DURATION_SCALE == 0).
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        }.getOrDefault(false)
    }
}

/**
 * Reactive UI choreography state driving the living hologram, pathways, and shader uniforms.
 */
sealed class JarvisState {
    data object Standby : JarvisState()
    data class Listening(val amplitude: Float) : JarvisState()
    data object Thinking : JarvisState()
    data class Speaking(val amplitude: Float) : JarvisState()
    data object ExecutingSkill : JarvisState()

    companion object {
        fun from(orbState: OrbState, audioLevel: Float, executingSkill: Boolean = false): JarvisState = when {
            executingSkill -> ExecutingSkill
            orbState == OrbState.LISTENING -> Listening(audioLevel.coerceIn(0f, 1f))
            orbState == OrbState.THINKING -> Thinking
            orbState == OrbState.SPEAKING -> Speaking(audioLevel.coerceIn(0f, 1f))
            else -> Standby
        }
    }
}

@Immutable
data class ParallaxOffset(val x: Float = 0f, val y: Float = 0f)

/**
 * Low-pass filtered gyroscope / gravity parallax sensor hook with automatic lifecycle cleanup.
 * Returns normalized offsets in [-1f, 1f] so holographic layers shift at distinct depths.
 */
@Composable
fun rememberGyroParallax(): State<ParallaxOffset> {
    val context = LocalContext.current
    val state = remember { mutableStateOf(ParallaxOffset()) }

    DisposableEffect(context) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        if (sensorManager == null || sensor == null) {
            return@DisposableEffect onDispose {}
        }

        var smoothX = 0f
        var smoothY = 0f
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val targetX = (-event.values[0] / 5.5f).coerceIn(-1f, 1f)
                val targetY = ((event.values[1] - 4.5f) / 6.5f).coerceIn(-1f, 1f)
                smoothX += (targetX - smoothX) * 0.08f
                smoothY += (targetY - smoothY) * 0.08f
                state.value = ParallaxOffset(smoothX, smoothY)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        onDispose {
            sensorManager.unregisterListener(listener)
        }
    }

    return state
}

/**
 * Precomputed micro-particle seed floating softly inside the holographic avatar cylinder.
 */
@Immutable
data class HoloParticle(
    val xFrac: Float,
    val yFrac: Float,
    val speed: Float,
    val sizeDp: Float,
    val phase: Float
)

fun generateHoloParticles(count: Int = 26): List<HoloParticle> {
    val out = ArrayList<HoloParticle>(count)
    for (i in 0 until count) {
        val f = (i * 0.6180339f) % 1f
        val g = ((i * 0.3819660f) + 0.17f) % 1f
        out.add(
            HoloParticle(
                xFrac = 0.18f + f * 0.64f,
                yFrac = g,
                speed = 0.06f + (i % 5) * 0.025f,
                sizeDp = 1.0f + (i % 3) * 0.7f,
                phase = i * 0.7f
            )
        )
    }
    return out
}

/**
 * AGSL RuntimeShader (Android 13+ / API 33) providing volumetric translucent scanlines,
 * subtle chromatic aberration micro-flicker, and Fresnel rim-glow modulation.
 */
object HologramShader {
    private const val AGSL_SOURCE = """
        uniform shader contents;
        uniform float2 resolution;
        uniform float time;
        uniform float scanSpeed;
        uniform float aberration;

        half4 main(float2 fragCoord) {
            float2 uv = fragCoord / max(resolution, float2(1.0));
            // Subtle RGB split micro-flicker on active state transitions
            float shift = aberration * 3.0;
            half r = contents.eval(fragCoord + float2(shift, 0.0)).r;
            half g = contents.eval(fragCoord).g;
            half b = contents.eval(fragCoord - float2(shift, 0.0)).b;
            half a = contents.eval(fragCoord).a;

            // Volumetric moving horizontal scanlines
            float scan = 0.90 + 0.10 * sin((uv.y * 190.0) - (time * scanSpeed));
            // Faint vertical sweep highlight beam
            float sweep = smoothstep(0.08, 0.0, abs(fract(uv.y - time * 0.14) - 0.5));
            half3 color = half3(r, g, b) * scan + half3(0.06, 0.22, 0.34) * sweep * 0.35;
            return half4(color, a);
        }
    """

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun buildRenderEffect(
        widthPx: Float,
        heightPx: Float,
        timeSec: Float,
        scanSpeed: Float,
        aberration: Float
    ): RenderEffect {
        val shader = RuntimeShader(AGSL_SOURCE)
        shader.setFloatUniform("resolution", widthPx.coerceAtLeast(1f), heightPx.coerceAtLeast(1f))
        shader.setFloatUniform("time", timeSec)
        shader.setFloatUniform("scanSpeed", scanSpeed)
        shader.setFloatUniform("aberration", aberration)
        return RenderEffect.createRuntimeShaderEffect(shader, "contents")
    }
}

/**
 * Evaluates a point along a cubic Bezier curve for traveling data-packets & synaptic sparks.
 */
fun cubicBezierPoint(
    p0: Offset,
    p1: Offset,
    p2: Offset,
    p3: Offset,
    t: Float
): Offset {
    val u = 1f - t
    val tt = t * t
    val uu = u * u
    val uuu = uu * u
    val ttt = tt * t
    return Offset(
        x = uuu * p0.x + 3f * uu * t * p1.x + 3f * u * tt * p2.x + ttt * p3.x,
        y = uuu * p0.y + 3f * uu * t * p1.y + 3f * u * tt * p2.y + ttt * p3.y
    )
}
