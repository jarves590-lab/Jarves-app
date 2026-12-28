package com.jarvis.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import com.jarvis.assistant.data.AppUpdater
import com.jarvis.assistant.data.UpdateUiState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jarvis.assistant.service.JarvisController
import com.jarvis.assistant.ui.home.HomeScreen
import com.jarvis.assistant.ui.home.NeuralBrain3DScreen
import com.jarvis.assistant.ui.browser.BrowserScreen
import com.jarvis.assistant.ui.settings.AccessibilityExplainerView
import com.jarvis.assistant.ui.settings.ApiKeyEntryView
import com.jarvis.assistant.ui.settings.MemoryVaultScreen
import com.jarvis.assistant.ui.settings.SettingsScreen
import com.jarvis.assistant.ui.settings.TrainingMemoryScreen
import com.jarvis.assistant.ui.settings.VoiceLockScreen
import com.jarvis.assistant.ui.settings.VoicePickerScreen
import com.jarvis.assistant.ui.theme.JarvisTheme
import com.jarvis.assistant.ui.theme.JarvisTypography
import com.jarvis.assistant.ui.theme.LocalJarvisPalette

class MainActivity : ComponentActivity() {

    private enum class Route {
        HOME,
        SETTINGS,
        API_KEY,
        VOICE_PICKER,
        ACCESSIBILITY_EXPLAINER,
        VOICE_LOCK,
        TRAINING,
        MEMORY_VAULT,
        NEURAL_BRAIN,
        BROWSER
    }

    private lateinit var controller: JarvisController
    private var showBatteryPrompt by mutableStateOf(false)

    private var pendingStartAfterMicPerm = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        controller.syncWakeWordServiceState()
        maybeShowBatteryPrompt()
        if (pendingStartAfterMicPerm && results[Manifest.permission.RECORD_AUDIO] == true) {
            pendingStartAfterMicPerm = false
            controller.toggleManualSession()
        } else {
            pendingStartAfterMicPerm = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = JarvisController.getInstance(applicationContext)
        requestStartupPermissions()

        setContent {
            val isDark by controller.prefs.isDarkThemeFlow.collectAsState()
            val orbState by controller.orbState.collectAsState()
            val audioLevel by controller.audioLevel.collectAsState()
            val hasApiKey by controller.prefs.hasApiKeyFlow.collectAsState()
            val maskedKey by controller.prefs.maskedApiKeyFlow.collectAsState()
            val selectedVoice by controller.prefs.voiceFlow.collectAsState()
            val wakeWordEnabled by controller.prefs.wakeWordEnabledFlow.collectAsState()
            val voiceLockEnabled by controller.prefs.voiceLockEnabledFlow.collectAsState()
            val hasVoiceprint by controller.prefs.hasVoiceprintFlow.collectAsState()
            val trainingNotes by controller.prefs.trainingNotesFlow.collectAsState()
            val memoryIncognito by controller.prefs.memoryIncognitoFlow.collectAsState()
            val transientError by controller.transientError.collectAsState()

            var route by remember { mutableStateOf(Route.HOME) }
            val appUpdater = remember { AppUpdater(applicationContext) }
            val updateState by appUpdater.state.collectAsState()
            val updateScope = rememberCoroutineScope()
            LaunchedEffect(Unit) {
                appUpdater.checkForUpdate()
            }

            BackHandler(enabled = route != Route.HOME) {
                route = when (route) {
                    Route.MEMORY_VAULT -> Route.TRAINING
                    Route.API_KEY,
                    Route.VOICE_PICKER,
                    Route.ACCESSIBILITY_EXPLAINER,
                    Route.VOICE_LOCK,
                    Route.TRAINING -> Route.SETTINGS
                    Route.SETTINGS,
                    Route.BROWSER,
                    Route.NEURAL_BRAIN -> Route.HOME
                    Route.HOME -> Route.HOME
                }
            }

            JarvisTheme(isDark = isDark) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AnimatedContent(
                        targetState = route,
                        transitionSpec = {
                            fadeIn(animationSpec = tween(220)) togetherWith
                                fadeOut(animationSpec = tween(180))
                        },
                        label = "jarvis_nav"
                    ) { currentRoute ->
                        when (currentRoute) {
                            Route.HOME -> HomeScreen(
                                orbState = orbState,
                                audioLevel = audioLevel,
                                hasApiKey = hasApiKey,
                                transientError = transientError,
                                onOrbTap = {
                                    val hasMic = ContextCompat.checkSelfPermission(
                                        this@MainActivity,
                                        Manifest.permission.RECORD_AUDIO
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (!hasMic) {
                                        pendingStartAfterMicPerm = true
                                        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                                    } else {
                                        controller.toggleManualSession()
                                    }
                                },
                                onOpenSettings = { route = Route.SETTINGS },
                                onOpenMemory = { route = Route.NEURAL_BRAIN },
                                onOpenSkills = { route = Route.ACCESSIBILITY_EXPLAINER },
                                onOpenSoul = { route = Route.VOICE_PICKER }
                            )

                            Route.SETTINGS -> SettingsScreen(
                                maskedApiKey = maskedKey,
                                selectedVoice = selectedVoice,
                                wakeWordEnabled = wakeWordEnabled,
                                isDarkTheme = isDark,
                                voiceLockStatus = when {
                                    !hasVoiceprint -> "not set"
                                    voiceLockEnabled -> "on"
                                    else -> "off"
                                },
                                trainingNoteCount = trainingNotes.size,
                                onBack = { route = Route.HOME },
                                onOpenApiKey = { route = Route.API_KEY },
                                onOpenVoicePicker = { route = Route.VOICE_PICKER },
                                onToggleWakeWord = { enabled ->
                                    controller.prefs.setWakeWordEnabled(enabled)
                                    controller.syncWakeWordServiceState()
                                },
                                onToggleTheme = { dark ->
                                    controller.prefs.setDarkTheme(dark)
                                },
                                onOpenPhoneControlExplainer = {
                                    route = Route.ACCESSIBILITY_EXPLAINER
                                },
                                onOpenVoiceLock = { route = Route.VOICE_LOCK },
                                onOpenTraining = { route = Route.TRAINING }
                            )

                            Route.API_KEY -> ApiKeyEntryView(
                                initialKey = controller.prefs.getApiKey().orEmpty(),
                                onSave = { key ->
                                    controller.prefs.setApiKey(key)
                                    route = Route.SETTINGS
                                },
                                onClear = {
                                    controller.prefs.clearApiKey()
                                },
                                onCancel = { route = Route.SETTINGS }
                            )

                            Route.VOICE_PICKER -> VoicePickerScreen(
                                prefs = controller.prefs,
                                selectedVoice = selectedVoice,
                                onSelectVoice = { voice -> controller.prefs.setVoice(voice) },
                                onBack = { route = Route.SETTINGS }
                            )

                            Route.ACCESSIBILITY_EXPLAINER -> AccessibilityExplainerView(
                                onBack = { route = Route.SETTINGS }
                            )

                            Route.VOICE_LOCK -> VoiceLockScreen(
                                prefs = controller.prefs,
                                voiceLockEnabled = voiceLockEnabled,
                                hasVoiceprint = hasVoiceprint,
                                onPauseWakeWord = { controller.stopWakeWordOnly() },
                                onResumeWakeWord = { controller.ensureWakeListeningIfStandby() },
                                onBack = { route = Route.SETTINGS }
                            )

                            Route.TRAINING -> TrainingMemoryScreen(
                                notes = trainingNotes,
                                onAddNote = { note -> controller.prefs.addTrainingNote(note) },
                                onRemoveNote = { idx -> controller.prefs.removeTrainingNoteAt(idx) },
                                onClearAll = { controller.prefs.clearTrainingNotes() },
                                onBack = { route = Route.SETTINGS },
                                onOpenMemoryVault = { route = Route.MEMORY_VAULT }
                            )

                            Route.MEMORY_VAULT -> MemoryVaultScreen(
                                prefs = controller.prefs,
                                incognitoPaused = memoryIncognito,
                                onToggleIncognito = { paused -> controller.prefs.setMemoryIncognito(paused) },
                                onBack = { route = Route.TRAINING }
                            )
                            Route.NEURAL_BRAIN -> NeuralBrain3DScreen(
                                prefs = controller.prefs,
                                trainingNotes = trainingNotes,
                                onBack = { route = Route.HOME },
                                onOpenVault = { route = Route.MEMORY_VAULT }
                            )
                            Route.BROWSER -> BrowserScreen(
                                url = "https://www.google.com",
                                onBack = { route = Route.HOME }
                            )
                        }
                    }

                    when (val u = updateState) {
                        is UpdateUiState.Available -> {
                            UpdateBanner(
                                title = "Update available (${u.info.versionName})",
                                actionLabel = "Update",
                                onAction = { updateScope.launch { appUpdater.downloadAndInstall(u.info) } },
                                onDismiss = { appUpdater.dismiss(u.info) },
                                modifier = Modifier.align(Alignment.TopCenter)
                            )
                        }
                        is UpdateUiState.Downloading -> {
                            UpdateBanner(
                                title = "Downloading update… ${u.progressPct}%",
                                actionLabel = null,
                                onAction = {},
                                onDismiss = null,
                                modifier = Modifier.align(Alignment.TopCenter)
                            )
                        }
                        is UpdateUiState.Error -> {
                            UpdateBanner(
                                title = u.message,
                                actionLabel = "Retry",
                                onAction = { updateScope.launch { appUpdater.downloadAndInstall(u.info) } },
                                onDismiss = { appUpdater.dismiss(u.info) },
                                modifier = Modifier.align(Alignment.TopCenter)
                            )
                        }
                        UpdateUiState.Hidden -> Unit
                    }

                    if (showBatteryPrompt) {
                        BatteryExemptionOverlay(
                            onAllow = {
                                controller.prefs.markBatteryPromptShown()
                                showBatteryPrompt = false
                                openBatteryExemptionSettings()
                            },
                            onDismiss = {
                                controller.prefs.markBatteryPromptShown()
                                showBatteryPrompt = false
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        controller.syncWakeWordServiceState()
    }

    private fun requestStartupPermissions() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            controller.syncWakeWordServiceState()
            maybeShowBatteryPrompt()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun maybeShowBatteryPrompt() {
        if (!controller.prefs.isWakeWordEnabled() || controller.prefs.hasShownBatteryPrompt()) {
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            showBatteryPrompt = true
        } else {
            controller.prefs.markBatteryPromptShown()
        }
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryExemptionSettings() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }
}

@Composable
private fun BatteryExemptionOverlay(
    onAllow: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalJarvisPalette.current
    val onePx = with(LocalDensity.current) { 1.toDp() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background.copy(alpha = 0.88f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.background)
                .border(onePx, palette.divider)
                .padding(22.dp)
        ) {
            Text(
                text = "background wake word",
                style = JarvisTypography.statusMono,
                color = palette.primary
            )
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "Allow unrestricted battery use so Jarvis can keep listening for \"hey jarvis\" when the screen is off.",
                style = JarvisTypography.bodyLight,
                color = palette.secondary
            )
            Spacer(modifier = Modifier.height(22.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Text(
                    text = "later",
                    style = JarvisTypography.statusMono,
                    color = palette.secondary,
                    modifier = Modifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onDismiss
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
                Text(
                    text = "allow",
                    style = JarvisTypography.statusMono,
                    color = palette.primary,
                    modifier = Modifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onAllow
                        )
                        .padding(start = 12.dp, top = 6.dp, bottom = 6.dp)
                )
            }
        }
    }
}


@Composable
private fun UpdateBanner(
    title: String,
    actionLabel: String?,
    onAction: () -> Unit,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .safeDrawingPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xEB0A0F1D))
            .border(1.dp, Color(0x6600D2FF), RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = Color(0xFFF8FAFC),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        if (onDismiss != null) {
            Text(
                text = "Later",
                color = Color(0xFF94A3B8),
                fontSize = 11.sp,
                modifier = Modifier
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
        if (actionLabel != null) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Brush.horizontalGradient(listOf(Color(0xFF00C6FF), Color(0xFFB026FF))))
                    .clickable(onClick = onAction)
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(actionLabel, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
