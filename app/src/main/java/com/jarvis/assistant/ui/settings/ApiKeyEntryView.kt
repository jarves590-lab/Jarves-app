package com.jarvis.assistant.ui.settings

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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.live.GeminiLiveClient
import com.jarvis.assistant.ui.theme.JarvisTypography
import com.jarvis.assistant.ui.theme.LocalJarvisPalette
import kotlinx.coroutines.launch

/**
 * Monochrome Gemini API key entry view with paste, clear, live WebSocket test, save, and cancel.
 */
@Composable
fun ApiKeyEntryView(
    initialKey: String,
    onSave: (String) -> Unit,
    onClear: () -> Unit,
    onCancel: () -> Unit
) {
    val palette = LocalJarvisPalette.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val onePx = with(LocalDensity.current) { 1.toDp() }

    var draft by remember { mutableStateOf(initialKey) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
        SettingsTopBar(title = "api key", backLabel = "cancel", onBack = onCancel)

        Spacer(modifier = Modifier.height(28.dp))

        Text(
            text = "stored locally with hardware-backed encryption.",
            style = JarvisTypography.bodyLight,
            color = palette.secondary
        )

        Spacer(modifier = Modifier.height(20.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .border(onePx, palette.divider)
                .padding(horizontal = 14.dp, vertical = 16.dp)
        ) {
            if (draft.isEmpty()) {
                Text(
                    text = "paste gemini api key",
                    style = JarvisTypography.bodyLight,
                    color = palette.secondary
                )
            }
            BasicTextField(
                value = draft,
                onValueChange = {
                    draft = it.trim()
                    testStatus = null
                },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                textStyle = JarvisTypography.bodyLight.copy(color = palette.primary),
                cursorBrush = SolidColor(palette.primary),
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MonoTextAction("paste") {
                val clipText = clipboard.getText()?.text?.trim()
                if (!clipText.isNullOrEmpty()) {
                    draft = clipText
                    testStatus = null
                }
            }

            MonoTextAction("clear") {
                draft = ""
                testStatus = null
                onClear()
            }

            MonoTextAction(if (testing) "testing..." else "test") {
                if (testing || draft.isBlank()) {
                    if (draft.isBlank()) testStatus = "failed"
                    return@MonoTextAction
                }
                testing = true
                testStatus = null
                scope.launch {
                    val ok = GeminiLiveClient.testConnection(draft)
                    testStatus = if (ok) "ok" else "failed"
                    testing = false
                }
            }

            testStatus?.let { status ->
                Text(
                    text = status,
                    style = JarvisTypography.statusMono,
                    color = palette.primary
                )
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        HairlineDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 18.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            MonoTextAction("cancel", color = palette.secondary, onClick = onCancel)
            MonoTextAction("save", color = palette.primary) {
                onSave(draft)
            }
        }
    }
}

@Composable
private fun MonoTextAction(
    label: String,
    color: androidx.compose.ui.graphics.Color = LocalJarvisPalette.current.primary,
    onClick: () -> Unit
) {
    Text(
        text = label,
        style = JarvisTypography.statusMono,
        color = color,
        modifier = Modifier
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(vertical = 6.dp)
    )
}
