package com.jarvis.assistant.ui.browser

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jarvis.assistant.ui.home.HologramPalette

/**
 * Embedded Live Internal Browser Card matching the exact JARVIS Home Screen glassmorphism box:
 * - Compact HUD header (status dot/pill, domain, progress bar, Expand & Pause/Take Control)
 * - Standby idle state matching void obsidian glass aesthetic
 * - Live hardened Android WebView with non-blocking virtual cursor, click ripple & element highlight overlay
 * - Bottom live action ticker strip
 */
@Composable
fun EmbeddedBrowserCard(
    controller: JarvisBrowserController,
    modifier: Modifier = Modifier
) {
    val state by controller.state.collectAsState()

    if (state.expanded) {
        Dialog(
            onDismissRequest = { controller.setExpanded(false) },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xE603060E))
                    .padding(12.dp)
            ) {
                BrowserCardShell(
                    controller = controller,
                    state = state,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    } else {
        BrowserCardShell(
            controller = controller,
            state = state,
            modifier = modifier
                .fillMaxWidth()
                .height(178.dp)
        )
    }
}

@Composable
private fun BrowserCardShell(
    controller: JarvisBrowserController,
    state: BrowserUiState,
    modifier: Modifier = Modifier
) {
    val statusColor = when (state.status) {
        BrowserHudStatus.IDLE -> HologramPalette.TextMuted
        BrowserHudStatus.NAVIGATING -> HologramPalette.MemorySapphire
        BrowserHudStatus.CLICKING -> HologramPalette.SkillsEmerald
        BrowserHudStatus.TYPING -> HologramPalette.SoulViolet
        BrowserHudStatus.SCROLLING -> HologramPalette.SoulCyan
        BrowserHudStatus.PAUSED -> Color(0xFFF59E0B)
        BrowserHudStatus.DONE -> HologramPalette.SkillsEmerald
    }

    val shape = RoundedCornerShape(18.dp)

    Column(
        modifier = modifier
            .clip(shape)
            .background(HologramPalette.GlassSurface)
            .border(0.75.dp, HologramPalette.GlassBorderSubtle, shape)
    ) {
        // 1. Compact Browser Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .background(Color(0xB3070D1B))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(statusColor)
                )
                Text(
                    text = state.status.name,
                    color = statusColor,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp
                )
                Text(
                    text = "·",
                    color = HologramPalette.TextMuted.copy(alpha = 0.5f),
                    fontSize = 10.sp
                )
                Text(
                    text = if (state.currentUrl.isBlank()) "standby" else state.displayDomain,
                    color = HologramPalette.TextPrimary.copy(alpha = 0.88f),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                if (state.active) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(Color(0x1FFFFFFF))
                            .clickable { controller.goBack() },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("‹", color = HologramPalette.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(Color(0x1FFFFFFF))
                            .clickable { controller.reload() },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("↻", color = HologramPalette.TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
                // Pause / Take Control pill
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (state.userHasControl) Color(0x33F59E0B) else Color(0x26FFFFFF)
                        )
                        .border(
                            0.75.dp,
                            if (state.userHasControl) Color(0x99F59E0B) else Color(0x33FFFFFF),
                            RoundedCornerShape(50)
                        )
                        .clickable { controller.toggleTakeControl() }
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = if (state.userHasControl) "Resume" else "Control",
                        color = if (state.userHasControl) Color(0xFFFBBF24) else HologramPalette.TextPrimary,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                // Expand / Collapse icon button
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0x26FFFFFF))
                        .clickable { controller.setExpanded(!state.expanded) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (state.expanded) "↙" else "⤢",
                        color = HologramPalette.SoulCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // Optional address / search bar when expanded fullscreen
        if (state.expanded) {
            var addressDraft by remember(state.currentUrl) { mutableStateOf(state.currentUrl) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xCC070D1B))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BasicTextField(
                    value = addressDraft,
                    onValueChange = { addressDraft = it },
                    singleLine = true,
                    textStyle = TextStyle(
                        color = HologramPalette.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    ),
                    cursorBrush = SolidColor(HologramPalette.SoulCyan),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(
                        onGo = {
                            val q = addressDraft.trim()
                            if (q.isNotEmpty()) {
                                val target = if (q.contains(".") && !q.contains(" ")) {
                                    q
                                } else {
                                    "https://www.google.com/search?q=" + Uri.encode(q)
                                }
                                controller.navigate(target)
                            }
                        }
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF03060E))
                        .border(0.75.dp, Color(0x33FFFFFF), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    decorationBox = { inner ->
                        if (addressDraft.isEmpty()) {
                            Text("Search or enter URL…", color = HologramPalette.TextMuted, fontSize = 11.sp)
                        }
                        inner()
                    }
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Brush.horizontalGradient(listOf(HologramPalette.MemorySapphire, HologramPalette.SoulViolet)))
                        .clickable {
                            val q = addressDraft.trim()
                            if (q.isNotEmpty()) {
                                val target = if (q.contains(".") && !q.contains(" ")) {
                                    q
                                } else {
                                    "https://www.google.com/search?q=" + Uri.encode(q)
                                }
                                controller.navigate(target)
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("Go", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Glowing thin progress bar directly under header
        val progressFrac by animateFloatAsState(
            targetValue = if (state.loadProgress in 1..99) state.loadProgress / 100f else 0f,
            animationSpec = tween(220),
            label = "browser_progress"
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .background(Color(0x18FFFFFF))
        ) {
            if (progressFrac > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progressFrac)
                        .height(2.dp)
                        .background(
                            Brush.horizontalGradient(
                                listOf(HologramPalette.MemorySapphire, HologramPalette.SoulViolet)
                            )
                        )
                )
            }
        }

        // 2. Main Browser Viewport + Non-Blocking Action Overlay
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(HologramPalette.VoidObsidian)
        ) {
            if (!state.active) {
                // Sleek Standby / Idle state matching void obsidian HUD aesthetic
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val step = 28.dp.toPx()
                    var x = 0f
                    while (x < size.width) {
                        drawLine(
                            color = HologramPalette.MemorySapphire.copy(alpha = 0.05f),
                            start = Offset(x, 0f),
                            end = Offset(x, size.height),
                            strokeWidth = 0.6.dp.toPx()
                        )
                        x += step
                    }
                    var y = 0f
                    while (y < size.height) {
                        drawLine(
                            color = HologramPalette.MemorySapphire.copy(alpha = 0.045f),
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = 0.6.dp.toPx()
                        )
                        y += step
                    }
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(HologramPalette.MemorySapphire.copy(alpha = 0.16f))
                                .border(0.75.dp, HologramPalette.SoulCyan.copy(alpha = 0.58f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("◎", color = HologramPalette.SoulCyan, fontSize = 14.sp)
                        }
                        Column {
                            Text(
                                text = "Live Workspace Browser",
                                color = HologramPalette.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Watch JARVIS browse or tap a shortcut",
                                color = HologramPalette.TextMuted,
                                fontSize = 9.5.sp
                            )
                        }
                    }

                    // Sleek 1-tap quick-launch HUD chips so the card looks alive & useful immediately
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                    ) {
                        val quickSites = listOf(
                            Triple("Google", "https://www.google.com", HologramPalette.MemorySapphire),
                            Triple("YouTube", "https://m.youtube.com", Color(0xFFEF4444)),
                            Triple("News", "https://news.google.com", HologramPalette.SkillsEmerald),
                            Triple("GitHub", "https://github.com", HologramPalette.SoulViolet)
                        )
                        quickSites.forEach { (label, url, accent) ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(accent.copy(alpha = 0.14f))
                                    .border(0.75.dp, accent.copy(alpha = 0.48f), RoundedCornerShape(50))
                                    .clickable { controller.navigate(url, "Opening $label...") }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    color = HologramPalette.TextPrimary,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            } else {
                // Hardened real Android WebView
                val context = LocalContext.current
                DisposableEffect(Unit) {
                    onDispose { controller.detach() }
                }
                AndroidView(
                    factory = { ctx ->
                        createHardenedWebView(ctx, controller)
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // Touch-lock interceptor while JARVIS actively controls the browser
                if (!state.userHasControl) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {}
                            )
                    )
                }

                // Real-Time Action Overlay (Cursor + Ripple + Element Highlight)
                BrowserActionOverlay(state = state, modifier = Modifier.fillMaxSize())

                // Graceful inline HUD error state (never shows raw Android error HTML)
                state.errorMessage?.let { err ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(14.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xEB0B1224))
                            .border(0.75.dp, Color(0x88F59E0B), RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = err,
                                color = HologramPalette.TextPrimary,
                                fontSize = 11.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Text(
                                text = "Retry",
                                color = HologramPalette.SoulCyan,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clickable { controller.reload() }
                            )
                        }
                    }
                }
            }
        }

        // 3. Bottom Live Action Ticker Strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
                .background(Color(0xC7070D1B))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = state.tickerText,
                color = HologramPalette.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (state.stepTotal > 0) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${state.stepIndex}/${state.stepTotal}",
                    color = HologramPalette.SoulCyan,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun BrowserActionOverlay(
    state: BrowserUiState,
    modifier: Modifier = Modifier
) {
    val cursorX by animateFloatAsState(
        targetValue = state.cursorX,
        animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing),
        label = "browser_cursor_x"
    )
    val cursorY by animateFloatAsState(
        targetValue = state.cursorY,
        animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing),
        label = "browser_cursor_y"
    )
    val ripple = remember { Animatable(1f) }
    LaunchedEffect(state.lastRippleId) {
        if (state.lastRippleId > 0L) {
            ripple.snapTo(0f)
            ripple.animateTo(1f, tween(durationMillis = 520, easing = FastOutSlowInEasing))
        }
    }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height

        // Active DOM element glowing bounding box
        state.highlightRect?.let { r ->
            val topLeft = Offset(r.left * w, r.top * h)
            val rectSize = Size((r.width * w).coerceAtLeast(8f), (r.height * h).coerceAtLeast(8f))
            drawRoundRect(
                color = HologramPalette.SoulCyan.copy(alpha = 0.16f),
                topLeft = topLeft,
                size = rectSize,
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
            )
            drawRoundRect(
                color = HologramPalette.SoulCyan.copy(alpha = 0.85f),
                topLeft = topLeft,
                size = rectSize,
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                style = Stroke(width = 1.4.dp.toPx())
            )
        }

        // Click ripple pulse ring
        val rp = ripple.value
        if (rp < 0.99f) {
            val center = Offset(state.rippleX * w, state.rippleY * h)
            drawCircle(
                color = HologramPalette.SkillsEmerald.copy(alpha = (1f - rp) * 0.72f),
                radius = (8f + rp * 28f).dp.toPx(),
                center = center,
                style = Stroke(width = (2.2f * (1f - rp) + 0.5f).dp.toPx())
            )
        }

        // Sleek glowing virtual pointer cursor
        if (state.cursorVisible) {
            val tip = Offset(cursorX * w, cursorY * h)
            drawCircle(
                color = HologramPalette.SoulCyan.copy(alpha = 0.35f),
                radius = 9.dp.toPx(),
                center = tip
            )
            val pointer = Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(tip.x + 12.dp.toPx(), tip.y + 8.dp.toPx())
                lineTo(tip.x + 5.dp.toPx(), tip.y + 10.dp.toPx())
                lineTo(tip.x + 2.dp.toPx(), tip.y + 16.dp.toPx())
                close()
            }
            drawPath(pointer, color = Color.White)
            drawPath(pointer, color = HologramPalette.SoulCyan, style = Stroke(width = 1.dp.toPx()))
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createHardenedWebView(
    context: android.content.Context,
    controller: JarvisBrowserController
): WebView {
    return WebView(context).apply {
        setBackgroundColor(android.graphics.Color.parseColor("#03060E"))
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        // Security hardening
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.userAgentString = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                controller.onProgressChanged(newProgress)
            }
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                if (scheme == "http" || scheme == "https") return false
                // Handle external schemes safely outside WebView
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri.toString())))
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (!url.isNullOrBlank()) controller.onPageStarted(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!url.isNullOrBlank()) controller.onPageFinished(url)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    controller.onLoadError(error?.description?.toString().orEmpty())
                }
            }
        }

        controller.attach(this)
        val initial = controller.state.value.currentUrl
        if (initial.isNotBlank()) loadUrl(initial)
    }
}
