package com.jarvis.assistant.ui.settings

import android.content.Context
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
import androidx.compose.foundation.lazy.items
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
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.memory.MemoryLayer
import com.jarvis.assistant.memory.MemoryRecord
import com.jarvis.assistant.memory.SqliteMemoryBackend
import com.jarvis.assistant.tools.FileTools
import com.jarvis.assistant.ui.theme.JarvisTypography
import com.jarvis.assistant.ui.theme.LocalJarvisPalette

/**
 * Additive monochrome Memory Vault screen: view encrypted memories by layer,
 * edit inline, delete individual items, export JSON backup, pause/incognito toggle,
 * and verified hard wipe.
 */
@Composable
fun MemoryVaultScreen(
    prefs: JarvisPreferences,
    incognitoPaused: Boolean,
    onToggleIncognito: (Boolean) -> Unit,
    onBack: () -> Unit
) {
    val palette = LocalJarvisPalette.current
    val context: Context = LocalContext.current
    val onePx = with(LocalDensity.current) { 1.toDp() }
    val vault = remember(context) { SqliteMemoryBackend.getVault(context, prefs) }

    var selectedFilter by remember { mutableStateOf<MemoryLayer?>(null) }
    var refreshTick by remember { mutableStateOf(0) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var editDraft by remember { mutableStateOf("") }
    var confirmWipe by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val records: List<MemoryRecord> = remember(selectedFilter, refreshTick, incognitoPaused) {
        vault.listActiveRecords(selectedFilter)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
        SettingsTopBar(title = "memory vault", backLabel = "back", onBack = onBack)

        Spacer(modifier = Modifier.height(14.dp))

        Text(
            text = "Encrypted on-device AES-256 memory vault. Secrets are automatically blocked.",
            style = JarvisTypography.bodyLight,
            color = palette.secondary
        )

        Spacer(modifier = Modifier.height(14.dp))
        HairlineDivider()

        // Incognito / Pause switch
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { onToggleIncognito(!incognitoPaused) }
                .padding(vertical = 18.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "pause memory (incognito)",
                style = JarvisTypography.bodyLight,
                color = palette.primary
            )
            MonochromeSwitch(
                checked = incognitoPaused,
                onCheckedChange = onToggleIncognito
            )
        }
        HairlineDivider()

        Spacer(modifier = Modifier.height(12.dp))

        // Layer filter tabs
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            val filters: List<Pair<String, MemoryLayer?>> = listOf(
                "all" to null,
                "facts" to MemoryLayer.SEMANTIC,
                "episodes" to MemoryLayer.EPISODIC,
                "playbooks" to MemoryLayer.PROCEDURAL
            )
            for ((label, layer) in filters) {
                val active = selectedFilter == layer
                Text(
                    text = label,
                    style = JarvisTypography.statusMono,
                    color = if (active) palette.primary else palette.secondary,
                    modifier = Modifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { selectedFilter = layer }
                        .padding(vertical = 4.dp)
                )
            }
        }

        if (!statusMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = statusMessage.orEmpty(),
                style = JarvisTypography.statusMono,
                color = palette.primary
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (records.isEmpty()) {
            Text(
                text = "no stored memories in this view.",
                style = JarvisTypography.statusMono,
                color = palette.secondary,
                modifier = Modifier.weight(1f)
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(records, key = { it.id }) { rec ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (editingId == rec.id) {
                            BasicTextField(
                                value = editDraft,
                                onValueChange = { editDraft = it },
                                textStyle = JarvisTypography.bodyLight.copy(color = palette.primary),
                                cursorBrush = SolidColor(palette.primary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(onePx, palette.divider)
                                    .padding(10.dp)
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                horizontalArrangement = Arrangement.End
                            ) {
                                Text(
                                    text = "cancel",
                                    style = JarvisTypography.statusMono,
                                    color = palette.secondary,
                                    modifier = Modifier
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) { editingId = null }
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                                Text(
                                    text = "save",
                                    style = JarvisTypography.statusMono,
                                    color = palette.primary,
                                    modifier = Modifier
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) {
                                            val ok = vault.editRecord(rec.id, editDraft)
                                            statusMessage = if (ok) "memory updated." else "blocked: contains secret or empty."
                                            editingId = null
                                            refreshTick++
                                        }
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        } else {
                            Text(
                                text = "${rec.layer.name.lowercase()} · ${rec.category}",
                                style = JarvisTypography.statusMono,
                                color = palette.secondary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = rec.content,
                                    style = JarvisTypography.bodyLight,
                                    color = palette.primary,
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 12.dp)
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(
                                        text = "edit",
                                        style = JarvisTypography.statusMono,
                                        color = palette.secondary,
                                        modifier = Modifier.clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) {
                                            editingId = rec.id
                                            editDraft = rec.content
                                        }
                                    )
                                    Text(
                                        text = "delete",
                                        style = JarvisTypography.statusMono,
                                        color = palette.secondary,
                                        modifier = Modifier.clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) {
                                            val gone = vault.deleteById(rec.id)
                                            statusMessage = if (gone) "deleted permanently." else "delete failed."
                                            refreshTick++
                                        }
                                    )
                                }
                            }
                        }
                        HairlineDivider()
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "export json",
                style = JarvisTypography.statusMono,
                color = palette.primary,
                modifier = Modifier
                    .border(onePx, palette.divider)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        val json = vault.exportToJson()
                        val res = FileTools(context).createFile(
                            format = "json",
                            filename = "jarvis_memory_export.json",
                            title = "jarvis_memory_export",
                            content = json
                        )
                        val ok = res.get("ok")?.asBoolean == true
                        statusMessage = if (ok) "exported to Downloads/Jarvis/jarvis_memory_export.json" else "export failed."
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            )

            if (!confirmWipe) {
                Text(
                    text = "wipe all",
                    style = JarvisTypography.statusMono,
                    color = palette.secondary,
                    modifier = Modifier
                        .border(onePx, palette.divider)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { confirmWipe = true }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "cancel",
                        style = JarvisTypography.statusMono,
                        color = palette.secondary,
                        modifier = Modifier
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { confirmWipe = false }
                            .padding(horizontal = 8.dp, vertical = 10.dp)
                    )
                    Text(
                        text = "confirm wipe",
                        style = JarvisTypography.statusMono,
                        color = palette.primary,
                        modifier = Modifier
                            .border(onePx, palette.primary)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                vault.wipeAll()
                                prefs.clearTrainingNotes()
                                confirmWipe = false
                                statusMessage = "all memories wiped permanently."
                                refreshTick++
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    )
                }
            }
        }
    }
}
