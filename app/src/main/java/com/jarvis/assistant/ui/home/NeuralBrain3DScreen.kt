package com.jarvis.assistant.ui.home

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.memory.MemoryLayer
import com.jarvis.assistant.memory.SqliteMemoryBackend
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

private val BrainBgDeep = Color(0xFF05070E)
private val BrainBgMid = Color(0xFF0A0F1D)
private val BrainCyan = Color(0xFF00D2FF)
private val BrainPurple = Color(0xFFA855F7)
private val BrainAmber = Color(0xFFF59E0B)
private val BrainGold = Color(0xFFEAB308)
private val BrainPink = Color(0xFFF472B6)
private val BrainText = Color(0xFFF8FAFC)
private val BrainMuted = Color(0xFF94A3B8)

private data class BrainNode3D(
    val id: String,
    val label: String,
    val content: String,
    val category: String,
    val layerName: String,
    val x: Float,
    val y: Float,
    val z: Float,
    val color: Color,
    val isMemory: Boolean
)

private data class ProjectedNode(
    val node: BrainNode3D,
    val screenX: Float,
    val screenY: Float,
    val depth: Float,
    val scale: Float
)

private fun layerColor(layer: MemoryLayer): Color = when (layer) {
    MemoryLayer.SEMANTIC -> BrainCyan
    MemoryLayer.EPISODIC -> BrainPurple
    MemoryLayer.PROCEDURAL -> BrainAmber
    MemoryLayer.WORKING -> BrainGold
}

/**
 * Generates an anatomically accurate multi-region 3D human brain point cloud:
 * - Distinct Left & Right cerebral hemispheres with longitudinal fissure
 * - Realistic cortical folds & grooves (gyri & sulci) via harmonic interference
 * - Bulging temporal lobes tucked inferiorly & laterally
 * - Cerebellum with tight horizontal folia ridges under the occipital lobes
 * - Descending brainstem (pons + medulla) anchoring the center base
 */
private fun generateBrainShellPoints(): List<Triple<Float, Float, Float>> {
    val pts = ArrayList<Triple<Float, Float, Float>>(260)
    val goldenAngle = (PI * (3.0 - sqrt(5.0))).toFloat()

    // 1) Left & Right Cerebral Hemispheres (90 nodes each = 180)
    val hemiCount = 90
    for (hemi in listOf(-1f, 1f)) {
        for (i in 0 until hemiCount) {
            val t = (i + 0.5f) / hemiCount
            val phi = acos((1f - 2f * t).coerceIn(-1f, 1f))
            val theta = goldenAngle * i

            var sx = sin(phi) * cos(theta)
            var sy = cos(phi)
            var sz = sin(phi) * sin(theta)

            // Flatten medial longitudinal fissure plane so both hemispheres separate crisply
            if (sx * hemi < 0f) {
                sx *= 0.22f
            }
            // Flatten ventral base slightly & arch frontal/parietal dome
            if (sy > 0.3f) {
                sy *= 0.72f
            }
            // Slight temporal lobe flare along lower-outer sides
            val temporalFlare = if (sy > -0.1f && sz > -0.35f && sz < 0.35f && sx * hemi > 0.3f) 1.14f else 1f
            // Multi-harmonic gyri/sulci cortical folds
            val gyri = 1f +
                0.085f * sin(phi * 9f + theta * 2f) * cos(theta * 5f) +
                0.045f * cos(sz * 11f + sy * 8f)

            val x = (sx * 0.43f * temporalFlare + hemi * 0.22f) * gyri
            val y = (sy * 0.47f - 0.08f) * gyri
            val z = (sz * 0.76f) * gyri
            pts.add(Triple(x, y, z))
        }
    }

    // 2) Cerebellum (48 nodes, rear-inferior with tight folia ridges)
    val cereCount = 48
    for (i in 0 until cereCount) {
        val t = (i + 0.5f) / cereCount
        val phi = acos((1f - 2f * t).coerceIn(-1f, 1f))
        val theta = goldenAngle * i
        val sx = sin(phi) * cos(theta)
        val sy = cos(phi)
        val sz = sin(phi) * sin(theta)
        val folia = 1f + 0.06f * sin(sy * 18f)
        pts.add(Triple(sx * 0.34f * folia, sy * 0.17f + 0.30f, sz * 0.24f - 0.40f))
    }

    // 3) Brainstem — Pons & Medulla (32 nodes descending cleanly)
    val stemCount = 32
    for (i in 0 until stemCount) {
        val u = i.toFloat() / (stemCount - 1)
        val ringAngle = (i * 1.3f)
        val radius = if (u < 0.45f) 0.115f else 0.082f // wider pons tapering to medulla
        val x = cos(ringAngle) * radius
        val y = 0.24f + u * 0.46f
        val z = -0.10f - u * 0.12f + sin(ringAngle) * radius * 0.85f
        pts.add(Triple(x, y, z))
    }
    return pts
}

/**
 * Interactive 3D Neural Brain screen:
 * - Drag 360° to rotate both hemispheres
 * - Pinch or use buttons to zoom in/out
 * - Every saved MemoryVault record + training note renders as a glowing 3D neuron
 * - Tap a neuron to inspect its content
 * - Add new memories directly and persist them into encrypted MemoryVault
 */
@Composable
fun NeuralBrain3DScreen(
    prefs: JarvisPreferences,
    trainingNotes: List<String>,
    onBack: () -> Unit,
    onOpenVault: () -> Unit
) {
    val context: Context = LocalContext.current
    val vault = remember(context) { SqliteMemoryBackend.getVault(context, prefs) }

    var refreshTick by remember { mutableIntStateOf(0) }
    var yaw by remember { mutableFloatStateOf(0.45f) }
    var pitch by remember { mutableFloatStateOf(0.20f) }
    var zoom by remember { mutableFloatStateOf(1.0f) }
    var autoSpin by remember { mutableStateOf(true) }
    var isDragging by remember { mutableStateOf(false) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    var selectedNode by remember { mutableStateOf<BrainNode3D?>(null) }
    var showAddComposer by remember { mutableStateOf(false) }
    var newMemoryText by remember { mutableStateOf("") }
    var newMemoryLayer by remember { mutableStateOf(MemoryLayer.SEMANTIC) }
    var saveFeedback by remember { mutableStateOf<String?>(null) }
    var activeFilter by remember { mutableStateOf<MemoryLayer?>(null) }
    var searchQuery by remember { mutableStateOf("") }

    val activeRecords = remember(refreshTick, activeFilter, searchQuery) {
        val base = vault.listActiveRecords(activeFilter)
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) base else base.filter {
            it.content.lowercase().contains(q) || it.category.lowercase().contains(q)
        }
    }

    val shellPoints = remember { generateBrainShellPoints() }

    val memoryNodes = remember(activeRecords, trainingNotes) {
        val out = ArrayList<BrainNode3D>()
        val total = (activeRecords.size + trainingNotes.size).coerceAtLeast(1)
        val golden = (PI * (3.0 - sqrt(5.0))).toFloat()

        activeRecords.forEachIndexed { idx, rec ->
            val t = (idx + 0.5f) / total
            val phi = acos((1f - 2f * t).coerceIn(-1f, 1f))
            val theta = golden * idx * 2.1f
            val hemi = if (idx % 2 == 0) -1f else 1f
            val x = sin(phi) * cos(theta) * 0.36f + hemi * 0.24f
            val y = cos(phi) * 0.44f
            val z = sin(phi) * sin(theta) * 0.62f
            out.add(
                BrainNode3D(
                    id = rec.id,
                    label = rec.category.ifBlank { rec.layer.name.lowercase() },
                    content = rec.content,
                    category = rec.category.ifBlank { "memory" },
                    layerName = rec.layer.name,
                    x = x,
                    y = y,
                    z = z,
                    color = layerColor(rec.layer),
                    isMemory = true
                )
            )
        }

        trainingNotes.forEachIndexed { i, note ->
            val idx = activeRecords.size + i
            val t = (idx + 0.5f) / total
            val phi = acos((1f - 2f * t).coerceIn(-1f, 1f))
            val theta = golden * idx * 2.1f
            val hemi = if (idx % 2 == 0) 1f else -1f
            val x = sin(phi) * cos(theta) * 0.34f + hemi * 0.22f
            val y = cos(phi) * 0.40f
            val z = sin(phi) * sin(theta) * 0.58f
            out.add(
                BrainNode3D(
                    id = "train_$i",
                    label = "training",
                    content = note,
                    category = "training note",
                    layerName = "TRAINING",
                    x = x,
                    y = y,
                    z = z,
                    color = BrainPink,
                    isMemory = true
                )
            )
        }
        out
    }

    val allNodes = remember(shellPoints, memoryNodes) {
        val list = ArrayList<BrainNode3D>(shellPoints.size + memoryNodes.size)
        shellPoints.forEachIndexed { i, (x, y, z) ->
            list.add(
                BrainNode3D(
                    id = "shell_$i",
                    label = "",
                    content = "",
                    category = "",
                    layerName = "SHELL",
                    x = x,
                    y = y,
                    z = z,
                    color = if (i % 3 == 0) BrainPurple else BrainCyan,
                    isMemory = false
                )
            )
        }
        list.addAll(memoryNodes)
        list
    }

    // Build anatomical cortical edges (hemispheres, cerebellum folia, brainstem + corpus callosum bridges)
    val shellEdges = remember(shellPoints) {
        val edges = ArrayList<Pair<Int, Int>>()
        val n = shellPoints.size
        for (i in 0 until n) {
            val a = shellPoints[i]
            val maxDist = if (i < 180) 0.25f else 0.19f
            var added = 0
            for (j in i + 1 until n) {
                if (added >= 4 || edges.size >= 440) break
                val b = shellPoints[j]
                // Avoid stray long-range lines across the longitudinal fissure except rare corpus callosum bridges
                val crossingFissure = i < 90 && j in 90..179
                if (crossingFissure && !(i % 10 == 0 && j == i + 90)) continue
                val dist = sqrt(
                    (a.first - b.first) * (a.first - b.first) +
                        (a.second - b.second) * (a.second - b.second) +
                        (a.third - b.third) * (a.third - b.third)
                )
                if (dist < maxDist) {
                    edges.add(i to j)
                    added++
                }
            }
        }
        edges
    }

    LaunchedEffect(autoSpin, isDragging) {
        var last = 0L
        while (autoSpin && !isDragging) {
            withFrameNanos { now ->
                if (last != 0L) {
                    val dt = ((now - last) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    yaw += dt * 0.42f
                }
                last = now
            }
        }
    }

    fun projectNode(node: BrainNode3D, width: Float, height: Float): ProjectedNode {
        val cosY = cos(yaw)
        val sinY = sin(yaw)
        val cosX = cos(pitch)
        val sinX = sin(pitch)

        // Rotate around Y (yaw)
        val x1 = node.x * cosY + node.z * sinY
        val z1 = -node.x * sinY + node.z * cosY
        // Rotate around X (pitch)
        val y2 = node.y * cosX - z1 * sinX
        val z2 = node.y * sinX + z1 * cosX

        val fov = 2.6f
        val perspective = fov / (fov - z2).coerceAtLeast(0.8f)
        val baseScale = minOf(width, height) * 0.42f * zoom
        return ProjectedNode(
            node = node,
            screenX = width / 2f + x1 * baseScale * perspective,
            screenY = height / 2f + y2 * baseScale * perspective,
            depth = z2,
            scale = perspective
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF0E1A30), BrainBgMid, BrainBgDeep)
                )
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color(0xCC0C1222))
                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(50))
                        .clickable(onClick = onBack)
                        .padding(horizontal = 14.dp, vertical = 7.dp)
                ) {
                    Text("← Back", color = BrainText, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }

                Text(
                    text = "NEURAL BRAIN",
                    style = TextStyle(
                        brush = Brush.horizontalGradient(listOf(BrainCyan, BrainPurple)),
                        fontFamily = FontFamily.SansSerif,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        letterSpacing = 2.8.sp
                    )
                )

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color(0xCC0C1222))
                        .border(1.dp, BrainCyan.copy(alpha = 0.42f), RoundedCornerShape(50))
                        .clickable(onClick = onOpenVault)
                        .padding(horizontal = 14.dp, vertical = 7.dp)
                ) {
                    Text("Vault", color = BrainCyan, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Live search input for 3D memory nodes
            BasicTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                textStyle = TextStyle(color = BrainText, fontSize = 12.sp, fontFamily = FontFamily.Monospace),
                cursorBrush = SolidColor(BrainCyan),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(50))
                    .background(Color(0x990A0F1D))
                    .border(0.75.dp, Color(0x2EFFFFFF), RoundedCornerShape(50))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                decorationBox = { inner ->
                    if (searchQuery.isEmpty()) {
                        Text("Search memories…", color = BrainMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                    inner()
                }
            )

            Spacer(modifier = Modifier.height(6.dp))

            // Interactive layer filter pills
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChipPill("All (${memoryNodes.size})", BrainCyan, activeFilter == null) { activeFilter = null }
                FilterChipPill("Semantic", BrainCyan, activeFilter == MemoryLayer.SEMANTIC) { activeFilter = MemoryLayer.SEMANTIC }
                FilterChipPill("Episodic", BrainPurple, activeFilter == MemoryLayer.EPISODIC) { activeFilter = MemoryLayer.EPISODIC }
                FilterChipPill("Procedural", BrainAmber, activeFilter == MemoryLayer.PROCEDURAL) { activeFilter = MemoryLayer.PROCEDURAL }
                FilterChipPill("Working", BrainGold, activeFilter == MemoryLayer.WORKING) { activeFilter = MemoryLayer.WORKING }
            }

            // Interactive 3D Brain Canvas
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(vertical = 8.dp)
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, gestureZoom, _ ->
                            isDragging = true
                            yaw += pan.x * 0.008f
                            pitch = (pitch + pan.y * 0.008f).coerceIn(-1.2f, 1.2f)
                            zoom = (zoom * gestureZoom).coerceIn(0.65f, 2.2f)
                        }
                    }
                    .pointerInput(memoryNodes, yaw, pitch, zoom, canvasSize) {
                        detectTapGestures { offset ->
                            if (canvasSize.width == 0 || canvasSize.height == 0) return@detectTapGestures
                            val w = canvasSize.width.toFloat()
                            val h = canvasSize.height.toFloat()
                            val nearest = memoryNodes
                                .map { projectNode(it, w, h) }
                                .minByOrNull { hypot(it.screenX - offset.x, it.screenY - offset.y) }
                            selectedNode = if (nearest != null && hypot(nearest.screenX - offset.x, nearest.screenY - offset.y) < 60f) {
                                nearest.node
                            } else {
                                null
                            }
                        }
                    }
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height

                    // Central holographic brain glow
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                BrainCyan.copy(alpha = 0.16f),
                                BrainPurple.copy(alpha = 0.08f),
                                Color.Transparent
                            ),
                            center = Offset(w / 2f, h / 2f),
                            radius = minOf(w, h) * 0.48f
                        ),
                        radius = minOf(w, h) * 0.48f,
                        center = Offset(w / 2f, h / 2f)
                    )

                    val projectedShell = shellPoints.mapIndexed { idx, (x, y, z) ->
                        projectNode(allNodes[idx], w, h)
                    }

                    // Draw cortical synapse edges
                    for ((i, j) in shellEdges) {
                        val a = projectedShell[i]
                        val b = projectedShell[j]
                        val avgDepth = ((a.depth + b.depth) * 0.5f + 1f) * 0.5f
                        val alpha = (0.06f + avgDepth.coerceIn(0f, 1f) * 0.22f)
                        val edgeColor = if ((i + j) % 5 == 0) BrainPurple else BrainCyan
                        drawLine(
                            color = edgeColor.copy(alpha = alpha),
                            start = Offset(a.screenX, a.screenY),
                            end = Offset(b.screenX, b.screenY),
                            strokeWidth = (0.7f + avgDepth * 0.6f).dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }

                    // Sort shell + memory nodes back-to-front by depth
                    val projectedAll = allNodes.map { projectNode(it, w, h) }.sortedBy { it.depth }
                    for (pt in projectedAll) {
                        val depthNorm = ((pt.depth + 0.9f) / 1.8f).coerceIn(0f, 1f)
                        if (!pt.node.isMemory) {
                            val radius = (1.3f + depthNorm * 2.0f).dp.toPx() * pt.scale.coerceIn(0.7f, 1.4f)
                            drawCircle(
                                color = pt.node.color.copy(alpha = 0.16f + depthNorm * 0.48f),
                                radius = radius,
                                center = Offset(pt.screenX, pt.screenY)
                            )
                        } else {
                            val isSelected = selectedNode?.id == pt.node.id
                            val glowR = (if (isSelected) 16f else 10f).dp.toPx() * pt.scale.coerceIn(0.8f, 1.4f)
                            val coreR = (if (isSelected) 6.5f else 4.2f).dp.toPx() * pt.scale.coerceIn(0.8f, 1.4f)
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = listOf(pt.node.color.copy(alpha = if (isSelected) 0.72f else 0.42f), Color.Transparent),
                                    center = Offset(pt.screenX, pt.screenY),
                                    radius = glowR
                                ),
                                radius = glowR,
                                center = Offset(pt.screenX, pt.screenY)
                            )
                            drawCircle(
                                color = pt.node.color,
                                radius = coreR,
                                center = Offset(pt.screenX, pt.screenY)
                            )
                            drawCircle(
                                color = Color.White.copy(alpha = 0.9f),
                                radius = coreR * 0.4f,
                                center = Offset(pt.screenX, pt.screenY)
                            )
                        }
                    }
                }

                // Subtle helper hint at top center
                if (selectedNode == null && !showAddComposer) {
                    Text(
                        text = if (memoryNodes.isEmpty()) {
                            "Drag to rotate 360° • Tap + Add memory below"
                        } else {
                            "Drag to rotate 360° • Pinch to zoom • Tap a glowing node"
                        },
                        color = BrainMuted,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 4.dp)
                    )
                }
            }

            // Selected memory detail card
            AnimatedVisibility(visible = selectedNode != null, enter = fadeIn(), exit = fadeOut()) {
                selectedNode?.let { node ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xE00A0F1D))
                            .border(1.dp, node.color.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                            .padding(14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(node.color)
                                )
                                Text(
                                    text = "${node.layerName} • ${node.category}".uppercase(),
                                    color = node.color,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 1.sp
                                )
                            }
                            Text(
                                text = "✕",
                                color = BrainMuted,
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .clickable { selectedNode = null }
                                    .padding(horizontal = 4.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = node.content,
                            color = BrainText,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!node.id.startsWith("train_")) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                Text(
                                    text = "Forget",
                                    color = Color(0xFFF87171),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(Color(0x22EF4444))
                                        .border(0.75.dp, Color(0x66EF4444), RoundedCornerShape(50))
                                        .clickable {
                                            vault.forgetMatching(node.content.take(36))
                                            selectedNode = null
                                            refreshTick++
                                            saveFeedback = "Memory forgotten"
                                        }
                                        .padding(horizontal = 12.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Add memory inline composer
            AnimatedVisibility(visible = showAddComposer, enter = fadeIn(), exit = fadeOut()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xEB0A0F1D))
                        .border(1.dp, BrainCyan.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Save new memory to 3D brain",
                        color = BrainText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    BasicTextField(
                        value = newMemoryText,
                        onValueChange = { newMemoryText = it },
                        textStyle = TextStyle(color = BrainText, fontSize = 13.sp),
                        cursorBrush = SolidColor(BrainCyan),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF05070E))
                            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(10.dp))
                            .padding(12.dp),
                        decorationBox = { inner ->
                            if (newMemoryText.isEmpty()) {
                                Text("Type what Jarvis should remember…", color = BrainMuted, fontSize = 13.sp)
                            }
                            inner()
                        }
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        MemoryLayer.entries.forEach { layer ->
                            val selected = newMemoryLayer == layer
                            val c = layerColor(layer)
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (selected) c.copy(alpha = 0.28f) else Color.Transparent)
                                    .border(1.dp, c.copy(alpha = if (selected) 0.9f else 0.35f), RoundedCornerShape(50))
                                    .clickable { newMemoryLayer = layer }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(layer.name, color = if (selected) BrainText else BrainMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Cancel",
                            color = BrainMuted,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .clickable { showAddComposer = false }
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Brush.horizontalGradient(listOf(BrainCyan, BrainPurple)))
                                .clickable {
                                    val trimmed = newMemoryText.trim()
                                    if (trimmed.isNotEmpty()) {
                                        val res = vault.remember(
                                            rawContent = trimmed,
                                            layer = newMemoryLayer,
                                            category = "user_note"
                                        )
                                        saveFeedback = if (res.saved) "Saved to 3D brain!" else "Blocked or duplicate: ${res.blockedReason ?: "skipped"}"
                                        if (res.saved) {
                                            newMemoryText = ""
                                            showAddComposer = false
                                            refreshTick++
                                        }
                                    }
                                }
                                .padding(horizontal = 18.dp, vertical = 8.dp)
                        ) {
                            Text("Save", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            if (!saveFeedback.isNullOrBlank()) {
                Text(
                    text = saveFeedback.orEmpty(),
                    color = BrainCyan,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
            }

            // Bottom control bar: Auto-spin toggle, zoom buttons, + Add memory
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (autoSpin) BrainCyan.copy(alpha = 0.2f) else Color(0xCC0C1222))
                        .border(1.dp, BrainCyan.copy(alpha = if (autoSpin) 0.7f else 0.28f), RoundedCornerShape(50))
                        .clickable {
                            isDragging = false
                            autoSpin = !autoSpin
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = if (autoSpin) "Spin: ON" else "Spin: OFF",
                        color = if (autoSpin) BrainCyan else BrainMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0xCC0C1222))
                        .border(1.dp, Color(0x33FFFFFF), CircleShape)
                        .clickable { zoom = (zoom - 0.18f).coerceAtLeast(0.65f) }
                        .size(38.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("−", color = BrainText, fontSize = 18.sp)
                }

                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0xCC0C1222))
                        .border(1.dp, Color(0x33FFFFFF), CircleShape)
                        .clickable { zoom = (zoom + 0.18f).coerceAtMost(2.2f) }
                        .size(38.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("+", color = BrainText, fontSize = 18.sp)
                }

                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0xCC0C1222))
                        .border(1.dp, Color(0x33FFFFFF), CircleShape)
                        .clickable {
                            yaw = 0.45f
                            pitch = 0.20f
                            zoom = 1.0f
                            isDragging = false
                        }
                        .size(38.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("↺", color = BrainCyan, fontSize = 16.sp)
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(50))
                        .background(Brush.horizontalGradient(listOf(Color(0xFF00B4FF), Color(0xFFC800FF))))
                        .clickable {
                            selectedNode = null
                            saveFeedback = null
                            showAddComposer = !showAddComposer
                        }
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "+ Add memory",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterChipPill(
    text: String,
    color: Color,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) color.copy(alpha = 0.24f) else Color(0xCC0A0F1D))
            .border(0.75.dp, color.copy(alpha = if (selected) 0.85f else 0.30f), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(
            text = text,
            color = if (selected) Color.White else BrainText,
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
        )
    }
}

@Composable
private fun BrainStatPill(text: String, color: Color) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0xCC0A0F1D))
            .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(text, color = BrainText, fontSize = 10.sp, fontWeight = FontWeight.Medium)
    }
}
