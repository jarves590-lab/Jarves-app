package com.jarvis.assistant.agent

import com.jarvis.assistant.memory.MemoryLayer
import com.jarvis.assistant.memory.MemoryVault

/**
 * Declarative checkpointed app playbooks for high-frequency multi-step flows.
 * Degrades gracefully when an app's UI changes and enriches dynamically from Procedural Memory.
 */
object AppPlaybooks {

    data class PlaybookCheckpoint(
        val stepNumber: Int,
        val actionSummary: String,
        val expectedScreenCue: String,
        val fallbackOnMismatch: String
    )

    data class Playbook(
        val id: String,
        val targetApp: String,
        val packageName: String,
        val checkpoints: List<PlaybookCheckpoint>,
        val learnedNotes: List<String> = emptyList()
    )

    private val BUILTIN_PLAYBOOKS: List<Playbook> = listOf(
        Playbook(
            id = "whatsapp_send_file",
            targetApp = "WhatsApp",
            packageName = "com.whatsapp",
            checkpoints = listOf(
                PlaybookCheckpoint(1, "Resolve recipient & file via transfer_file", "Recipient & file verified", "Ask user to disambiguate"),
                PlaybookCheckpoint(2, "Launch targeted ACTION_SEND or open matching WhatsApp chat", "Contact picker or chat header matches recipient", "Search recipient in top Search icon"),
                PlaybookCheckpoint(3, "Confirm attachment preview shows exact filename and tap Send", "Message bubble displays filename in recipient thread", "Call verify_file_delivery and retry once if unsent")
            )
        ),
        Playbook(
            id = "telegram_send_file",
            targetApp = "Telegram",
            packageName = "org.telegram.messenger",
            checkpoints = listOf(
                PlaybookCheckpoint(1, "Resolve recipient & file via transfer_file", "Recipient & file verified", "Ask user to disambiguate"),
                PlaybookCheckpoint(2, "Target ACTION_SEND to org.telegram.messenger and select recipient", "Chat title matches recipient", "Use Telegram Search button"),
                PlaybookCheckpoint(3, "Tap Send on file preview and verify bubble", "File bubble visible in thread", "Call verify_file_delivery")
            )
        ),
        Playbook(
            id = "messenger_send_file",
            targetApp = "Messenger",
            packageName = "com.facebook.orca",
            checkpoints = listOf(
                PlaybookCheckpoint(1, "Verify file <= 25 MB via transfer_file", "Size within 25 MB limit", "Suggest WhatsApp/Telegram if > 25 MB"),
                PlaybookCheckpoint(2, "Share via ACTION_SEND to Messenger and tap Send next to exact recipient", "Sent indicator next to recipient or chat bubble", "Open chat directly and attach")
            )
        ),
        Playbook(
            id = "gmail_send_file",
            targetApp = "Gmail",
            packageName = "com.google.android.gm",
            checkpoints = listOf(
                PlaybookCheckpoint(1, "Verify file <= 25 MB and recipient email/contact", "Compose screen in com.google.android.gm", "Ask for recipient email if missing"),
                PlaybookCheckpoint(2, "Fill To & Subject fields, confirm attachment chip shows filename, tap Send", "Returned to inbox or 'Sent' toast", "Inspect compose screen for invalid address")
            )
        ),
        Playbook(
            id = "gemini_prompt",
            targetApp = "Gemini",
            packageName = "com.google.android.apps.bard",
            checkpoints = listOf(
                PlaybookCheckpoint(1, "open_app('Gemini') and inspect_screen", "Editable prompt input visible at bottom", "Dismiss welcome tip if shown"),
                PlaybookCheckpoint(2, "type_text(..., submit=true) into prompt input", "User prompt bubble + response streaming", "Tap explicit Send icon at bottom-right"),
                PlaybookCheckpoint(3, "Wait until loading=false, read output, and save via create_file if requested", "Saved file in Downloads/Jarvis", "Generate & save directly via create_file fallback")
            )
        ),
        Playbook(
            id = "save_download",
            targetApp = "Downloads",
            packageName = "com.google.android.documentsui",
            checkpoints = listOf(
                PlaybookCheckpoint(1, "Create or save file via create_file to Downloads/Jarvis", "ok=true and size_bytes > 0", "Verify filename sanitization"),
                PlaybookCheckpoint(2, "Confirm saved filename via find_file", "File listed in Downloads/Jarvis", "Report exact path to user")
            )
        )
    )

    fun findPlaybook(goalOrApp: String, memoryVault: MemoryVault? = null): Playbook? {
        val q = goalOrApp.trim().lowercase()
        val base = BUILTIN_PLAYBOOKS.firstOrNull { pb ->
            q.contains(pb.id) || q.contains(pb.targetApp.lowercase()) || q.contains(pb.packageName.lowercase())
        } ?: return null

        val learned = memoryVault?.queryRelevant(
            query = "${base.targetApp} ${base.id}",
            layers = setOf(MemoryLayer.PROCEDURAL),
            topK = 4,
            touchUsed = false
        )?.map { it.record.content }.orEmpty()

        return base.copy(learnedNotes = learned)
    }

    fun allPlaybooks(): List<Playbook> = BUILTIN_PLAYBOOKS
}
