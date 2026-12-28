package com.jarvis.assistant.ui.home

import android.content.Context
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.assistant.R
import com.jarvis.assistant.ui.orb.OrbState
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private enum class ModuleIcon { MEMORY, SKILLS, SOUL, SYSTEM }

/**
 * Cinema-grade living holographic JARVIS neural dashboard:
 * - Deep void obsidian (#03060E) canvas with gyroscope parallax depth grid & star-field
 * - Anatomical Bezier filament pathways with live traveling data-packets & synaptic sparks
 * - AGSL RuntimeShader volumetric scanlines & subtle chromatic aberration (API 33+, Canvas fallback)
 * - Voice-reactive concentric ripples in LISTENING mode & harmonic breathing in STANDBY
 * - Female / Male holographic avatars with chromatic palette morph + harmonic ripple transition
 * - Frosted glass module cards with monospace micro-telemetry & tactile haptic feedback
 * - Clean Neural Memory card -> interactive 3D Neural Brain
 * - Floating cyan-to-magenta "Start talking" primary CTA button
 */
@Composable
fun HomeScreen(
    orbState: OrbState,
    audioLevel: Float,
    hasApiKey: Boolean,
    transientError: String?,
    onOrbTap: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenMemory: () -> Unit = onOpenSettings,
    onOpenSkills: () -> Unit = onOpenSettings,
    onOpenSoul: () -> Unit = onOpenSettings
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val uiPrefs = remember { context.getSharedPreferences("jarvis_ui", Context.MODE_PRIVATE) }
    var isMaleAvatar by remember { mutableStateOf(uiPrefs.getBoolean("avatar_is_male", false)) }
    var showPersonaChip by remember { mutableStateOf(false) }
    val rippleProgress = remember { Animatable(1f) }
    var firstRender by remember { mutableStateOf(true) }

    val jarvisState = remember(orbState, audioLevel) { JarvisState.from(orbState, audioLevel) }
    val parallax by rememberGyroParallax()
    val particles = remember { generateHoloParticles(24) }

    // Monotonic clock (seconds) driving 60fps+ shader uniforms, packets, sparks & particles
    var animTimeSec by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var startNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (startNanos == 0L) startNanos = now
                animTimeSec = ((now - startNanos) / 1_000_000_000.0).toFloat()
            }
        }
    }

    // Chromatic palette morph matching the active voice persona
    val personaAccent by animateColorAsState(
        targetValue = if (isMaleAvatar) HologramPalette.MaleIndigo else HologramPalette.SoulCyan,
        animationSpec = tween(durationMillis = 600, easing = FastOutSlowInEasing),
        label = "persona_accent_morph"
    )
    val personaSecondary by animateColorAsState(
        targetValue = if (isMaleAvatar) HologramPalette.MemorySapphire else HologramPalette.FemalePearl,
        animationSpec = tween(durationMillis = 600, easing = FastOutSlowInEasing),
        label = "persona_secondary_morph"
    )

    // Trigger ripple + brief chromatic split + auto-dismissing status chip on persona switch
    LaunchedEffect(isMaleAvatar) {
        if (firstRender) {
            firstRender = false
            return@LaunchedEffect
        }
        showPersonaChip = true
        rippleProgress.snapTo(0f)
        rippleProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 650, easing = FastOutSlowInEasing)
        )
        delay(1900L)
        showPersonaChip = false
    }

    val statusText = when {
        !transientError.isNullOrBlank() -> transientError.uppercase()
        !hasApiKey -> "ADD API KEY IN SETTINGS"
        else -> orbState.statusLabel().uppercase()
    }

    val ctaLabel = when (jarvisState) {
        is JarvisState.Standby -> "Start talking"
        is JarvisState.Listening -> "Listening…"
        is JarvisState.Thinking -> "Thinking…"
        is JarvisState.Speaking -> "Speaking…"
        is JarvisState.ExecutingSkill -> "Executing…"
    }

    val infiniteTransition = rememberInfiniteTransition(label = "jarvis_holo_anim")
    val ringRotation by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 22000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "hud_ring_rotation"
    )
    val dotPulse by infiniteTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "status_dot_pulse"
    )

    // Harmonic breathing scale in STANDBY + voice-reactive scale during LISTENING/SPEAKING
    val breathing = 1f + sin(animTimeSec * 1.9f) * 0.014f
    val avatarScale = breathing + (audioLevel.coerceIn(0f, 1f) * 0.055f)
    val scanSpeed = when (jarvisState) {
        is JarvisState.Thinking, is JarvisState.ExecutingSkill -> 10.5f
        is JarvisState.Listening, is JarvisState.Speaking -> 6.8f
        is JarvisState.Standby -> 3.6f
    }
    val aberrationAmount = if (rippleProgress.value < 0.85f) (1f - rippleProgress.value) * 1.1f else 0.06f

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF0A1426), HologramPalette.DeepCore, HologramPalette.VoidObsidian),
                    center = Offset(720f, 460f),
                    radius = 1250f
                )
            )
    ) {
        // Layer 1: Parallax spatial depth grid + star-field + ambient radial glows
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationX = parallax.x * 8f
                    translationY = parallax.y * 6f
                }
        ) {
            // Ultra-faint holographic perspective grid
            val step = 42.dp.toPx()
            var gx = 0f
            while (gx < size.width) {
                drawLine(
                    color = HologramPalette.MemorySapphire.copy(alpha = 0.035f),
                    start = Offset(gx, 0f),
                    end = Offset(gx, size.height),
                    strokeWidth = 0.6.dp.toPx()
                )
                gx += step
            }
            var gy = 0f
            while (gy < size.height) {
                drawLine(
                    color = HologramPalette.MemorySapphire.copy(alpha = 0.030f),
                    start = Offset(0f, gy),
                    end = Offset(size.width, gy),
                    strokeWidth = 0.6.dp.toPx()
                )
                gy += step
            }

            // Ambient radial glows
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(personaAccent.copy(alpha = 0.22f), Color.Transparent),
                    center = Offset(size.width * 0.74f, size.height * 0.29f),
                    radius = size.width * 0.56f
                ),
                radius = size.width * 0.56f,
                center = Offset(size.width * 0.74f, size.height * 0.29f)
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(HologramPalette.CtaCyan.copy(alpha = 0.14f), Color.Transparent),
                    center = Offset(size.width * 0.22f, size.height * 0.94f),
                    radius = size.width * 0.50f
                ),
                radius = size.width * 0.50f,
                center = Offset(size.width * 0.22f, size.height * 0.94f)
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(personaSecondary.copy(alpha = 0.18f), Color.Transparent),
                    center = Offset(size.width * 0.80f, size.height * 0.93f),
                    radius = size.width * 0.52f
                ),
                radius = size.width * 0.52f,
                center = Offset(size.width * 0.80f, size.height * 0.93f)
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // 1. Top Header Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "JARVIS",
                    style = TextStyle(
                        brush = Brush.horizontalGradient(
                            colors = listOf(HologramPalette.SoulCyan, Color(0xFF5B8CFF), HologramPalette.SoulViolet)
                        ),
                        fontFamily = FontFamily.SansSerif,
                        fontWeight = FontWeight.Medium,
                        fontSize = 21.sp,
                        letterSpacing = 5.sp
                    )
                )

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(HologramPalette.GlassSurface)
                        .border(0.75.dp, Color(0x4782AFFF), RoundedCornerShape(50))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenSettings()
                        }
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Settings",
                        color = HologramPalette.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // 2. Main Hero Section (Anatomical Bezier pathways + living hologram + 4 nodes)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(294.dp)
            ) {
                // Anatomical Bezier pathways with traveling data packets / synaptic sparks
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val startX = 146.dp.toPx()
                    val endX = size.width * 0.56f
                    // Anatomical anchors: MEMORY(chest), SKILLS(arms), SOUL(crown), SYSTEM(base)
                    val targetYs = listOf(
                        size.height * 0.44f, // MEMORY -> Chest/Core
                        size.height * 0.54f, // SKILLS -> Arms/Reach
                        size.height * 0.25f, // SOUL -> Crown/Head
                        size.height * 0.68f  // SYSTEM -> Spine/Base
                    )
                    val cardYs = listOf(
                        size.height * 0.135f,
                        size.height * 0.365f,
                        size.height * 0.595f,
                        size.height * 0.825f
                    )
                    val lineColors = listOf(
                        HologramPalette.MemorySapphire,
                        HologramPalette.SkillsEmerald,
                        HologramPalette.SoulViolet,
                        HologramPalette.SystemIceWhite
                    )

                    val packetSpeed = when (jarvisState) {
                        is JarvisState.Thinking -> 1.15f
                        is JarvisState.ExecutingSkill -> 1.45f
                        is JarvisState.Listening, is JarvisState.Speaking -> 0.72f
                        is JarvisState.Standby -> 0.34f
                    }

                    cardYs.forEachIndexed { idx, sy ->
                        val ty = targetYs[idx]
                        val p0 = Offset(startX, sy)
                        val p1 = Offset(startX + 30.dp.toPx(), sy)
                        val p2 = Offset(endX - 24.dp.toPx(), ty)
                        val p3 = Offset(endX, ty)

                        val path = Path().apply {
                            moveTo(p0.x, p0.y)
                            cubicTo(p1.x, p1.y, p2.x, p2.y, p3.x, p3.y)
                        }
                        val col = lineColors[idx]
                        val dim = if (jarvisState is JarvisState.ExecutingSkill && idx != 1) 0.42f else 1f

                        // Volumetric outer filament glow
                        drawPath(
                            path = path,
                            color = col.copy(alpha = 0.22f * dim),
                            style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
                        )
                        // Sharp inner optical fiber
                        drawPath(
                            path = path,
                            color = col.copy(alpha = 0.88f * dim),
                            style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)
                        )

                        // Traveling data packet / bi-directional synaptic spark
                        val forwardT = (animTimeSec * packetSpeed + idx * 0.27f) % 1f
                        val pkt = cubicBezierPoint(p0, p1, p2, p3, forwardT)
                        drawCircle(
                            color = col.copy(alpha = 0.45f * dim),
                            radius = 5.5.dp.toPx(),
                            center = pkt
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = 0.95f * dim),
                            radius = 2.0.dp.toPx(),
                            center = pkt
                        )

                        if (jarvisState is JarvisState.Thinking && (idx == 0 || idx == 2)) {
                            val reverseT = 1f - ((animTimeSec * packetSpeed * 1.2f + idx * 0.4f) % 1f)
                            val spark = cubicBezierPoint(p0, p1, p2, p3, reverseT)
                            drawCircle(
                                color = HologramPalette.SoulCyan.copy(alpha = 0.9f),
                                radius = 2.6.dp.toPx(),
                                center = spark
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left column: 4 frosted glass neural engine cards with micro-telemetry
                    Column(
                        modifier = Modifier
                            .width(148.dp)
                            .offset { IntOffset((parallax.x * -5f).roundToInt(), (parallax.y * -4f).roundToInt()) },
                        verticalArrangement = Arrangement.spacedBy(11.dp)
                    ) {
                        ModuleCard(
                            label = "MEMORY",
                            telemetry = "MEM: ACTIVE",
                            accent = HologramPalette.MemorySapphire,
                            icon = ModuleIcon.MEMORY,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenMemory()
                            }
                        )
                        ModuleCard(
                            label = "SKILLS",
                            telemetry = "ARMED",
                            accent = HologramPalette.SkillsEmerald,
                            icon = ModuleIcon.SKILLS,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenSkills()
                            }
                        )
                        ModuleCard(
                            label = "SOUL",
                            telemetry = "SYNC 99%",
                            accent = HologramPalette.SoulViolet,
                            icon = ModuleIcon.SOUL,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenSoul()
                            }
                        )
                        ModuleCard(
                            label = "SYSTEM",
                            telemetry = "BASE OK",
                            accent = HologramPalette.SystemIceWhite,
                            icon = ModuleIcon.SYSTEM,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenSettings()
                            }
                        )
                    }

                    // Right side: Living Holographic AI Avatar + HUD rings + AGSL Shader + Female/Male switch
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.offset {
                            IntOffset((parallax.x * 12f).roundToInt(), (parallax.y * 8f).roundToInt())
                        }
                    ) {
                        Box(
                            modifier = Modifier
                                .size(182.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onOrbTap()
                                    }
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            // Outer & inner HUD rings + voice-reactive concentric ripples + harmonic switch ripple
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val outerRadius = size.minDimension * 0.48f
                                val innerRadius = size.minDimension * 0.41f
                                val center = Offset(size.width / 2f, size.height / 2f)

                                // Voice-reactive concentric ripples during LISTENING / SPEAKING
                                if (jarvisState is JarvisState.Listening || jarvisState is JarvisState.Speaking) {
                                    val amp = audioLevel.coerceIn(0.08f, 1f)
                                    val ripple1 = (animTimeSec * 0.9f) % 1f
                                    drawCircle(
                                        color = personaAccent.copy(alpha = (1f - ripple1) * (0.35f + amp * 0.35f)),
                                        radius = size.minDimension * (0.32f + ripple1 * (0.18f + amp * 0.08f)),
                                        center = center,
                                        style = Stroke(width = 1.4.dp.toPx())
                                    )
                                }

                                rotate(degrees = ringRotation, pivot = center) {
                                    val outerTopLeft = Offset(center.x - outerRadius, center.y - outerRadius)
                                    val outerSize = Size(outerRadius * 2f, outerRadius * 2f)

                                    drawArc(
                                        color = personaAccent.copy(alpha = 0.80f),
                                        startAngle = 210f,
                                        sweepAngle = 115f,
                                        useCenter = false,
                                        topLeft = outerTopLeft,
                                        size = outerSize,
                                        style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                                    )
                                    drawArc(
                                        color = personaSecondary.copy(alpha = 0.56f),
                                        startAngle = 20f,
                                        sweepAngle = 105f,
                                        useCenter = false,
                                        topLeft = outerTopLeft,
                                        size = outerSize,
                                        style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)
                                    )
                                    val nodeAngleRad = (210.0 * PI / 180.0).toFloat()
                                    drawCircle(
                                        color = Color(0xFFBAE6FD),
                                        radius = 2.6.dp.toPx(),
                                        center = Offset(
                                            center.x + outerRadius * cos(nodeAngleRad),
                                            center.y + outerRadius * sin(nodeAngleRad)
                                        )
                                    )
                                }

                                rotate(degrees = -ringRotation * 0.7f, pivot = center) {
                                    val innerTopLeft = Offset(center.x - innerRadius, center.y - innerRadius)
                                    val innerSize = Size(innerRadius * 2f, innerRadius * 2f)
                                    drawArc(
                                        color = HologramPalette.MemorySapphire.copy(alpha = 0.35f),
                                        startAngle = 100f,
                                        sweepAngle = 80f,
                                        useCenter = false,
                                        topLeft = innerTopLeft,
                                        size = innerSize,
                                        style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round)
                                    )
                                    drawArc(
                                        color = HologramPalette.SoulViolet.copy(alpha = 0.34f),
                                        startAngle = 290f,
                                        sweepAngle = 70f,
                                        useCenter = false,
                                        topLeft = innerTopLeft,
                                        size = innerSize,
                                        style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round)
                                    )
                                }

                                // Harmonic bridge ripple expanding outward during persona shift
                                val r = rippleProgress.value
                                if (r < 0.99f) {
                                    drawCircle(
                                        color = personaSecondary.copy(alpha = (1f - r) * 0.58f),
                                        radius = size.minDimension * (0.34f + r * 0.22f),
                                        center = center,
                                        style = Stroke(width = (2.4f * (1f - r) + 0.6f).dp.toPx())
                                    )
                                }
                            }

                            // Living holographic avatar with AGSL RuntimeShader (API 33+) & smooth dissolve
                            Box(
                                modifier = Modifier
                                    .size(146.dp)
                                    .scale(avatarScale)
                                    .clip(CircleShape)
                                    .graphicsLayer {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            renderEffect = HologramShader
                                                .buildRenderEffect(
                                                    widthPx = size.width,
                                                    heightPx = size.height,
                                                    timeSec = animTimeSec,
                                                    scanSpeed = scanSpeed,
                                                    aberration = aberrationAmount
                                                )
                                                .asComposeRenderEffect()
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                AnimatedContent(
                                    targetState = isMaleAvatar,
                                    transitionSpec = {
                                        (fadeIn(animationSpec = tween(durationMillis = 680, easing = FastOutSlowInEasing)) +
                                            scaleIn(
                                                initialScale = 0.90f,
                                                animationSpec = tween(durationMillis = 680, easing = FastOutSlowInEasing)
                                            )) togetherWith
                                            (fadeOut(animationSpec = tween(durationMillis = 560, easing = FastOutSlowInEasing)) +
                                                scaleOut(
                                                    targetScale = 1.08f,
                                                    animationSpec = tween(durationMillis = 560, easing = FastOutSlowInEasing)
                                                ))
                                    },
                                    label = "avatar_gender_dissolve"
                                ) { male ->
                                    Image(
                                        painter = painterResource(
                                            id = if (male) R.drawable.jarvis_avatar_male else R.drawable.jarvis_avatar
                                        ),
                                        contentDescription = if (male) {
                                            "Jarvis male holographic AI avatar"
                                        } else {
                                            "Jarvis female holographic AI avatar"
                                        },
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }

                                // Drifting holographic micro-particles + fallback scanline sweep for API < 33
                                Canvas(modifier = Modifier.fillMaxSize()) {
                                    for (p in particles) {
                                        val py = (1f - ((animTimeSec * p.speed + p.yFrac) % 1f)) * size.height
                                        val px = (p.xFrac + sin(animTimeSec * 1.4f + p.phase) * 0.03f) * size.width
                                        drawCircle(
                                            color = personaAccent.copy(alpha = 0.42f),
                                            radius = p.sizeDp.dp.toPx(),
                                            center = Offset(px, py)
                                        )
                                    }
                                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                        val sweepY = ((animTimeSec * 0.22f) % 1f) * size.height
                                        drawRect(
                                            brush = Brush.verticalGradient(
                                                colors = listOf(
                                                    Color.Transparent,
                                                    personaAccent.copy(alpha = 0.16f),
                                                    Color.Transparent
                                                ),
                                                startY = sweepY - 18f,
                                                endY = sweepY + 18f
                                            )
                                        )
                                    }
                                }

                                // Soft radial vignette for seamless blend into Void Obsidian
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(
                                            Brush.radialGradient(
                                                colorStops = arrayOf(
                                                    0.0f to Color.Transparent,
                                                    0.64f to Color.Transparent,
                                                    0.90f to HologramPalette.VoidObsidian.copy(alpha = 0.72f),
                                                    1.0f to HologramPalette.VoidObsidian
                                                )
                                            )
                                        )
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        // Sleek Female / Male avatar switcher pill
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xCC0A0F1D))
                                .border(0.75.dp, personaAccent.copy(alpha = 0.40f), RoundedCornerShape(50))
                                .padding(2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AvatarModePill(
                                label = "FEMALE",
                                selected = !isMaleAvatar,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    isMaleAvatar = false
                                    uiPrefs.edit().putBoolean("avatar_is_male", false).apply()
                                }
                            )
                            AvatarModePill(
                                label = "MALE",
                                selected = isMaleAvatar,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    isMaleAvatar = true
                                    uiPrefs.edit().putBoolean("avatar_is_male", true).apply()
                                }
                            )
                        }

                        AnimatedVisibility(
                            visible = showPersonaChip,
                            enter = fadeIn(tween(240)),
                            exit = fadeOut(tween(380))
                        ) {
                            Text(
                                text = "Voice persona updated",
                                color = personaSecondary,
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                letterSpacing = 0.5.sp,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
            }

            // 3. Status Indicator Pill
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(HologramPalette.GlassSurface)
                        .border(0.75.dp, HologramPalette.GlassBorderSubtle, RoundedCornerShape(50))
                        .padding(horizontal = 18.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .alpha(if (orbState == OrbState.STANDBY) dotPulse else 1f)
                            .clip(CircleShape)
                            .background(
                                when {
                                    !transientError.isNullOrBlank() -> Color(0xFFF87171)
                                    orbState == OrbState.SPEAKING -> HologramPalette.SoulViolet
                                    else -> personaAccent
                                }
                            )
                    )
                    Text(
                        text = statusText,
                        color = if (!transientError.isNullOrBlank() || !hasApiKey) {
                            HologramPalette.TextPrimary
                        } else {
                            HologramPalette.TextMuted
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 1.6.sp
                    )
                }
            }

            // 4. Middle Info Card ("Neural memory")
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(HologramPalette.GlassSurface)
                    .border(0.75.dp, HologramPalette.GlassBorderSubtle, RoundedCornerShape(18.dp))
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Neural memory",
                        color = HologramPalette.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "See what your assistant remembers, as a 3D brain.",
                        color = HologramPalette.TextMuted,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 8.dp)
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(Color(0xFF00C6FF), Color(0xFFB026FF))
                                )
                            )
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenMemory()
                            }
                            .padding(horizontal = 28.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Open 3D brain",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // 5. Primary Bottom Voice Dock CTA Button
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .clip(RoundedCornerShape(50))
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                HologramPalette.CtaCyan,
                                HologramPalette.CtaViolet,
                                HologramPalette.CtaMagenta
                            )
                        )
                    )
                    .border(0.75.dp, Color(0x4DFFFFFF), RoundedCornerShape(50))
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onOrbTap()
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = ctaLabel,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.3.sp
                )
            }
        }
    }
}

@Composable
private fun AvatarModePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(
                if (selected) {
                    Brush.horizontalGradient(listOf(Color(0xD900C6FF), Color(0xD9A855F7)))
                } else {
                    Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else HologramPalette.TextMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.8.sp
        )
    }
}

@Composable
private fun ModuleCard(
    label: String,
    telemetry: String,
    accent: Color,
    icon: ModuleIcon,
    onClick: () -> Unit
) {
    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(accent.copy(alpha = 0.14f), HologramPalette.GlassSurface)
                    )
                )
                .border(0.75.dp, accent.copy(alpha = 0.62f), RoundedCornerShape(13.dp))
                .clickable(onClick = onClick)
                .padding(start = 7.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = 0.22f))
                    .border(0.75.dp, accent.copy(alpha = 0.58f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                ModuleVectorIcon(icon = icon, color = accent)
            }

            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = label,
                    color = HologramPalette.TextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.9.sp,
                    maxLines = 1
                )
                Text(
                    text = telemetry,
                    color = accent.copy(alpha = 0.85f),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 8.sp,
                    letterSpacing = 0.6.sp,
                    maxLines = 1
                )
            }
        }

        // Small glowing "+" connection node on the right edge
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .offset(x = 5.dp)
                .size(10.dp)
                .clip(CircleShape)
                .background(accent)
                .border(1.dp, Color.White.copy(alpha = 0.85f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "+",
                color = HologramPalette.VoidObsidian,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 8.sp
            )
        }
    }
}

@Composable
private fun ModuleVectorIcon(icon: ModuleIcon, color: Color) {
    Canvas(modifier = Modifier.size(18.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (icon) {
            ModuleIcon.MEMORY -> {
                val top = Offset(w * 0.5f, h * 0.22f)
                val mid = Offset(w * 0.5f, h * 0.52f)
                val left = Offset(w * 0.22f, h * 0.78f)
                val right = Offset(w * 0.78f, h * 0.78f)
                drawLine(color, top, mid, strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                drawLine(color, mid, left, strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                drawLine(color, mid, right, strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(color, radius = 2.2.dp.toPx(), center = top)
                drawCircle(color, radius = 2.2.dp.toPx(), center = left)
                drawCircle(color, radius = 2.2.dp.toPx(), center = right)
            }

            ModuleIcon.SKILLS -> {
                val bolt = Path().apply {
                    moveTo(w * 0.56f, h * 0.10f)
                    lineTo(w * 0.18f, h * 0.55f)
                    lineTo(w * 0.49f, h * 0.55f)
                    lineTo(w * 0.43f, h * 0.90f)
                    lineTo(w * 0.82f, h * 0.45f)
                    lineTo(w * 0.51f, h * 0.45f)
                    close()
                }
                drawPath(bolt, color = color, style = stroke)
            }

            ModuleIcon.SOUL -> {
                val heart = Path().apply {
                    moveTo(w * 0.5f, h * 0.84f)
                    cubicTo(w * 0.10f, h * 0.58f, w * 0.08f, h * 0.20f, w * 0.34f, h * 0.20f)
                    cubicTo(w * 0.44f, h * 0.20f, w * 0.48f, h * 0.28f, w * 0.50f, h * 0.33f)
                    cubicTo(w * 0.52f, h * 0.28f, w * 0.56f, h * 0.20f, w * 0.66f, h * 0.20f)
                    cubicTo(w * 0.92f, h * 0.20f, w * 0.90f, h * 0.58f, w * 0.50f, h * 0.84f)
                    close()
                }
                drawPath(heart, color = color, style = stroke)
            }

            ModuleIcon.SYSTEM -> {
                val center = Offset(w * 0.5f, h * 0.5f)
                val outerR = w * 0.42f
                val innerR = w * 0.29f
                for (i in 0 until 8) {
                    val angle = (i * 45.0 * PI / 180.0).toFloat()
                    drawLine(
                        color = color,
                        start = Offset(center.x + innerR * cos(angle), center.y + innerR * sin(angle)),
                        end = Offset(center.x + outerR * cos(angle), center.y + outerR * sin(angle)),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
                drawCircle(color, radius = w * 0.26f, center = center, style = stroke)
                drawCircle(color, radius = w * 0.11f, center = center, style = stroke)
            }
        }
    }
}
