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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.ui.theme.JarvisTypography
import com.jarvis.assistant.ui.theme.LocalJarvisPalette

/**
 * Monochrome screen to toggle Busy Call Mode, set a default busy message for callers,
 * and review saved [CALL NOTE] summaries.
 */
@Composable
fun BusyCallScreen(
    prefs: JarvisPreferences,
    busyCallEnabled: Boolean,
    trainingNotes: List<String>,
    onToggleBusyCall: (Boolean) -> Unit,
    onSaveNote: (String) -> Unit,
    onClearCallNotes: () -> Unit,
    onBack: () -> Unit
) {
    val palette = LocalJarvisPalette.current
    val context = LocalContext.current
    val onePx = with(LocalDensity.current) { 1.toDp() }
    var busyMessage by remember { mutableStateOf(prefs.getBusyCallNote()) }

    val hasCallPerm = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ANSWER_PHONE_CALLS
    ) == PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED

    val callNotes = remember(trainingNotes) {
        trainingNotes.filter { it.startsWith("[CALL NOTE]", ignoreCase = true) }.asReversed()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
        SettingsTopBar(title = "busy call", backLabel = "back", onBack = onBack)

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "Only when ON, Jarvis auto-answers SIM, WhatsApp, and Messenger calls on speakerphone, greets callers naturally like you, and saves call notes.",
            style = JarvisTypography.bodyLight,
            color = palette.secondary
        )

        Spacer(modifier = Modifier.height(16.dp))
        HairlineDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { onToggleBusyCall(!busyCallEnabled) }
                .padding(vertical = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "busy call mode",
                style = JarvisTypography.bodyLight,
                color = palette.primary
            )
            MonochromeSwitch(
                checked = busyCallEnabled,
                onCheckedChange = onToggleBusyCall
            )
        }
        HairlineDivider()

        Spacer(modifier = Modifier.height(14.dp))

        if (!hasCallPerm) {
            Text(
                text = "note: phone permission will be requested when turning ON.",
                style = JarvisTypography.statusMono,
                color = palette.secondary
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        Text(
            text = "reason to tell callers",
            style = JarvisTypography.statusMono,
            color = palette.secondary
        )
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .border(onePx, palette.divider)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            BasicTextField(
                value = busyMessage,
                onValueChange = { busyMessage = it },
                textStyle = JarvisTypography.bodyLight.copy(color = palette.primary),
                cursorBrush = SolidColor(palette.primary),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    if (busyMessage.isEmpty()) {
                        Text(
                            text = "e.g. in a meeting until 8 PM",
                            style = JarvisTypography.bodyLight,
                            color = palette.secondary
                        )
                    }
                    inner()
                }
            )
            Text(
                text = "save",
                style = JarvisTypography.statusMono,
                color = palette.primary,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onSaveNote(busyMessage.trim()) }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }

        Spacer(modifier = Modifier.height(22.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "call notes (${callNotes.size})",
                style = JarvisTypography.statusMono,
                color = palette.secondary
            )
            if (callNotes.isNotEmpty()) {
                Text(
                    text = "clear",
                    style = JarvisTypography.statusMono,
                    color = palette.secondary,
                    modifier = Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onClearCallNotes() }
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (callNotes.isEmpty()) {
            Text(
                text = "no saved call notes yet.",
                style = JarvisTypography.statusMono,
                color = palette.secondary
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(callNotes) { _, note ->
                    Column {
                        Text(
                            text = note.removePrefix("[CALL NOTE]").trim(),
                            style = JarvisTypography.bodyLight,
                            color = palette.primary,
                            modifier = Modifier.padding(vertical = 10.dp)
                        )
                        HairlineDivider()
                    }
                }
            }
        }
    }
}
