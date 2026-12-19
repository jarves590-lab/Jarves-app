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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jarvis.assistant.service.JarvisAccessibilityService
import com.jarvis.assistant.service.JarvisController
import com.jarvis.assistant.ui.home.HomeScreen
import com.jarvis.assistant.ui.settings.AccessibilityExplainerView
import com.jarvis.assistant.ui.settings.ApiKeyEntryView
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
        TRAINING
    }

    private lateinit var controller: JarvisController
    private var showBatteryPrompt by mutableStateOf(false)
    private var showScreenMonitorPrompt by mutableStateOf(false)
    private var screenMonitorDismissedThisLaunch = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        controller.syncWakeWordServiceState()
        maybeShowBatteryPrompt()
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
            val transientError by controller.transientError.collectAsState()

            var route by remember { mutableStateOf(Route.HOME) }

            BackHandler(enabled = route != Route.HOME) {
                route = when (route) {
                    Route.API_KEY,
                    Route.VOICE_PICKER,
                    Route.ACCESSIBILITY_EXPLAINER,
                    Route.VOICE_LOCK,
                    Route.TRAINING -> Route.SETTINGS
                    Route.SETTINGS -> Route.HOME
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
                                onOrbTap = { controller.toggleManualSession() },
                                onOpenSettings = { route = Route.SETTINGS }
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
                                onBack = { route = Route.SETTINGS }
                            )
                        }
                    }

                    if (showScreenMonitorPrompt) {
                        ScreenMonitoringOverlay(
                            onEnable = {
                                showScreenMonitorPrompt = false
                                openAccessibilitySettings()
                            },
                            onDismiss = {
                                screenMonitorDismissedThisLaunch = true
                                showScreenMonitorPrompt = false
                            }
                        )
                    } else if (showBatteryPrompt) {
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
        updateScreenMonitorPromptState()
    }

    private fun updateScreenMonitorPromptState() {
        val enabled = JarvisAccessibilityService.isEnabled(this)
        if (enabled) {
            showScreenMonitorPrompt = false
        } else if (!screenMonitorDismissedThisLaunch) {
            showScreenMonitorPrompt = true
        }
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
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
            updateScreenMonitorPromptState()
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
private fun ScreenMonitoringOverlay(
    onEnable: () -> Unit,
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
                text = "screen monitoring",
                style = JarvisTypography.statusMono,
                color = palette.primary
            )
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "Enable Jarvis in Accessibility settings so screen monitoring and phone control start automatically whenever you open the app.",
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
                    text = "enable",
                    style = JarvisTypography.statusMono,
                    color = palette.primary,
                    modifier = Modifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onEnable
                        )
                        .padding(start = 12.dp, top = 6.dp, bottom = 6.dp)
                )
            }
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
