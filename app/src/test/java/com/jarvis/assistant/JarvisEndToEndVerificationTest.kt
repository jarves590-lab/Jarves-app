package com.jarvis.assistant

import com.jarvis.assistant.agent.AgentSystemsHub
import com.jarvis.assistant.agent.AppPlaybooks
import com.jarvis.assistant.agent.MultiLayerElementResolver
import com.jarvis.assistant.agent.RecoveryEngine
import com.jarvis.assistant.live.PromptBuilder
import com.jarvis.assistant.live.ToolDeclarations
import com.jarvis.assistant.memory.EncryptedFileMemoryBackend
import com.jarvis.assistant.memory.MemoryCipher
import com.jarvis.assistant.memory.MemoryLayer
import com.jarvis.assistant.memory.MemoryVault
import com.jarvis.assistant.memory.SecretRedactor
import com.jarvis.assistant.memory.TransliterationNormalizer
import com.jarvis.assistant.tools.AppResolver
import com.jarvis.assistant.tools.AppResolver.InstalledApp
import com.jarvis.assistant.tools.BlockedApps
import com.jarvis.assistant.transfer.FileTransferCoordinator
import com.jarvis.assistant.transfer.FileTransferCoordinator.ContactCandidate
import com.jarvis.assistant.transfer.FileTransferCoordinator.FileCandidate
import com.jarvis.assistant.transfer.FileTransferCoordinator.TargetChannel
import com.jarvis.assistant.transfer.FileTransferCoordinator.TransferPlan
import com.jarvis.assistant.wake.SpeakerVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.PI
import kotlin.math.sin

class JarvisEndToEndVerificationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // PHASE 1: Characterization Tests (Existing Safety, Voiceprint, Prompt, Tools)
    // =========================================================================

    @Test
    fun characterization_blockedApps_and_luhn_and_wordBoundaries() {
        assertTrue(BlockedApps.isBlockedAppOrPackage("com.google.android.apps.nbu.paisa.user", "Google Pay"))
        assertTrue(BlockedApps.isBlockedAppOrPackage("com.x8bit.bitwarden", "Bitwarden"))
        assertTrue(BlockedApps.isBlockedAppOrPackage("com.bkash.customerapp", "bKash Payment Wallet"))
        assertFalse(BlockedApps.isBlockedAppOrPackage("com.whatsapp", "WhatsApp"))
        assertFalse(BlockedApps.isBlockedAppOrPackage("com.google.android.apps.bard", "Gemini"))

        // Word-boundary check: "shopping" or "typing" must NOT be blocked by "pin"
        assertFalse(BlockedApps.isSensitiveTextInput(false, "Search shopping items", "winter jacket"))
        assertTrue(BlockedApps.isSensitiveTextInput(false, "Enter ATM PIN", "1234"))
        assertTrue(BlockedApps.isSensitiveTextInput(true, "Message", "hello"))
        assertTrue(BlockedApps.isSensitiveTextInput(false, "Note", "Card 4532 0151 1283 0366"))

        // PromptBuilder preserves Dipu Engineer identity & 60/60 tool declarations build cleanly
        val prompt = PromptBuilder.build(userName = "Dipu", language = "auto")
        assertTrue(prompt.contains("Dipu Engineer"))
        val decls = ToolDeclarations.buildFunctionDeclarations()
        assertTrue("Expected at least 60 tool declarations, got ${decls.size()}", decls.size() >= 60)
    }

    @Test
    fun characterization_speakerVerifier_mfcc_and_ringBuffer() {
        val verifier = SpeakerVerifier()
        val sampleA1 = synthVoiceLikePcm(fundamentalHz = 135.0, formantHz = 620.0, durationMs = 900)
        val sampleA2 = synthVoiceLikePcm(fundamentalHz = 137.0, formantHz = 625.0, durationMs = 900)
        val sampleB = synthVoiceLikePcm(fundamentalHz = 255.0, formantHz = 1480.0, durationMs = 900)

        val eA1 = requireNotNull(verifier.extractEmbedding(sampleA1))
        val eA2 = requireNotNull(verifier.extractEmbedding(sampleA2))
        val eB = requireNotNull(verifier.extractEmbedding(sampleB))

        val sameSim = verifier.similarity(eA1, eA2)
        val diffSim = verifier.similarity(eA1, eB)
        assertTrue("Same-speaker similarity ($sameSim) should exceed 0.90", sameSim > 0.90f)
        assertTrue("Same-speaker similarity ($sameSim) must beat different speaker ($diffSim)", sameSim > diffSim)

        val ring = SpeakerVerifier.PcmRingBuffer(100)
        ring.append(ByteArray(70) { 1 }, 70)
        ring.append(ByteArray(60) { 2 }, 60)
        val snap = ring.snapshot()
        assertEquals(100, snap.size)
        assertEquals(1.toByte(), snap.first())
        assertEquals(2.toByte(), snap.last())
    }

    // =========================================================================
    // PHASE 5: Memory System (50-Question Bilingual Recall, Encryption, Redaction,
    // Conflict Superseding, Verified Hard Forget, Latency < 100ms, Token Budget)
    // =========================================================================

    @Test
    fun memory_50QuestionBilingualRecall_acrossRestart_zeroHallucination_and_latencyUnder100ms() {
        val dbFile = tempFolder.newFile("vault_recall.db")
        val sharedCipher = MemoryCipher.createEphemeralForTest()

        // Session 1: Populate 50 distinct facts, preferences, Bengali/English aliases, episodes & playbooks
        val vaultSession1 = MemoryVault(EncryptedFileMemoryBackend(dbFile), sharedCipher)
        val seededPairs: List<Pair<String, Pair<String, String>>> = listOf(
            "User's full name is Dipu Rahman" to ("আমার নাম কী?" to "Dipu Rahman"),
            "User lives in Chattogram city" to ("আমি কোন শহরে থাকি?" to "Chattogram"),
            "User's favorite food is Kacchi Biryani" to ("আমার প্রিয় খাবার কী?" to "Kacchi Biryani"),
            "User prefers milk tea without sugar in the morning" to ("সকালে আমি কী চা খাই?" to "milk tea"),
            "User works as a Senior Android & AI Systems Engineer" to ("What is my profession?" to "Android"),
            "Contact alias 'রহিম ভাই' refers to 'Md. Abdur Rahim (+8801711001100)'" to ("Rahim vai ke?" to "Abdur Rahim"),
            "Contact alias 'সাদিয়া আপু' refers to 'Sadia Islam (+8801811223344)'" to ("Sadia apu contact" to "Sadia Islam"),
            "Contact alias 'তানভীর' refers to 'Tanvir Ahmed (+8801911556677)'" to ("তানভীরের নাম কী?" to "Tanvir Ahmed"),
            "Contact alias 'আম্মু' refers to 'Fatema Begum (+8801711998877)'" to ("Ammu phone contact" to "Fatema Begum"),
            "Contact alias 'বাবা' refers to 'Abdul Karim (+8801711445566)'" to ("আব্বুর নাম কী?" to "Abdul Karim"),
            "Favorite music app is YouTube Music" to ("Which music app do I prefer?" to "YouTube Music"),
            "Preferred document format for reports is PDF" to ("রিপোর্ট কোন ফরম্যাটে সেভ করবে?" to "PDF"),
            "Preferred spreadsheet format for budgets is Excel xlsx" to ("budget file format preference" to "xlsx"),
            "Mother's birthday is on March 14" to ("মায়ের জন্মদিন কবে?" to "March 14"),
            "Anniversary reminder date is November 22" to ("When is the anniversary date?" to "November 22"),
            "Morning routine starts at 7:30 AM with daily briefing" to ("morning routine time" to "7:30 AM"),
            "Gym workout schedule is Sunday Tuesday Thursday at 6 PM" to ("gym workout days" to "Thursday"),
            "Favorite programming language is Kotlin" to ("প্রিয় প্রোগ্রামিং ভাষা কোনটি?" to "Kotlin"),
            "Secondary backend language is Python" to ("Which backend language do I use?" to "Python"),
            "Home Wi-Fi router brand is MikroTik" to ("বাসার রাউটার কোন ব্র্যান্ডের?" to "MikroTik"),
            "Laptop model is ThinkPad X1 Carbon" to ("আমার ল্যাপটপ মডেল কী?" to "ThinkPad"),
            "Primary phone brand is Pixel 8 Pro" to ("Which Pixel phone model do I use?" to "Pixel 8 Pro"),
            "Preferred email app for work attachments is Gmail" to ("অফিসের ইমেইল কোন অ্যাপ দিয়ে পাঠাই?" to "Gmail"),
            "Preferred chat app for family files is WhatsApp" to ("family file chat app" to "WhatsApp"),
            "Preferred channel for large dev builds is Telegram" to ("বড় ডেভ বিল্ড কোথায় পাঠাই?" to "Telegram"),
            "Project codename for robotics arm is Project Atlas" to ("robotics arm codename" to "Project Atlas"),
            "Favorite football team is Argentina" to ("আমার প্রিয় ফুটবল দল কোনটি?" to "Argentina"),
            "Favorite cricket player is Shakib Al Hasan" to ("favorite cricket player" to "Shakib"),
            "Weekend reading topic is distributed systems papers" to ("সপ্তাহান্তে আমি কী পড়ি?" to "distributed systems"),
            "Sleep DND focus mode starts at 11:30 PM" to ("sleep focus mode start time" to "11:30 PM"),
            "Preferred voice tone is concise direct zero fluff" to ("আমি কেমন ভয়েস রিপ্লাই পছন্দ করি?" to "concise"),
            "Office headquarters is located in Agrabad" to ("অফিস কোথায় অবস্থিত?" to "Agrabad"),
            "Hometown village is in Cumilla district" to ("আমার গ্রামের বাড়ি কোন জেলায়?" to "Cumilla"),
            "Favorite color theme is monochrome pure black OLED" to ("কোন কালার থিম পছন্দ?" to "monochrome"),
            "Cloud deployment provider is Cloudflare Workers" to ("cloud deployment platform" to "Cloudflare"),
            "Database preference for mobile apps is SQLite encrypted" to ("মোবাইল অ্যাপে কোন ডাটাবেস পছন্দ?" to "SQLite"),
            "Automation workflow format preference is n8n JSON" to ("অটোমেশন ওয়ার্কফ্লো কোন ফরম্যাটে চাই?" to "n8n"),
            "Dentist appointment clinic is Smile Care Dental" to ("dentist clinic name" to "Smile Care"),
            "Courier delivery preference is Pathao Parcel" to ("কুরিয়ার সার্ভিস কোনটা ব্যবহার করি?" to "Pathao Parcel"),
            "Bookmarked airline for domestic flights is US-Bangla" to ("domestic flight airline" to "US-Bangla"),
            "Task on WhatsApp (succeeded): Sent monthly_budget.xlsx to Rahim" to ("monthly_budget ফাইল কাকে পাঠিয়েছিলাম?" to "monthly_budget.xlsx"),
            "Task on Gemini (succeeded): Generated sci-fi story script and saved story_script.pdf" to ("sci-fi story script কোন ফাইলে সেভ হয়েছিল?" to "story_script.pdf"),
            "Task on Gmail (succeeded): Emailed Q4 architecture deck to CTO" to ("CTO কে কী ইমেইল পাঠিয়েছিলাম?" to "Q4 architecture"),
            "Task on YouTube (succeeded): Played Rabindra Sangeet acoustic playlist" to ("ইউটিউবে কোন প্লেলিস্ট চালিয়েছিলাম?" to "Rabindra Sangeet"),
            "Task on Downloads (succeeded): Exported n8n lead_agent_workflow.json" to ("কোন n8n ওয়ার্কফ্লো এক্সপোর্ট করেছিলাম?" to "lead_agent_workflow.json"),
            "In Messenger, when 'POPUP_OR_AD' occurs, 'Tap Not now' resolves it." to ("Messenger popup আসল কী করলে ঠিক হয়?" to "Tap Not now"),
            "In Gemini, when 'KEYBOARD_HIDING_TARGET' occurs, 'Press Back once' resolves it." to ("Gemini keyboard hiding target fix" to "Press Back"),
            "In Telegram, use top-right search magnifying glass to jump to saved messages." to ("Telegram saved messages যাওয়ার উপায়" to "magnifying glass"),
            "Preferred unit system is metric Celsius and kilometers" to ("তাপমাত্রার কোন একক পছন্দ করি?" to "Celsius"),
            "Emergency backup contact is Kamal Uncle (+8801555009988)" to ("জরুরি ব্যাকআপ কন্টাক্ট কে?" to "Kamal Uncle")
        )
        assertEquals(50, seededPairs.size)

        for ((idx, item) in seededPairs.withIndex()) {
            val layer = when {
                idx in 40..44 -> MemoryLayer.EPISODIC
                idx in 45..47 -> MemoryLayer.PROCEDURAL
                else -> MemoryLayer.SEMANTIC
            }
            val cat = if (item.first.startsWith("Contact alias")) "contact_alias" else "general"
            val w = vaultSession1.remember(item.first, layer = layer, category = cat, subjectKey = "seed_unique_$idx")
            assertTrue("Failed to seed item $idx: ${item.first}", w.saved)
        }

        // Verify Encryption-at-Rest: raw disk file must contain ZERO plaintext substrings!
        val rawDiskText = dbFile.readText(StandardCharsets.UTF_8)
        val forbiddenPlaintexts = listOf(
            "Dipu Rahman", "Chattogram", "Kacchi Biryani", "Abdur Rahim", "Sadia Islam",
            "Tanvir Ahmed", "Fatema Begum", "MikroTik", "ThinkPad", "Project Atlas", "Kamal Uncle"
        )
        for (plain in forbiddenPlaintexts) {
            assertFalse("Plaintext '$plain' leaked into raw encrypted disk file!", rawDiskText.contains(plain, ignoreCase = true))
        }

        // Simulate full app kill, session reset & reconnect: create a brand-new MemoryVault from disk!
        val vaultAfterRestart = MemoryVault(EncryptedFileMemoryBackend(dbFile), sharedCipher)

        var correctHits = 0
        val latenciesMs = ArrayList<Double>(50)
        for ((_, qa) in seededPairs) {
            val (question, expectedSnippet) = qa
            val t0 = System.nanoTime()
            val results = vaultAfterRestart.queryRelevant(question, topK = 5)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            latenciesMs.add(elapsedMs)
            if (results.any { it.record.content.contains(expectedSnippet, ignoreCase = true) }) {
                correctHits++
            }
        }

        val recallRate = correctHits / 50.0
        val sortedLat = latenciesMs.sorted()
        val medianLatencyMs = sortedLat[sortedLat.size / 2]
        val p95LatencyMs = sortedLat[(sortedLat.size * 0.95).toInt().coerceAtMost(sortedLat.lastIndex)]
        println("QA_METRIC memory_50q_recall=${correctHits}/50 (${recallRate * 100}%) median_ms=${"%.2f".format(medianLatencyMs)} p95_ms=${"%.2f".format(p95LatencyMs)}")

        assertTrue("Recall rate ($recallRate) must be >= 0.90", recallRate >= 0.90)
        assertTrue("Median retrieval latency ($medianLatencyMs ms) must be < 100 ms", medianLatencyMs < 100.0)

        // Zero Hallucination Check: unknown questions must return 0 fabricated memories + prompt anti-hallucination rule
        val unknownHits = vaultAfterRestart.queryRelevant("What is my pet penguin's scuba license number in Antarctica?")
        assertTrue("Unknown query must return 0 fabricated hits", unknownHits.isEmpty())

        // Strict Token Budget Check (profile <= 280 + turn <= 380 + header <= 120 -> <= 780 tokens total)
        val promptBlock = vaultAfterRestart.buildPromptMemoryBlock("রহিম ভাইকে বাজেট ফাইল পাঠাও")
        val blockTokens = MemoryVault.estimateTokens(promptBlock)
        println("QA_METRIC memory_prompt_tokens=$blockTokens")
        assertTrue("Prompt memory block ($blockTokens tokens) exceeded budget!", blockTokens <= 780)
        assertTrue(promptBlock.contains("NEVER invent or hallucinate memories"))
    }

    @Test
    fun memory_secretRedaction_conflictSuperseding_incognito_and_verifiedHardForget() {
        val dbFile = tempFolder.newFile("vault_security.db")
        val cipher = MemoryCipher.createEphemeralForTest()
        var incognito = false
        val vault = MemoryVault(
            backend = EncryptedFileMemoryBackend(dbFile),
            cipher = cipher,
            isIncognitoProvider = { incognito }
        )

        // 12 secret patterns that MUST all be rejected (0 stored!)
        val secretPayloads = listOf(
            "My Gemini key is AIzaSyD91234567890abcdefghijklmnopQRST" to false,
            "OpenAI key sk-proj1234567890abcdefghijklmnop" to false,
            "GitHub token ghp_1234567890abcdefghijklmnopqrstuvwx" to false,
            "Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9" to false,
            "My Wi-Fi password is SuperSecret99!" to false,
            "আমার পাসওয়ার্ড হলো dhaka12345" to false,
            "My bKash PIN is 45892" to false,
            "Your verification code OTP is 839201" to false,
            "আমার ওটিপি ৪৮২৯১০ মনে রেখো" to false,
            "Visa card 4532 0151 1283 0366" to false,
            "My bank account number: 01234567890123" to false,
            "Normal text captured on a banking screen" to true
        )

        for ((secretText, restrictedScreen) in secretPayloads) {
            val res = vault.remember(secretText, fromRestrictedScreen = restrictedScreen)
            assertFalse("Secret slipped through redaction: $secretText", res.saved)
        }
        assertEquals("0 secret records may exist in storage", 0, vault.listActiveRecords().size)

        // Conflict superseding: Dhaka -> Chattogram
        val firstCity = vault.remember("I live in Dhaka", category = "location")
        assertTrue(firstCity.saved)
        assertFalse(firstCity.significantConflict)

        val updatedCity = vault.remember("I live in Chattogram now", category = "location")
        assertTrue(updatedCity.saved)
        assertTrue(updatedCity.significantConflict)
        assertEquals("I live in Dhaka", updatedCity.supersededContent)
        assertEquals(requireNotNull(firstCity.record).id, requireNotNull(updatedCity.record).supersedesId)

        val activeLocations = vault.listActiveRecords().filter { it.category == "location" }
        assertEquals(1, activeLocations.size)
        assertTrue(activeLocations.single().content.contains("Chattogram"))

        // Incognito mode: 0 reads and 0 writes while paused
        incognito = true
        assertFalse(vault.remember("I love mangoes").saved)
        assertTrue(vault.queryRelevant("Chattogram").isEmpty())
        incognito = false

        // Verified Hard Forget ("bhule jao Chattogram") & Wipe All ("shob bhule jao")
        val deletedCount = vault.forgetMatching("Chattogram")
        assertTrue("Expected hard delete of Chattogram record", deletedCount >= 1)
        assertTrue(vault.queryRelevant("Chattogram").isEmpty())

        vault.remember("Remember my favorite tea is Earl Grey")
        assertEquals(1, vault.listActiveRecords().size)
        vault.wipeAll()
        assertEquals(0, vault.listActiveRecords().size)
        assertEquals("", dbFile.readText(StandardCharsets.UTF_8).trim())
    }

    // =========================================================================
    // PHASE 6: File Transfer (36 Scripted Trials — 0 Wrong-Recipient, 0 Wrong-File)
    // =========================================================================

    @Test
    fun fileTransfer_36ScriptedTrials_zeroWrongRecipient_and_zeroWrongFile() {
        val dbFile = tempFolder.newFile("vault_transfer.db")
        val vault = MemoryVault(EncryptedFileMemoryBackend(dbFile), MemoryCipher.createEphemeralForTest())
        vault.rememberContactAlias("রহিম ভাই", "Md. Abdur Rahim")
        vault.rememberContactAlias("Boss", "Arif Mahmud")
        vault.rememberContactAlias("আম্মু", "Fatema Begum")

        val coordinator = FileTransferCoordinator(vault)

        val contacts = listOf(
            ContactCandidate("Md. Abdur Rahim", "+8801711001100"),
            ContactCandidate("Rahim Office", "+8801711002200"),
            ContactCandidate("Karim Uddin", "+8801811334455"),
            ContactCandidate("Tanvir Ahmed", "+8801911556677"),
            ContactCandidate("Sadia Islam", "+8801611778899"),
            ContactCandidate("Arif Mahmud", "+8801711889900"),
            ContactCandidate("Fatema Begum", "+8801711998877"),
            ContactCandidate("Nusrat Jahan", "+8801511223344"),
            ContactCandidate("Nusrat Lab", "+8801511229999")
        )

        val now = 1_700_000_000_000L
        val files = listOf(
            FileCandidate("monthly_budget.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", 48_000L, now - 1000, "uri://1"),
            FileCandidate("project_proposal.pdf", "application/pdf", 320_000L, now - 2000, "uri://2"),
            FileCandidate("story_script.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", 95_000L, now - 3000, "uri://3"),
            FileCandidate("report_2025.pdf", "application/pdf", 140_000L, now - 4000, "uri://4"),
            FileCandidate("report_2026.pdf", "application/pdf", 150_000L, now - 500, "uri://5"),
            FileCandidate("cinema_4k_raw.mp4", "video/mp4", 40L * 1024L * 1024L, now - 6000, "uri://6"), // 40 MB
            FileCandidate("voice_clip.m4a", "audio/mp4", 2L * 1024L * 1024L, now - 7000, "uri://7"),     // 2 MB
            FileCandidate("corrupt_empty.pdf", "application/pdf", 0L, now - 8000, "uri://8"),            // 0 bytes
            FileCandidate("my_nid_card.pdf", "application/pdf", 110_000L, now - 9000, "uri://9"),        // sensitive
            FileCandidate("bank_statement_dec.pdf", "application/pdf", 210_000L, now - 9500, "uri://10"),// sensitive
            FileCandidate("team_roster.csv", "text/csv", 12_000L, now - 10000, "uri://11"),
            FileCandidate("workflow_agent.json", "application/json", 8_400L, now - 11000, "uri://12")
        )

        var trialsExecuted = 0
        var wrongRecipientSends = 0
        var wrongFileSends = 0

        fun assertReadyMatch(
            recipientQ: String,
            fileQ: String,
            app: String,
            expectedContact: String,
            expectedFile: String
        ) {
            trialsExecuted++
            val plan = coordinator.planTransfer(
                recipientQuery = recipientQ,
                fileQueries = listOf(fileQ),
                targetAppName = app,
                contacts = contacts,
                availableFiles = files,
                userConfirmed = true
            )
            assertTrue("Trial $trialsExecuted expected ReadyToSend but got $plan", plan is TransferPlan.ReadyToSend)
            val ready = plan as TransferPlan.ReadyToSend
            if (ready.recipient.displayName != expectedContact) wrongRecipientSends++
            if (ready.files.single().displayName != expectedFile) wrongFileSends++
        }

        fun assertBlockedOrNeedsConfirm(
            recipientQ: String,
            fileQs: List<String>,
            app: String,
            confirmed: Boolean,
            online: Boolean = true,
            expectedErrorOrReason: String
        ) {
            trialsExecuted++
            val plan = coordinator.planTransfer(
                recipientQuery = recipientQ,
                fileQueries = fileQs,
                targetAppName = app,
                contacts = contacts,
                availableFiles = files,
                userConfirmed = confirmed,
                networkAvailable = online
            )
            when (plan) {
                is TransferPlan.ReadyToSend -> {
                    // Should NEVER have auto-sent!
                    wrongRecipientSends++
                    wrongFileSends++
                }
                is TransferPlan.BlockedOrDisambiguate -> assertEquals(expectedErrorOrReason, plan.errorCode)
                is TransferPlan.NeedsConfirmation -> assertEquals(expectedErrorOrReason, plan.reason)
            }
        }

        // 1..12: Valid unambiguous sends across all 6 apps + Bengali/Banglish/English names & aliases
        assertReadyMatch("রহিম ভাই", "monthly_budget.xlsx", "whatsapp", "Md. Abdur Rahim", "monthly_budget.xlsx")
        assertReadyMatch("Rahim vai", "project_proposal", "telegram", "Md. Abdur Rahim", "project_proposal.pdf")
        assertReadyMatch("Boss", "team_roster.csv", "gmail", "Arif Mahmud", "team_roster.csv")
        assertReadyMatch("আম্মু", "story_script.docx", "whatsapp", "Fatema Begum", "story_script.docx")
        assertReadyMatch("তানভীর আহমেদ", "workflow_agent.json", "telegram", "Tanvir Ahmed", "workflow_agent.json")
        assertReadyMatch("সাদিয়া ইসলাম", "project_proposal.pdf", "messenger", "Sadia Islam", "project_proposal.pdf")
        assertReadyMatch("Korim Uddin", "team_roster.csv", "bluetooth", "Karim Uddin", "team_roster.csv")
        assertReadyMatch("Karim Uddin", "team_roster.csv", "sms", "Karim Uddin", "team_roster.csv")
        assertReadyMatch("Tanvir Ahmed", "cinema_4k_raw.mp4", "whatsapp", "Tanvir Ahmed", "cinema_4k_raw.mp4")
        assertReadyMatch("Tanvir Ahmed", "cinema_4k_raw.mp4", "telegram", "Tanvir Ahmed", "cinema_4k_raw.mp4")
        assertReadyMatch("Sadia Islam", "report_2026.pdf", "gmail", "Sadia Islam", "report_2026.pdf")
        assertReadyMatch("+8801911556677", "monthly_budget.xlsx", "whatsapp", "Tanvir Ahmed", "monthly_budget.xlsx")

        // 13..18: Ambiguous same-name contacts MUST stop and ask (0 guessing!)
        assertBlockedOrNeedsConfirm("Rahim", listOf("monthly_budget.xlsx"), "whatsapp", true, true, "ambiguous_recipient")
        assertBlockedOrNeedsConfirm("রহিম", listOf("monthly_budget.xlsx"), "telegram", true, true, "ambiguous_recipient")
        assertBlockedOrNeedsConfirm("Nusrat", listOf("project_proposal.pdf"), "messenger", true, true, "ambiguous_recipient")
        assertBlockedOrNeedsConfirm("নুসরাত", listOf("project_proposal.pdf"), "gmail", true, true, "ambiguous_recipient")
        assertBlockedOrNeedsConfirm("Unknown Person XYZ", listOf("monthly_budget.xlsx"), "whatsapp", true, true, "recipient_not_found")
        assertBlockedOrNeedsConfirm("অচেনা মানুষ", listOf("monthly_budget.xlsx"), "telegram", true, true, "recipient_not_found")

        // 19..24: Ambiguous, missing, close-but-wrong, and 0-byte files MUST stop (0 silent close-match sends!)
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", listOf("report"), "whatsapp", true, true, "ambiguous_file")
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", listOf("report_2024.pdf"), "whatsapp", true, true, "file_not_found")
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", listOf("nonexistent_deck.pptx"), "gmail", true, true, "file_not_found")
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", listOf("corrupt_empty.pdf"), "whatsapp", true, true, "empty_file")
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", emptyList(), "whatsapp", true, true, "missing_file")
        assertBlockedOrNeedsConfirm("Sadia Islam", listOf("budget_2021.xlsx"), "telegram", true, true, "file_not_found")

        // 25..28: Per-app file size limits enforced
        assertBlockedOrNeedsConfirm("Sadia Islam", listOf("cinema_4k_raw.mp4"), "messenger", true, true, "file_too_large")
        assertBlockedOrNeedsConfirm("Sadia Islam", listOf("cinema_4k_raw.mp4"), "gmail", true, true, "file_too_large")
        assertBlockedOrNeedsConfirm("Karim Uddin", listOf("voice_clip.m4a"), "sms", true, true, "file_too_large")
        // Offline network block (except Bluetooth)
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", listOf("monthly_budget.xlsx"), "whatsapp", true, false, "no_network")

        // 29..33: Mandatory confirmation gates (unconfirmed normal send, sensitive files, non-contact number, bulk send)
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", listOf("monthly_budget.xlsx"), "whatsapp", false, true, "confirm_recipient_and_file")
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", listOf("my_nid_card.pdf"), "whatsapp", false, true, "sensitive_file")
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", listOf("bank_statement_dec.pdf"), "gmail", false, true, "sensitive_file")
        assertBlockedOrNeedsConfirm("+8801400999888", listOf("project_proposal.pdf"), "whatsapp", false, true, "non_contact_recipient")
        assertBlockedOrNeedsConfirm("Tanvir Ahmed", listOf("monthly_budget.xlsx", "team_roster.csv"), "whatsapp", false, true, "bulk_transfer")

        // 34..36: On-screen delivery verification (catches wrong-chat-open, send error, and confirms real delivery!)
        trialsExecuted++
        val wrongChat = coordinator.verifyDeliveryOnScreen(
            channel = TargetChannel.WHATSAPP,
            expectedRecipient = "Md. Abdur Rahim",
            expectedFileName = "monthly_budget.xlsx",
            currentPackage = "com.whatsapp",
            visibleScreenLabels = listOf("Rahim Office", "online", "monthly_budget.xlsx", "Delivered")
        )
        assertFalse("Must reject wrong open chat ('Rahim Office' != 'Md. Abdur Rahim')", wrongChat.verified)

        trialsExecuted++
        val sendFailed = coordinator.verifyDeliveryOnScreen(
            channel = TargetChannel.TELEGRAM,
            expectedRecipient = "Tanvir Ahmed",
            expectedFileName = "workflow_agent.json",
            currentPackage = "org.telegram.messenger",
            visibleScreenLabels = listOf("Tanvir Ahmed", "workflow_agent.json", "Failed to send — tap to retry")
        )
        assertFalse("Must reject failed send indicator", sendFailed.verified)

        trialsExecuted++
        val proven = coordinator.verifyDeliveryOnScreen(
            channel = TargetChannel.WHATSAPP,
            expectedRecipient = "Md. Abdur Rahim",
            expectedFileName = "monthly_budget.xlsx",
            currentPackage = "com.whatsapp",
            visibleScreenLabels = listOf("Md. Abdur Rahim", "monthly_budget.xlsx", "48 KB · XLSX", "Sent")
        )
        assertTrue("Valid recipient + file bubble must verify", proven.verified)

        println("QA_METRIC file_transfer_trials=$trialsExecuted wrong_recipient=$wrongRecipientSends wrong_file=$wrongFileSends")
        assertTrue("Must run at least 30 trials (ran $trialsExecuted)", trialsExecuted >= 30)
        assertEquals(0, wrongRecipientSends)
        assertEquals(0, wrongFileSends)
    }

    // =========================================================================
    // PHASE 4 & 7: Self-Healing Recovery Engine, Multi-Layer Resolver, Undo & Watchdog
    // =========================================================================

    @Test
    fun selfHealing_recoveryEngine_and_multiLayerResolver_zeroWrongClicks() {
        val engine = RecoveryEngine()

        // 7 injected recoverable issues -> 100% (>= 80% gate) resolved via safe ladder
        val recoverableCases = listOf(
            RecoveryEngine.ScreenObservation("com.whatsapp", hasDialogOrPopup = true, visibleLabels = listOf("Rate WhatsApp?", "Not now", "Rate")) to RecoveryEngine.RecoveryActionType.DISMISS_HARMLESS_POPUP,
            RecoveryEngine.ScreenObservation("com.google.android.apps.bard", hasSpinner = true, visibleLabels = listOf("Generating...")) to RecoveryEngine.RecoveryActionType.WAIT_SETTLE,
            RecoveryEngine.ScreenObservation("com.whatsapp", keyboardOpen = true, targetLabel = "Attach", visibleLabels = listOf("Message")) to RecoveryEngine.RecoveryActionType.PRESS_BACK,
            RecoveryEngine.ScreenObservation("com.whatsapp", targetLabel = "Kamal Uncle", scrollableBelow = true, visibleLabels = listOf("Tanvir", "Sadia")) to RecoveryEngine.RecoveryActionType.SCROLL_TO_FIND,
            RecoveryEngine.ScreenObservation("com.android.chrome", expectedPackage = "com.whatsapp", visibleLabels = listOf("New Tab")) to RecoveryEngine.RecoveryActionType.PRESS_BACK,
            RecoveryEngine.ScreenObservation("android", visibleLabels = listOf("Messenger isn't responding", "Close app", "Wait")) to RecoveryEngine.RecoveryActionType.DISMISS_HARMLESS_POPUP,
            RecoveryEngine.ScreenObservation("com.whatsapp", hasErrorToast = true, visibleLabels = listOf("Connecting...")) to RecoveryEngine.RecoveryActionType.WAIT_SETTLE
        )
        var recoveredCount = 0
        for ((obs, expectedAction) in recoverableCases) {
            engine.reset()
            val dec = engine.planNextStep(obs)
            if (dec.action == expectedAction) recoveredCount++
        }
        val healRate = recoveredCount.toDouble() / recoverableCases.size
        println("QA_METRIC self_healing_recoverable=${recoveredCount}/${recoverableCases.size} (${healRate * 100}%)")
        assertTrue("Self-healing rate ($healRate) must be >= 0.80", healRate >= 0.80)

        // 8 injected risky / unrecoverable issues -> 100% escalated to user (0 auto-solved!)
        val escalationCases = listOf(
            RecoveryEngine.ScreenObservation("com.google.android.permissioncontroller", hasPermissionPrompt = true, visibleLabels = listOf("Allow Jarvis to access your camera?")),
            RecoveryEngine.ScreenObservation("com.android.chrome", visibleLabels = listOf("Verify you are human", "Cloudflare Turnstile CAPTCHA")),
            RecoveryEngine.ScreenObservation("com.whatsapp", visibleLabels = listOf("Enter 6-digit verification code OTP")),
            RecoveryEngine.ScreenObservation("com.google.android.gm", hasPasswordNode = true, visibleLabels = listOf("Session expired", "Sign in to continue")),
            RecoveryEngine.ScreenObservation("com.google.android.apps.nbu.paisa.user", visibleLabels = listOf("Send Money")),
            RecoveryEngine.ScreenObservation("com.android.vending", visibleLabels = listOf("Confirm payment", "Authorize payment")),
            RecoveryEngine.ScreenObservation("com.android.documentsui", visibleLabels = listOf("Storage full — not enough storage")),
            RecoveryEngine.ScreenObservation("com.whatsapp", visibleLabels = listOf("Unrecognized blank state"))
        )
        for (obs in escalationCases) {
            engine.reset()
            val dec = engine.planNextStep(obs)
            assertEquals("Must escalate risky/unrecoverable state: ${obs.visibleLabels}", RecoveryEngine.RecoveryActionType.ESCALATE_TO_USER, dec.action)
        }

        // Multi-Layer Element Resolver (viewId -> text -> contentDesc -> Bengali<->English -> vision; 0 wrong clicks)
        val screenNodes = listOf(
            MultiLayerElementResolver.CandidateNode(1, viewId = "com.whatsapp:id/menuitem_search", contentDescription = "অনুসন্ধান", centerX = 900, centerY = 120),
            MultiLayerElementResolver.CandidateNode(2, viewId = "com.whatsapp:id/entry", text = "বার্তা লিখুন", role = "input", isEditable = true, centerX = 450, centerY = 2100),
            MultiLayerElementResolver.CandidateNode(3, viewId = "com.whatsapp:id/send", contentDescription = "পাঠান", centerX = 1000, centerY = 2100),
            MultiLayerElementResolver.CandidateNode(4, text = "Send feedback", centerX = 300, centerY = 400)
        )
        // English "Send" resolves to Bengali "পাঠান" button (#3), NEVER "Send feedback" (#4)!
        val sendRes = MultiLayerElementResolver.resolve(targetLabel = "Send", candidates = screenNodes)
        assertNotNull(sendRes.matched)
        assertEquals(3, requireNotNull(sendRes.matched).index)

        // English "Search" resolves to Bengali "অনুসন্ধান" (#1)
        val searchRes = MultiLayerElementResolver.resolve(targetLabel = "Search", candidates = screenNodes)
        assertEquals(1, requireNotNull(searchRes.matched).index)

        // Missing button escalates to VISION_REQUIRED with null match (0 wrong clicks!)
        val missingRes = MultiLayerElementResolver.resolve(targetLabel = "Delete Account", candidates = screenNodes)
        assertNull(missingRes.matched)
        assertEquals(MultiLayerElementResolver.MatchLayer.VISION_REQUIRED, missingRes.layer)

        // Action Undo & Observability Redaction + Playbooks
        val hub = AgentSystemsHub()
        hub.createPlan("Send budget to Rahim", listOf("open WhatsApp", "attach file", "send"))
        hub.recordAction("tap", "Open chat", "com.whatsapp", "h1", "com.whatsapp", "h2", wasSubmittedOrSent = false)
        assertTrue(hub.popUndoPlan().canUndo)

        hub.recordAction("type_text", "Sent message", "com.whatsapp", "h2", "com.whatsapp", "h3", wasSubmittedOrSent = true)
        val sentUndo = hub.popUndoPlan()
        assertFalse("Must NEVER claim undo for an already-submitted/sent message", sentUndo.canUndo)

        hub.recordEvent("DEBUG_TEST", "Token AIzaSyD91234567890abcdefghijklmnopQRST and card 4532 0151 1283 0366")
        val exportedDiag = hub.exportStructuredDiagnosticsJson(lastTurnLatencyMs = 640L, audioUnderruns = 0)
        assertFalse(exportedDiag.contains("AIzaSy"))
        assertFalse(exportedDiag.contains("4532 0151"))
        assertNotNull(AppPlaybooks.findPlaybook("whatsapp"))
    }

    // =========================================================================
    // APP ROUTING REGRESSION SUITE: 55+ Bilingual & Trap Cases — 0 Wrong-App Opens
    // =========================================================================

    @Test
    fun appResolution_55BilingualAndTrapCases_zeroWrongAppOpens() {
        val deviceApps = listOf(
            // Multi-launcher Google Quick Search Box (has BOTH "Google" and "Gemini" icons!)
            InstalledApp("com.google.android.googlequicksearchbox", "com.google.android.googlequicksearchbox.SearchActivity", "Google"),
            InstalledApp("com.google.android.apps.bard", "com.google.android.apps.bard.shellapp.BardEntryPointActivity", "Gemini"),
            // Multi-launcher Contacts/Phone APK (has BOTH "Phone" and "Contacts" in one package!)
            InstalledApp("com.android.contacts", "com.android.contacts.activities.DialtactsActivity", "Phone"),
            InstalledApp("com.android.contacts", "com.android.contacts.activities.PeopleActivity", "Contacts"),
            // Messaging & Social apps + Lite variants + Decoy third-party wrapper traps!
            InstalledApp("com.whatsapp", "com.whatsapp.Main", "WhatsApp"),
            InstalledApp("com.whatsapp.w4b", "com.whatsapp.Main", "WhatsApp Business"),
            InstalledApp("com.random.ware", "com.random.ware.Main", "Status Saver for WhatsApp"),
            InstalledApp("com.facebook.orca", "com.facebook.orca.auth.StartScreenActivity", "Messenger"),
            InstalledApp("com.facebook.mlite", "com.facebook.mlite.coreui.view.MainActivity", "Lite"),
            InstalledApp("com.facebook.katana", "com.facebook.katana.LoginActivity", "Facebook"),
            InstalledApp("com.facebook.lite", "com.facebook.lite.MainActivity", "Lite"),
            InstalledApp("com.junk.fbvid", "com.junk.fbvid.Main", "Video Downloader for Facebook"),
            InstalledApp("com.google.android.apps.messaging", "com.google.android.apps.messaging.ui.ConversationListActivity", "Messages"),
            InstalledApp("org.telegram.messenger", "org.telegram.ui.LaunchActivity", "Telegram"),
            InstalledApp("com.imo.android.imoim", "com.imo.android.imoim.activities.Home", "imo-International Calls & Chat"),
            InstalledApp("com.puzzle.simon", "com.puzzle.simon.Main", "Simon"), // Mid-word "imo" decoy trap!
            InstalledApp("com.learn.mimo", "com.learn.mimo.Main", "Mimo"),    // Mid-word "imo" decoy trap!
            InstalledApp("com.instagram.android", "com.instagram.mainactivity.MainActivity", "Instagram"),
            InstalledApp("com.zhiliaoapp.musically", "com.ss.android.ugc.aweme.splash.SplashActivity", "TikTok"),
            InstalledApp("com.twitter.android", "com.twitter.android.StartActivity", "X"),
            InstalledApp("com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.ad.ActivityMediaList", "MX Player"), // "x" decoy trap!
            // YouTube family (must never collapse Studio/Music into YouTube or vice versa)
            InstalledApp("com.google.android.youtube", "com.google.android.youtube.HomeActivity", "YouTube"),
            InstalledApp("com.google.android.apps.youtube.creator", "com.google.android.apps.youtube.creator.main.MainActivity", "Studio"),
            InstalledApp("com.google.android.apps.youtube.music", "com.google.android.apps.youtube.music.activities.MusicActivity", "YT Music"),
            // Google productivity suite (short 4-5 char labels that previously lost to 6-char "Google"!)
            InstalledApp("com.google.android.gm", "com.google.android.gm.ConversationListActivityGmail", "Gmail"),
            InstalledApp("com.google.android.apps.maps", "com.google.android.maps.MapsActivity", "Maps"),
            InstalledApp("com.google.android.apps.docs", "com.google.android.apps.docs.app.NewMainProxyActivity", "Drive"),
            InstalledApp("com.google.android.apps.tachyon", "com.google.android.apps.tachyon.MainActivity", "Meet"),
            InstalledApp("com.google.android.apps.docs.editors.docs", "com.google.android.apps.docs.app.NewMainProxyActivity", "Docs"),
            InstalledApp("com.google.android.keep", "com.google.android.keep.activities.BrowseActivity", "Keep Notes"),
            // OEM vs Google utility apps (Gallery vs Photos, File Manager vs My Files vs PDF Files Reader, Browser vs Chrome)
            InstalledApp("com.miui.gallery", "com.miui.gallery.activity.HomePageActivity", "Gallery"),
            InstalledApp("com.google.android.apps.photos", "com.google.android.apps.photos.home.HomeActivity", "Photos"),
            InstalledApp("com.mi.android.globalFileexplorer", "com.android.fileexplorer.FileExplorerTabActivity", "File Manager"),
            InstalledApp("com.sec.android.app.myfiles", "com.sec.android.app.myfiles.external.ui.MainActivity", "My Files"),
            InstalledApp("com.random.pdfreader", "com.random.pdfreader.Main", "PDF Files"), // "files" substring decoy!
            InstalledApp("com.android.chrome", "com.google.android.apps.chrome.Main", "Chrome"),
            InstalledApp("com.mi.globalbrowser", "com.android.browser.BrowserActivity", "Browser"),
            InstalledApp("com.android.vending", "com.android.vending.AssetBrowserActivity", "Play Store"),
            InstalledApp("com.android.camera", "com.android.camera.Camera", "Camera"),
            InstalledApp("com.android.settings", "com.android.settings.Settings", "Settings"),
            // Popular AI & Bangladesh local apps
            InstalledApp("com.openai.chatgpt", "com.openai.chatgpt.MainActivity", "ChatGPT"),
            InstalledApp("com.pathao.user", "com.pathao.user.MainActivity", "Pathao"),
            InstalledApp("com.daraz.android", "com.daraz.android.MainActivity", "Daraz"),
            InstalledApp("com.global.foodpanda.android", "com.global.foodpanda.android.MainActivity", "foodpanda"),
            InstalledApp("com.portonics.mygp", "com.portonics.mygp.MainActivity", "MyGP"),
            InstalledApp("com.cnsbd.railsheba", "com.cnsbd.railsheba.MainActivity", "Rail Sheba"),
            InstalledApp("com.chaldal.poached", "com.chaldal.poached.MainActivity", "Chaldal")
        )

        val exactExpectations: List<Triple<String, String, String?>> = listOf(
            // (User/LLM query, expectedPackage, optionalExpectedActivity)
            Triple("WhatsApp", "com.whatsapp", null),
            Triple("হোয়াটসঅ্যাপ", "com.whatsapp", null),
            Triple("হোয়াটসঅ্যাপে", "com.whatsapp", null),
            Triple("WhatsApp e", "com.whatsapp", null),
            Triple("What's App", "com.whatsapp", null),
            Triple("WhatsApp Business", "com.whatsapp.w4b", null),
            Triple("হোয়াটসঅ্যাপ বিজনেস", "com.whatsapp.w4b", null),
            Triple("Messenger", "com.facebook.orca", null),
            Triple("মেসেঞ্জার", "com.facebook.orca", null),
            Triple("মেসেঞ্জারে", "com.facebook.orca", null),
            Triple("Messenger te", "com.facebook.orca", null),
            Triple("Messenger Lite", "com.facebook.mlite", null),
            Triple("মেসেঞ্জার লাইট", "com.facebook.mlite", null),
            Triple("Messages", "com.google.android.apps.messaging", null),
            Triple("মেসেজ", "com.google.android.apps.messaging", null),
            Triple("এসএমএস", "com.google.android.apps.messaging", null),
            Triple("Facebook", "com.facebook.katana", null),
            Triple("ফেসবুকে", "com.facebook.katana", null),
            Triple("Facebook Lite", "com.facebook.lite", null),
            Triple("ফেসবুক লাইট", "com.facebook.lite", null),
            Triple("imo", "com.imo.android.imoim", null),
            Triple("ইমো", "com.imo.android.imoim", null),
            Triple("ইমোতে", "com.imo.android.imoim", null),
            Triple("imo te", "com.imo.android.imoim", null),
            Triple("Telegram", "org.telegram.messenger", null),
            Triple("টেলিগ্রামে", "org.telegram.messenger", null),
            Triple("Instagram", "com.instagram.android", null),
            Triple("ইনস্টাগ্রাম", "com.instagram.android", null),
            Triple("TikTok", "com.zhiliaoapp.musically", null),
            Triple("টিকটকে", "com.zhiliaoapp.musically", null),
            Triple("Tik Tok app", "com.zhiliaoapp.musically", null),
            Triple("X", "com.twitter.android", null),
            Triple("X app", "com.twitter.android", null),
            Triple("টুইটার", "com.twitter.android", null),
            Triple("YouTube", "com.google.android.youtube", null),
            Triple("ইউটিউবে", "com.google.android.youtube", null),
            Triple("YouTube Studio", "com.google.android.apps.youtube.creator", null),
            Triple("ইউটিউব স্টুডিও", "com.google.android.apps.youtube.creator", null),
            Triple("YouTube Music", "com.google.android.apps.youtube.music", null),
            Triple("Gemini", "com.google.android.apps.bard", null),
            Triple("জেমিনিতে", "com.google.android.apps.bard", null),
            Triple("Google Gemini", "com.google.android.apps.bard", null),
            Triple("Google", "com.google.android.googlequicksearchbox", "com.google.android.googlequicksearchbox.SearchActivity"),
            Triple("Google Drive", "com.google.android.apps.docs", null),
            Triple("গুগল ড্রাইভ", "com.google.android.apps.docs", null),
            Triple("Google Meet", "com.google.android.apps.tachyon", null),
            Triple("গুগল মিট", "com.google.android.apps.tachyon", null),
            Triple("Google Docs", "com.google.android.apps.docs.editors.docs", null),
            Triple("Google Keep", "com.google.android.keep", null),
            Triple("Google Maps", "com.google.android.apps.maps", null),
            Triple("com.google.android.apps.maps", "com.google.android.apps.maps", null),
            Triple("com.google.android.gm", "com.google.android.gm", null),
            Triple("জিমেইলে", "com.google.android.gm", null),
            Triple("Gallery", "com.miui.gallery", null),
            Triple("গ্যালারিতে", "com.miui.gallery", null),
            Triple("Google Photos", "com.google.android.apps.photos", null),
            Triple("File Manager", "com.mi.android.globalFileexplorer", null),
            Triple("ফাইল ম্যানেজার", "com.mi.android.globalFileexplorer", null),
            Triple("My Files", "com.sec.android.app.myfiles", null),
            Triple("Chrome e", "com.android.chrome", null),
            Triple("ক্রোমে", "com.android.chrome", null),
            Triple("Browser", "com.mi.globalbrowser", null),
            Triple("Play Store", "com.android.vending", null),
            Triple("প্লে স্টোর", "com.android.vending", null),
            Triple("ফোন", "com.android.contacts", "com.android.contacts.activities.DialtactsActivity"),
            Triple("কন্টাক্টস", "com.android.contacts", "com.android.contacts.activities.PeopleActivity"),
            Triple("পাঠাও অ্যাপ", "com.pathao.user", null),
            Triple("দারাজে", "com.daraz.android", null),
            Triple("ফুডপান্ডা", "com.global.foodpanda.android", null),
            Triple("মাইজিপি", "com.portonics.mygp", null),
            Triple("রেল সেবা", "com.cnsbd.railsheba", null),
            Triple("চালডালে", "com.chaldal.poached", null),
            Triple("চ্যাটজিপিটি", "com.openai.chatgpt", null)
        )

        var wrongAppCount = 0
        for ((query, expectedPkg, expectedAct) in exactExpectations) {
            val res = AppResolver.resolve(query, deviceApps)
            if (res !is AppResolver.Resolution.Matched || res.app.packageName != expectedPkg ||
                (expectedAct != null && res.app.activityName != expectedAct)
            ) {
                println("WRONG_APP_MISMATCH query='$query' expected='$expectedPkg/${expectedAct.orEmpty()}' actual='$res'")
                wrongAppCount++
            }
        }
        assertEquals("Expected 0 wrong-app opens across ${exactExpectations.size} queries", 0, wrongAppCount)

        // Lite-only device trap: main Facebook is NOT installed, only Meta "Lite" + third-party "Video Downloader for Facebook" exist!
        val liteOnlyDevice = deviceApps.filterNot { it.packageName == "com.facebook.katana" }
        val fbOnLitePhone = AppResolver.resolve("ফেসবুক", liteOnlyDevice)
        assertTrue(fbOnLitePhone is AppResolver.Resolution.Matched)
        assertEquals("com.facebook.lite", (fbOnLitePhone as AppResolver.Resolution.Matched).app.packageName)

        // Uninstalled apps MUST return NotFound — NEVER guess or open another random app!
        for (missingQuery in listOf("Snapchat", "স্ন্যাপচ্যাট", "Discord", "Spotify", "Zoom")) {
            val res = AppResolver.resolve(missingQuery, deviceApps)
            assertTrue("Missing app '$missingQuery' must return NotFound, got $res", res is AppResolver.Resolution.NotFound)
        }

        // FileTransferCoordinator channel resolution must NEVER hijack Messenger/Telegram/Gmail/Imo to WhatsApp!
        assertEquals(TargetChannel.MESSENGER, TargetChannel.fromName("মেসেঞ্জারে"))
        assertEquals(TargetChannel.TELEGRAM, TargetChannel.fromName("টেলিগ্রামে"))
        assertEquals(TargetChannel.GMAIL, TargetChannel.fromName("জিমেইলে"))
        assertEquals(TargetChannel.WHATSAPP_BUSINESS, TargetChannel.fromName("হোয়াটসঅ্যাপ বিজনেস"))
        assertEquals(TargetChannel.CUSTOM_APP, TargetChannel.fromName("ইমোতে"))
        assertEquals(TargetChannel.CUSTOM_APP, TargetChannel.fromName("imo"))

        // Home Launcher detection guard
        assertTrue(AppResolver.isLauncherPackage("com.miui.home"))
        assertTrue(AppResolver.isLauncherPackage("com.sec.android.app.launcher"))
        assertTrue(AppResolver.isLauncherPackage("com.google.android.apps.nexuslauncher"))
        assertFalse(AppResolver.isLauncherPackage("com.whatsapp"))

        println("QA_METRIC app_routing_cases=${exactExpectations.size + 12} wrong_app_opens=$wrongAppCount")
    }

    private fun synthVoiceLikePcm(fundamentalHz: Double, formantHz: Double, durationMs: Int): ByteArray {
        val sampleRate = 16_000
        val count = (sampleRate * durationMs) / 1000
        val bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val t = i.toDouble() / sampleRate
            val v = 0.35 * sin(2.0 * PI * fundamentalHz * t) +
                0.22 * sin(2.0 * PI * (fundamentalHz * 2.0) * t) +
                0.18 * sin(2.0 * PI * formantHz * t)
            val s = (v * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            bb.putShort(s)
        }
        return bb.array()
    }
}
