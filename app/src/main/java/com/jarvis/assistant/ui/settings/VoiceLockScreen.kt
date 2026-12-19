package com.jarvis.assistant.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.ui.theme.JarvisTypography
import com.jarvis.assistant.ui.theme.LocalJarvisPalette
import com.jarvis.assistant.wake.SpeakerVerifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Monochrome screen to enroll the phone owner's voiceprint and toggle Voice Lock.
 * Only the enrolled voice can wake Jarvis or send commands when enabled.
 */
@Composable
fun VoiceLockScreen(
    prefs: JarvisPreferences,
    voiceLockEnabled: Boolean,
    hasVoiceprint: Boolean,
    onPauseWakeWord: () -> Unit,
    onResumeWakeWord: () -> Unit,
    onBack: () -> Unit
) {
    val palette = LocalJarvisPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val onePx = with(LocalDensity.current) { 1.toDp() }
    val verifier = remember { SpeakerVerifier() }

    var isRecording by remember { mutableStateOf(false) }
    var statusText by remember {
        mutableStateOf(
            if (hasVoiceprint) "owner voiceprint saved." else "not enrolled yet."
        )
    }

    val prompts = remember {
        listOf(
            "say: \"hey jarvis, open my phone\"",
            "say: \"hey jarvis, what time is it\"",
            "say: \"hey jarvis, create a file for me\""
        )
    }

    fun startEnrollment() {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            statusText = "microphone permission required."
            return
        }
        if (isRecording) return

        isRecording = true
        onPauseWakeWord()

        scope.launch {
            try {
                val embeddings = ArrayList<FloatArray>(3)
                for (i in 0 until 3) {
                    statusText = "recording ${i + 1}/3 — ${prompts[i]}"
                    delay(350L)
                    val pcm = withContext(Dispatchers.IO) {
                        verifier.recordSample(durationMs = 2_600L)
                    }
                    val emb = withContext(Dispatchers.IO) {
                        pcm?.let { verifier.extractEmbedding(it) }
                    }
                    if (emb == null) {
                        statusText = "sample ${i + 1} too quiet. please try again."
                        return@launch
                    }
                    embeddings.add(emb)
                    if (i < 2) {
                        statusText = "got ${i + 1}/3. get ready..."
                        delay(500L)
                    }
                }
                val avg = verifier.averageEmbeddings(embeddings)
                if (avg != null) {
                    prefs.setVoiceprint(avg)
                    statusText = "voice lock enrolled and active."
                } else {
                    statusText = "could not build voiceprint. try again."
                }
            } finally {
                isRecording = false
                onResumeWakeWord()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
        SettingsTopBar(title = "voice lock", backLabel = "back", onBack = onBack)

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            text = "Lock Jarvis to your own voice so nearby friends cannot trigger commands on your phone. Each phone can enroll its own owner voice.",
            style = JarvisTypography.bodyLight,
            color = palette.secondary
        )

        Spacer(modifier = Modifier.height(24.dp))
        HairlineDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = hasVoiceprint && !isRecording
                ) { prefs.setVoiceLockEnabled(!voiceLockEnabled) }
                .padding(vertical = 22.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "only my voice",
                style = JarvisTypography.bodyLight,
                color = palette.primary
            )
            MonochromeSwitch(
                checked = voiceLockEnabled && hasVoiceprint,
                onCheckedChange = { enabled ->
                    if (hasVoiceprint) {
                        prefs.setVoiceLockEnabled(enabled)
                    } else {
                        statusText = "enroll your voice first."
                    }
                }
            )
        }
        HairlineDivider()

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            text = statusText,
            style = JarvisTypography.statusMono,
            color = palette.primary
        )

        Spacer(modifier = Modifier.height(20.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = if (isRecording) "recording..." else if (hasVoiceprint) "re-record voice" else "enroll my voice",
                style = JarvisTypography.statusMono,
                color = palette.primary,
                modifier = Modifier
                    .border(onePx, palette.divider)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = !isRecording
                    ) { startEnrollment() }
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            )

            if (hasVoiceprint && !isRecording) {
                Text(
                    text = "clear",
                    style = JarvisTypography.statusMono,
                    color = palette.secondary,
                    modifier = Modifier
                        .border(onePx, palette.divider)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            prefs.clearVoiceprint()
                            statusText = "voiceprint cleared."
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }
        }
    }
}
