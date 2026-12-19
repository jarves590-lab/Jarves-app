package com.jarvis.assistant.ui.settings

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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.data.JarvisConstants
import com.jarvis.assistant.ui.theme.JarvisTypography
import com.jarvis.assistant.ui.theme.LocalJarvisPalette

/**
 * Monochrome screen to choose a preset Gemini Live model or enter any custom model ID.
 */
@Composable
fun ModelPickerScreen(
    selectedModel: String,
    onSelectModel: (String) -> Unit,
    onBack: () -> Unit
) {
    val palette = LocalJarvisPalette.current
    val onePx = with(LocalDensity.current) { 1.toDp() }
    var customModel by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
        SettingsTopBar(title = "ai model", backLabel = "back", onBack = onBack)

        Spacer(modifier = Modifier.height(20.dp))
        HairlineDivider()

        JarvisConstants.ALL_MODELS.forEach { model ->
            val shortName = model.removePrefix("models/")
            val isSelected = model.equals(selectedModel, ignoreCase = true)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onSelectModel(model) }
                    .padding(vertical = 18.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = shortName,
                    style = JarvisTypography.bodyLight,
                    color = if (isSelected) palette.primary else palette.secondary,
                    modifier = Modifier.weight(1f).padding(end = 12.dp)
                )
                Text(
                    text = if (isSelected) "active" else "",
                    style = JarvisTypography.statusMono,
                    color = palette.primary
                )
            }
            HairlineDivider()
        }

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            text = "custom model id",
            style = JarvisTypography.statusMono,
            color = palette.secondary
        )

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .border(onePx, palette.divider)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            BasicTextField(
                value = customModel,
                onValueChange = { customModel = it },
                textStyle = JarvisTypography.bodyLight.copy(color = palette.primary),
                cursorBrush = SolidColor(palette.primary),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    if (customModel.isEmpty()) {
                        Text(
                            text = "e.g. gemini-3.1-flash-live-preview",
                            style = JarvisTypography.bodyLight,
                            color = palette.secondary
                        )
                    }
                    inner()
                }
            )
            Text(
                text = "use",
                style = JarvisTypography.statusMono,
                color = palette.primary,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        val cleaned = customModel.trim()
                        if (cleaned.isNotEmpty()) {
                            onSelectModel(cleaned)
                            customModel = ""
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }

        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = "active: ${selectedModel.removePrefix("models/")}",
            style = JarvisTypography.statusMono,
            color = palette.secondary
        )
    }
}
