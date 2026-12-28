package com.jarvis.assistant.ui.home

import android.content.Context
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
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.assistant.R
import com.jarvis.assistant.ui.orb.OrbState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// Futuristic dark-mode JARVIS palette
private val BgDeep = Color(0xFF05070E)
private val BgMid = Color(0xFF0A0F1D)
private val CardFill = Color(0xD10A0F1D)
private val Cyan = Color(0xFF00D2FF)
private val CyanLight = Color(0xFF38BDF8)
private val BlueBright = Color(0xFF00B4FF)
private val Purple = Color(0xFFA855F7)
private val Magenta = Color(0xFFC800FF)
private val Violet = Color(0xFF7C3AED)
private val Amber = Color(0xFFF59E0B)
private val Gold = Color(0xFFEAB308)
private val TextLight = Color(0xFFF8FAFC)
private val TextMuted = Color(0xFF94A3B8)
private val BorderSubtle = Color(0x2EFFFFFF)

private enum class ModuleIcon { MEMORY, SKILLS, SOUL, SYSTEM }

/**
 * Futuristic dark-mode JARVIS Home screen:
 * - Cyan-to-purple gradient "JARVIS" brand header + "Settings" pill button
 * - Left 4 stacked glowing module cards (MEMORY, SKILLS, SOUL, SYSTEM)
 * - Glowing curved SVG-style connector lines converging into the central AI avatar
 * - Central glowing holographic female AI avatar framed by rotating broken HUD rings
 * - Centered STANDBY status pill with pulsing cyan dot
 * - Glassmorphism "Neural memory" card with "Open 3D brain" gradient button
 * - Horizontal scrollable quick-action pills
 * - Full-width cyan-to-magenta "Start talking" primary CTA button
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
    val effectiveState = orbState
    val effectiveAudio = audioLevel

    val context = LocalContext.current
    val uiPrefs = remember { context.getSharedPreferences("jarvis_ui", Context.MODE_PRIVATE) }
    var isMaleAvatar by remember { mutableStateOf(uiPrefs.getBoolean("avatar_is_male", false)) }
    var showPersonaChip by remember { mutableStateOf(false) }
    val rippleProgress = remember { Animatable(1f) }
    var firstRender by remember { mutableStateOf(true) }

    // Chromatic palette morph matching the active voice persona
    val personaAccent by animateColorAsState(
        targetValue = if (isMaleAvatar) Color(0xFF6366F1) else Color(0xFF00D2FF),
        animationSpec = tween(durationMillis = 600, easing = FastOutSlowInEasing),
        label = "persona_accent_morph"
    )
    val personaSecondary by animateColorAsState(
        targetValue = if (isMaleAvatar) Color(0xFF38BDF8) else Color(0xFFE879F9),
        animationSpec = tween(durationMillis = 600, easing = FastOutSlowInEasing),
        label = "persona_secondary_morph"
    )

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
        else -> effectiveState.statusLabel().uppercase()
    }

    val ctaLabel = when (effectiveState) {
        OrbState.STANDBY -> "Start talking"
        OrbState.LISTENING -> "Listening…"
        OrbState.THINKING -> "Thinking…"
        OrbState.SPEAKING -> "Speaking…"
    }

    val infiniteTransition = rememberInfiniteTransition(label = "jarvis_home_anim")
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

    val avatarScale = 1f + (effectiveAudio.coerceIn(0f, 1f) * 0.06f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF0B162A), BgMid, BgDeep),
                    center = Offset(720f, 480f),
                    radius = 1250f
                )
            )
    ) {
        // Ambient radial glows (behind avatar and bottom buttons)
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Cyan.copy(alpha = 0.22f), Color.Transparent),
                    center = Offset(size.width * 0.74f, size.height * 0.29f),
                    radius = size.width * 0.56f
                ),
                radius = size.width * 0.56f,
                center = Offset(size.width * 0.74f, size.height * 0.29f)
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(BlueBright.copy(alpha = 0.16f), Color.Transparent),
                    center = Offset(size.width * 0.22f, size.height * 0.94f),
                    radius = size.width * 0.52f
                ),
                radius = size.width * 0.52f,
                center = Offset(size.width * 0.22f, size.height * 0.94f)
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Purple.copy(alpha = 0.20f), Color.Transparent),
                    center = Offset(size.width * 0.80f, size.height * 0.93f),
                    radius = size.width * 0.54f
                ),
                radius = size.width * 0.54f,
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
                            colors = listOf(Cyan, Color(0xFF5B8CFF), Purple)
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
                        .background(Color(0xB80C1222))
                        .border(1.dp, Color(0x4782AFFF), RoundedCornerShape(50))
                        .clickable(onClick = onOpenSettings)
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Settings",
                        color = Color(0xFFF1F5F9),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // 2. Main Hero Section (Left 4 cards + glowing curves + right holographic avatar)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(276.dp)
            ) {
                // Connecting curved glowing lines from each card's + dot to the avatar center
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val startX = 146.dp.toPx()
                    val endX = size.width * 0.56f
                    val targetY = size.height * 0.5f

                    val cardYs = listOf(
                        size.height * 0.145f,
                        size.height * 0.382f,
                        size.height * 0.618f,
                        size.height * 0.855f
                    )
                    val lineColors = listOf(CyanLight, Amber, Purple, Gold)

                    cardYs.forEachIndexed { idx, sy ->
                        val offsetY = (idx - 1.5f) * 6.dp.toPx()
                        val path = Path().apply {
                            moveTo(startX, sy)
                            cubicTo(
                                startX + 28.dp.toPx(), sy,
                                endX - 24.dp.toPx(), targetY + offsetY,
                                endX, targetY + offsetY
                            )
                        }
                        // Soft outer glow
                        drawPath(
                            path = path,
                            color = lineColors[idx].copy(alpha = 0.25f),
                            style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
                        )
                        // Crisp inner beam
                        drawPath(
                            path = path,
                            color = lineColors[idx].copy(alpha = 0.90f),
                            style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }

                    // Converging anchor node
                    drawCircle(
                        color = CyanLight.copy(alpha = 0.35f),
                        radius = 7.dp.toPx(),
                        center = Offset(endX, targetY)
                    )
                    drawCircle(
                        color = CyanLight,
                        radius = 2.8.dp.toPx(),
                        center = Offset(endX, targetY)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left column: 4 stacked module cards
                    Column(
                        modifier = Modifier.width(146.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ModuleCard(
                            label = "MEMORY",
                            accent = CyanLight,
                            icon = ModuleIcon.MEMORY,
                            onClick = onOpenMemory
                        )
                        ModuleCard(
                            label = "SKILLS",
                            accent = Amber,
                            icon = ModuleIcon.SKILLS,
                            onClick = onOpenSkills
                        )
                        ModuleCard(
                            label = "SOUL",
                            accent = Purple,
                            icon = ModuleIcon.SOUL,
                            onClick = onOpenSoul
                        )
                        ModuleCard(
                            label = "SYSTEM",
                            accent = Gold,
                            icon = ModuleIcon.SYSTEM,
                            onClick = onOpenSettings
                        )
                    }

                    // Right side: Central glowing holographic AI avatar with broken HUD rings + Female/Male switch
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(182.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = onOrbTap
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            // Outer & inner broken concentric circular HUD rings
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val outerRadius = size.minDimension * 0.48f
                                val innerRadius = size.minDimension * 0.41f
                                val center = Offset(size.width / 2f, size.height / 2f)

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
                                    // Tiny glowing orbital nodes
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
                                        color = CyanLight.copy(alpha = 0.35f),
                                        startAngle = 100f,
                                        sweepAngle = 80f,
                                        useCenter = false,
                                        topLeft = innerTopLeft,
                                        size = innerSize,
                                        style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round)
                                    )
                                    drawArc(
                                        color = Purple.copy(alpha = 0.32f),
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
                                        color = personaSecondary.copy(alpha = (1f - r) * 0.55f),
                                        radius = size.minDimension * (0.34f + r * 0.22f),
                                        center = center,
                                        style = Stroke(width = (2.4f * (1f - r) + 0.6f).dp.toPx())
                                    )
                                }
                            }

                            // Holographic AI avatar image (Female / Male) with smooth transparent dissolve + scale animation
                            Box(
                                modifier = Modifier
                                    .size(146.dp)
                                    .scale(avatarScale)
                                    .clip(CircleShape),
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
                                // Soft radial vignette so avatar blends seamlessly into dark navy background
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(
                                            Brush.radialGradient(
                                                colorStops = arrayOf(
                                                    0.0f to Color.Transparent,
                                                    0.64f to Color.Transparent,
                                                    0.90f to BgDeep.copy(alpha = 0.72f),
                                                    1.0f to BgDeep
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
                                .border(1.dp, Cyan.copy(alpha = 0.34f), RoundedCornerShape(50))
                                .padding(2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AvatarModePill(
                                label = "FEMALE",
                                selected = !isMaleAvatar,
                                onClick = {
                                    isMaleAvatar = false
                                    uiPrefs.edit().putBoolean("avatar_is_male", false).apply()
                                }
                            )
                            AvatarModePill(
                                label = "MALE",
                                selected = isMaleAvatar,
                                onClick = {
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
                                fontWeight = FontWeight.Medium,
                                letterSpacing = 0.6.sp,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
            }

            // 3. Status Indicator Pill (Below Hero)
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color(0xC70E1324))
                        .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(50))
                        .padding(horizontal = 18.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .alpha(if (effectiveState == OrbState.STANDBY) dotPulse else 1f)
                            .clip(CircleShape)
                            .background(
                                when {
                                    !transientError.isNullOrBlank() -> Color(0xFFF87171)
                                    effectiveState == OrbState.SPEAKING -> Purple
                                    else -> Cyan
                                }
                            )
                    )
                    Text(
                        text = statusText,
                        color = if (!transientError.isNullOrBlank() || !hasApiKey) TextLight else TextMuted,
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
                    .background(Color(0xB80A0F1D))
                    .border(1.dp, BorderSubtle, RoundedCornerShape(18.dp))
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Neural memory",
                        color = TextLight,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "See what your assistant remembers, as a 3D brain.",
                        color = TextMuted,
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
                            .clickable(onClick = onOpenMemory)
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

            // 5. Bottom Quick-Action Pills + 6. Primary CTA Button
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    listOf("Today's tasks", "Notifications", "Shopping").forEach { label ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xCC0B1020))
                                .border(1.dp, Purple.copy(alpha = 0.34f), RoundedCornerShape(50))
                                .clickable(onClick = onOrbTap)
                                .padding(horizontal = 24.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                color = Color(0xFFE2E8F0),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Normal,
                                maxLines = 1
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .clip(RoundedCornerShape(50))
                        .background(
                            Brush.horizontalGradient(
                                colors = listOf(BlueBright, Violet, Magenta)
                            )
                        )
                        .border(1.dp, Color(0x47FFFFFF), RoundedCornerShape(50))
                        .clickable(onClick = onOrbTap),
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
            color = if (selected) Color.White else TextMuted,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.8.sp
        )
    }
}

@Composable
private fun ModuleCard(
    label: String,
    accent: Color,
    icon: ModuleIcon,
    onClick: () -> Unit
) {
    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(accent.copy(alpha = 0.16f), CardFill)
                    )
                )
                .border(1.dp, accent.copy(alpha = 0.62f), RoundedCornerShape(13.dp))
                .clickable(onClick = onClick)
                .padding(start = 7.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(35.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = 0.24f))
                    .border(1.dp, accent.copy(alpha = 0.58f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                ModuleVectorIcon(icon = icon, color = accent)
            }

            Text(
                text = label,
                color = Color(0xFFE2E8F0),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.sp,
                maxLines = 1
            )
        }

        // Small glowing "+" dot on the right edge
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
                color = BgDeep,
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
                // Network / hierarchy tree icon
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
                // Lightning bolt icon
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
                // Heart icon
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
                // Gear icon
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
