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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import com.jarvis.assistant.ui.theme.JarvisTypography
import com.jarvis.assistant.ui.theme.LocalJarvisPalette

/**
 * Monochrome screen to view, add, or remove persistent training rules and preferences.
 * Everything saved here is automatically injected into Jarvis's system prompt.
 */
@Composable
fun TrainingMemoryScreen(
    notes: List<String>,
    onAddNote: (String) -> Unit,
    onRemoveNote: (Int) -> Unit,
    onClearAll: () -> Unit,
    onBack: () -> Unit,
    onOpenMemoryVault: (() -> Unit)? = null
) {
    val palette = LocalJarvisPalette.current
    val onePx = with(LocalDensity.current) { 1.toDp() }
    var draft by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
        SettingsTopBar(title = "training", backLabel = "back", onBack = onBack)

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "Train Jarvis with rules, preferences, or facts. Jarvis also saves new lessons automatically when you teach or correct it by voice.",
            style = JarvisTypography.bodyLight,
            color = palette.secondary
        )

        if (onOpenMemoryVault != null) {
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(onePx, palette.divider)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onOpenMemoryVault
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "encrypted memory vault",
                    style = JarvisTypography.bodyLight,
                    color = palette.primary
                )
                Text(
                    text = "open",
                    style = JarvisTypography.statusMono,
                    color = palette.secondary
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .border(onePx, palette.divider)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                textStyle = JarvisTypography.bodyLight.copy(color = palette.primary),
                cursorBrush = SolidColor(palette.primary),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    if (draft.isEmpty()) {
                        Text(
                            text = "add training rule...",
                            style = JarvisTypography.bodyLight,
                            color = palette.secondary
                        )
                    }
                    inner()
                }
            )
            Text(
                text = "add",
                style = JarvisTypography.statusMono,
                color = palette.primary,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        val cleaned = draft.trim()
                        if (cleaned.isNotEmpty()) {
                            onAddNote(cleaned)
                            draft = ""
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }

        Spacer(modifier = Modifier.height(18.dp))

        if (notes.isEmpty()) {
            Text(
                text = "no saved training notes yet.",
                style = JarvisTypography.statusMono,
                color = palette.secondary
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(notes) { idx, note ->
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = note,
                                style = JarvisTypography.bodyLight,
                                color = palette.primary,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 12.dp)
                            )
                            Text(
                                text = "remove",
                                style = JarvisTypography.statusMono,
                                color = palette.secondary,
                                modifier = Modifier.clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) { onRemoveNote(idx) }
                            )
                        }
                        HairlineDivider()
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "clear all",
                style = JarvisTypography.statusMono,
                color = palette.secondary,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onClearAll() }
                    .padding(vertical = 8.dp)
            )
        }
    }
}
