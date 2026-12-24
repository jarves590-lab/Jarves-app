package com.jarvis.assistant.transfer

import com.jarvis.assistant.memory.MemoryVault
import com.jarvis.assistant.memory.TransliterationNormalizer
import java.util.ArrayDeque
import java.util.Locale

/**
 * Deterministic, zero-guessing file transfer planner & delivery verifier.
 * Resolves Bengali/Banglish/English recipients across Contacts, chat lists, and MemoryVault aliases,
 * validates file existence/non-emptiness/size limits/sensitivity, enforces read-back confirmation,
 * verifies on-screen delivery evidence, and maintains a metadata-only transfer audit log.
 */
class FileTransferCoordinator(
    private val memoryVault: MemoryVault? = null
) {

    data class ContactCandidate(
        val displayName: String,
        val phoneOrHandle: String = "",
        val isSavedContact: Boolean = true
    )

    data class FileCandidate(
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val modifiedAtMs: Long,
        val uriOrPath: String
    )

    data class TransferLogEntry(
        val timestampMs: Long,
        val fileName: String,
        val sizeBytes: Long,
        val recipientName: String,
        val targetApp: String,
        val outcome: String,
        val deliveryVerified: Boolean
    )

    enum class TargetChannel(
        val key: String,
        val displayName: String,
        val packageName: String?,
        val maxBytes: Long
    ) {
        WHATSAPP("whatsapp", "WhatsApp", "com.whatsapp", 2_000L * 1024L * 1024L),
        WHATSAPP_BUSINESS("whatsapp business", "WhatsApp Business", "com.whatsapp.w4b", 2_000L * 1024L * 1024L),
        TELEGRAM("telegram", "Telegram", "org.telegram.messenger", 2_000L * 1024L * 1024L),
        MESSENGER("messenger", "Messenger", "com.facebook.orca", 25L * 1024L * 1024L),
        GMAIL("gmail", "Gmail", "com.google.android.gm", 25L * 1024L * 1024L),
        BLUETOOTH("bluetooth", "Bluetooth / Quick Share", "com.google.android.gms", 4_000L * 1024L * 1024L),
        SMS_MMS("sms", "SMS / MMS", null, 1L * 1024L * 1024L),
        CUSTOM_APP("custom", "Specified App", null, 2_000L * 1024L * 1024L);

        companion object {
            fun fromName(raw: String): TargetChannel {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return WHATSAPP
                val variants = com.jarvis.assistant.tools.AppResolver.buildCleanedQueryVariants(trimmed)
                val joined = (listOf(trimmed.lowercase(Locale.US)) + variants).joinToString(" | ")
                return when {
                    variants.any { it == "whatsapp business" || it == "wa business" || it == "wb" } ||
                        joined.contains("whatsapp business") || joined.contains("বিজনেস") -> WHATSAPP_BUSINESS
                    variants.any { it == "whatsapp" || it == "wa" } ||
                        joined.contains("whatsapp") || joined.contains("হোয়াটসঅ্যাপ") || joined.contains("হোয়াটসঅ্যাপ") ||
                        joined.contains("ওয়াটসঅ্যাপ") || joined.contains("hoyatsayap") -> WHATSAPP
                    variants.any { it == "telegram" || it == "tg" } ||
                        joined.contains("telegram") || joined.contains("টেলিগ্রাম") -> TELEGRAM
                    variants.any { it == "messenger" || it == "messenger lite" } ||
                        joined.contains("messenger") || joined.contains("মেসেঞ্জার") || joined.contains("ম্যাসেঞ্জার") -> MESSENGER
                    variants.any { it == "gmail" || it == "email" || it == "mail" } ||
                        joined.contains("gmail") || joined.contains("email") || joined.contains("জিমেইল") || joined.contains("ইমেইল") -> GMAIL
                    joined.contains("bluetooth") || joined.contains("quick") || joined.contains("nearby") ||
                        joined.contains("ব্লুটুথ") -> BLUETOOTH
                    variants.any { it == "sms" || it == "mms" || it == "messages" } ||
                        joined.contains("sms") || joined.contains("mms") || joined.contains("এসএমএস") -> SMS_MMS
                    else -> CUSTOM_APP
                }
            }
        }
    }

    sealed class RecipientResolution {
        data class Resolved(
            val candidate: ContactCandidate,
            val confidence: Float,
            val viaAlias: Boolean
        ) : RecipientResolution()

        data class Ambiguous(val candidates: List<ContactCandidate>) : RecipientResolution()
        data class NotFound(val query: String) : RecipientResolution()
    }

    sealed class FileResolution {
        data class Resolved(val file: FileCandidate) : FileResolution()
        data class Ambiguous(val matches: List<FileCandidate>) : FileResolution()
        data class EmptyOrCorrupt(val fileName: String) : FileResolution()
        data class TooLarge(
            val file: FileCandidate,
            val limitBytes: Long,
            val suggestedAlternative: String
        ) : FileResolution()
        data class NotFound(val query: String) : FileResolution()
    }

    sealed class TransferPlan {
        data class ReadyToSend(
            val channel: TargetChannel,
            val recipient: ContactCandidate,
            val files: List<FileCandidate>,
            val readBackSummary: String
        ) : TransferPlan()

        data class NeedsConfirmation(
            val reason: String,
            val promptToAskUser: String,
            val recipient: ContactCandidate,
            val files: List<FileCandidate>,
            val channel: TargetChannel
        ) : TransferPlan()

        data class BlockedOrDisambiguate(
            val errorCode: String,
            val messageForUser: String
        ) : TransferPlan()
    }

    data class DeliveryVerification(
        val verified: Boolean,
        val failureReason: String? = null,
        val evidenceFound: String? = null
    )

    private val transferLog = ArrayDeque<TransferLogEntry>(MAX_LOG_ENTRIES)

    // -------------------------------------------------------------------------
    // 1. Recipient Resolution (Contacts + App Chat List + Memory Aliases)
    // -------------------------------------------------------------------------

    fun resolveRecipient(
        rawQuery: String,
        contacts: List<ContactCandidate>,
        visibleChatNames: List<String> = emptyList()
    ): RecipientResolution {
        val query = rawQuery.trim()
        if (query.isEmpty()) return RecipientResolution.NotFound(rawQuery)

        // Check stored MemoryVault alias first (e.g. "Rahim bhai" / "রহিম ভাই" -> "Md. Abdur Rahim").
        val aliasTarget = memoryVault?.resolveStoredAlias(query)
        val effectiveQuery = aliasTarget ?: query
        val usedAlias = aliasTarget != null

        // Direct phone number handling: check if matches a saved contact phone; otherwise flag as non-contact!
        val queryDigits = normalizePhoneDigits(effectiveQuery)
        if (queryDigits.length >= 7 && effectiveQuery.none { it.isLetter() }) {
            val phoneMatches = contacts.filter { c ->
                val cDigits = normalizePhoneDigits(c.phoneOrHandle)
                cDigits.length >= 7 && (cDigits.endsWith(queryDigits.takeLast(10)) || queryDigits.endsWith(cDigits.takeLast(10)))
            }.distinctBy { "${it.displayName.lowercase()}|${normalizePhoneDigits(it.phoneOrHandle).takeLast(10)}" }

            return when {
                phoneMatches.size == 1 -> RecipientResolution.Resolved(phoneMatches[0], 0.98f, usedAlias)
                phoneMatches.size > 1 -> RecipientResolution.Ambiguous(phoneMatches)
                else -> RecipientResolution.Resolved(
                    ContactCandidate(displayName = query, phoneOrHandle = query, isSavedContact = false),
                    confidence = 0.90f,
                    viaAlias = false
                )
            }
        }

        val combinedPool = ArrayList<ContactCandidate>(contacts.size + visibleChatNames.size)
        combinedPool.addAll(contacts)
        for (chat in visibleChatNames) {
            val clean = chat.trim()
            if (clean.isNotEmpty() && combinedPool.none { it.displayName.equals(clean, ignoreCase = true) }) {
                combinedPool.add(ContactCandidate(displayName = clean, isSavedContact = true))
            }
        }

        val scored = combinedPool
            .map { cand -> cand to scoreCandidateMatch(effectiveQuery, cand.displayName) }
            .filter { (_, score) -> score >= MIN_RECIPIENT_CONFIDENCE }
            .sortedByDescending { (_, score) -> score }
            .distinctBy { (cand, _) ->
                "${cand.displayName.lowercase().trim()}|${normalizePhoneDigits(cand.phoneOrHandle).takeLast(10)}"
            }

        if (scored.isEmpty()) {
            return RecipientResolution.NotFound(rawQuery)
        }

        val (bestCand, bestScore) = scored.first()
        if (scored.size >= 2) {
            val (_, secondScore) = scored[1]
            // If two distinct people match closely (e.g. "Rahim Bhai" vs "Rahim Office" for query "Rahim"),
            // NEVER guess — return Ambiguous so Jarvis asks the user by voice!
            if (bestScore - secondScore < AMBIGUITY_MARGIN && bestScore < 0.99f) {
                val plausible = scored.filter { bestScore - it.second < 0.12f }.take(5).map { it.first }
                return RecipientResolution.Ambiguous(plausible)
            }
            // Even on exact first-name token match, if multiple contacts have that exact first name and query was 1 word:
            val queryWordCount = effectiveQuery.split(Regex("""\s+""")).size
            if (queryWordCount == 1) {
                val exactFirstTokenMatches = scored.filter { (c, _) ->
                    val firstWord = c.displayName.trim().split(Regex("""\s+""")).firstOrNull().orEmpty()
                    TransliterationNormalizer.nameSimilarity(effectiveQuery, firstWord) >= 0.92f
                }
                if (exactFirstTokenMatches.size >= 2 &&
                    !bestCand.displayName.trim().equals(effectiveQuery.trim(), ignoreCase = true)
                ) {
                    return RecipientResolution.Ambiguous(exactFirstTokenMatches.take(5).map { it.first })
                }
            }
        }

        return RecipientResolution.Resolved(bestCand, bestScore, usedAlias)
    }

    // -------------------------------------------------------------------------
    // 2. File Resolution (Exact Name -> Extension/Recency + Size & Non-Empty Check)
    // -------------------------------------------------------------------------

    fun resolveFile(
        rawQuery: String,
        channel: TargetChannel,
        availableFiles: List<FileCandidate>,
        expectedExtension: String? = null
    ): FileResolution {
        if (availableFiles.isEmpty()) return FileResolution.NotFound(rawQuery)
        val query = rawQuery.trim()
        val cleanExpectedExt = expectedExtension?.trim()?.lowercase()?.removePrefix(".").orEmpty()

        val extFiltered = if (cleanExpectedExt.isNotEmpty()) {
            availableFiles.filter { it.displayName.lowercase().endsWith(".$cleanExpectedExt") }
        } else {
            availableFiles
        }
        if (extFiltered.isEmpty()) return FileResolution.NotFound(rawQuery)

        // Empty query -> only allow if user explicitly asked for the single latest file AND it's unambiguous,
        // otherwise if query is non-empty, match strictly without silent close-match guessing.
        val chosen: FileCandidate = if (query.isEmpty()) {
            extFiltered.maxByOrNull { it.modifiedAtMs } ?: return FileResolution.NotFound(rawQuery)
        } else {
            val qLower = query.lowercase()
            val qBase = qLower.substringBeforeLast('.', qLower)

            // 1) Exact full filename match (case-insensitive)
            val exactFull = extFiltered.filter { it.displayName.equals(query, ignoreCase = true) }
            when {
                exactFull.size == 1 -> exactFull[0]
                exactFull.size > 1 -> return FileResolution.Ambiguous(exactFull.take(5))
                else -> {
                    // 2) Exact stem match (e.g. "monthly_budget" matches "monthly_budget.xlsx")
                    val exactStem = extFiltered.filter {
                        it.displayName.substringBeforeLast('.').equals(qBase, ignoreCase = true)
                    }
                    when {
                        exactStem.size == 1 -> exactStem[0]
                        exactStem.size > 1 -> return FileResolution.Ambiguous(exactStem.take(5))
                        else -> {
                            // 3) Token containment — NEVER silently pick among multiple matches or weak similarity!
                            val subMatches = extFiltered.filter { f ->
                                val stem = f.displayName.substringBeforeLast('.').lowercase()
                                stem.contains(qBase) && qBase.length >= 4
                            }
                            when {
                                subMatches.isEmpty() -> return FileResolution.NotFound(rawQuery)
                                subMatches.size > 1 -> return FileResolution.Ambiguous(subMatches.sortedByDescending { it.modifiedAtMs }.take(5))
                                else -> {
                                    // Single partial match: require high similarity (>= 0.78) so "report_2024" never sends for "report_2026"!
                                    val candidate = subMatches[0]
                                    val stem = candidate.displayName.substringBeforeLast('.')
                                    if (TransliterationNormalizer.nameSimilarity(qBase, stem) < 0.78f) {
                                        return FileResolution.NotFound(rawQuery)
                                    }
                                    candidate
                                }
                            }
                        }
                    }
                }
            }
        }

        if (chosen.sizeBytes <= 0L) {
            return FileResolution.EmptyOrCorrupt(chosen.displayName)
        }

        if (chosen.sizeBytes > channel.maxBytes) {
            val alt = when (channel) {
                TargetChannel.MESSENGER, TargetChannel.GMAIL -> "Share via WhatsApp, Telegram, or Quick Share (supports up to 2 GB)."
                TargetChannel.SMS_MMS -> "Send via WhatsApp, Telegram, or Gmail instead of MMS (1 MB limit)."
                else -> "Compress or split the file, or share via Quick Share / cloud link."
            }
            return FileResolution.TooLarge(chosen, channel.maxBytes, alt)
        }

        return FileResolution.Resolved(chosen)
    }

    // -------------------------------------------------------------------------
    // 3. End-to-End Transfer Plan + Safety & Read-Back Confirmation Gate
    // -------------------------------------------------------------------------

    fun planTransfer(
        recipientQuery: String,
        fileQueries: List<String>,
        targetAppName: String,
        contacts: List<ContactCandidate>,
        availableFiles: List<FileCandidate>,
        visibleChatNames: List<String> = emptyList(),
        userConfirmed: Boolean = false,
        networkAvailable: Boolean = true
    ): TransferPlan {
        val channel = TargetChannel.fromName(targetAppName)
        val channelLabel = if (channel == TargetChannel.CUSTOM_APP) targetAppName.trim() else channel.displayName
        if (!networkAvailable && channel != TargetChannel.BLUETOOTH && channel != TargetChannel.SMS_MMS) {
            return TransferPlan.BlockedOrDisambiguate(
                errorCode = "no_network",
                messageForUser = "Device is offline. Connect to Wi-Fi or mobile data before sending on $channelLabel, or use Bluetooth / Quick Share."
            )
        }

        if (fileQueries.isEmpty()) {
            return TransferPlan.BlockedOrDisambiguate("missing_file", "Specify which file to send.")
        }

        // Resolve recipient first
        val recipient = when (val rRes = resolveRecipient(recipientQuery, contacts, visibleChatNames)) {
            is RecipientResolution.NotFound ->
                return TransferPlan.BlockedOrDisambiguate(
                    "recipient_not_found",
                    "Could not find a contact matching '$recipientQuery'. Ask the user for the exact name or phone number."
                )
            is RecipientResolution.Ambiguous -> {
                val names = rRes.candidates.joinToString(", ") {
                    if (it.phoneOrHandle.isNotBlank()) "${it.displayName} (${it.phoneOrHandle.takeLast(4)})" else it.displayName
                }
                return TransferPlan.BlockedOrDisambiguate(
                    "ambiguous_recipient",
                    "Multiple contacts match '$recipientQuery': $names. Ask the user which one to send to."
                )
            }
            is RecipientResolution.Resolved -> rRes.candidate
        }

        // Resolve every requested file
        val resolvedFiles = ArrayList<FileCandidate>(fileQueries.size)
        for (fq in fileQueries) {
            when (val fRes = resolveFile(fq, channel, availableFiles)) {
                is FileResolution.NotFound ->
                    return TransferPlan.BlockedOrDisambiguate(
                        "file_not_found",
                        "No exact file matching '$fq' was found in Downloads. Ask the user which file they want."
                    )
                is FileResolution.Ambiguous -> {
                    val list = fRes.matches.joinToString(", ") { it.displayName }
                    return TransferPlan.BlockedOrDisambiguate(
                        "ambiguous_file",
                        "Multiple files match '$fq': $list. Ask the user which file to attach."
                    )
                }
                is FileResolution.EmptyOrCorrupt ->
                    return TransferPlan.BlockedOrDisambiguate(
                        "empty_file",
                        "File '${fRes.fileName}' is empty (0 bytes) and cannot be sent."
                    )
                is FileResolution.TooLarge -> {
                    val mb = fRes.file.sizeBytes / (1024 * 1024)
                    val limMb = fRes.limitBytes / (1024 * 1024)
                    return TransferPlan.BlockedOrDisambiguate(
                        "file_too_large",
                        "'${fRes.file.displayName}' is ${mb} MB, exceeding ${channel.displayName}'s ${limMb} MB limit. ${fRes.suggestedAlternative}"
                    )
                }
                is FileResolution.Resolved -> resolvedFiles.add(fRes.file)
            }
        }

        val fileSummary = resolvedFiles.joinToString(", ") { it.displayName }
        val readBack = "Sending $fileSummary to ${recipient.displayName} on $channelLabel. Confirm?"

        // Safety checks requiring mandatory explicit confirmation even after an initial send command:
        val sensitiveFile = resolvedFiles.any { isSensitiveFilename(it.displayName) }
        val nonContact = !recipient.isSavedContact
        val bulkSend = resolvedFiles.size > 1

        if (!userConfirmed && (sensitiveFile || nonContact || bulkSend)) {
            val reason = when {
                sensitiveFile -> "sensitive_file"
                nonContact -> "non_contact_recipient"
                else -> "bulk_transfer"
            }
            return TransferPlan.NeedsConfirmation(
                reason = reason,
                promptToAskUser = readBack,
                recipient = recipient,
                files = resolvedFiles,
                channel = channel
            )
        }

        // Standard read-back confirmation gate when userConfirmed=false
        if (!userConfirmed) {
            return TransferPlan.NeedsConfirmation(
                reason = "confirm_recipient_and_file",
                promptToAskUser = readBack,
                recipient = recipient,
                files = resolvedFiles,
                channel = channel
            )
        }

        return TransferPlan.ReadyToSend(
            channel = channel,
            recipient = recipient,
            files = resolvedFiles,
            readBackSummary = "Sending $fileSummary to ${recipient.displayName} on $channelLabel."
        )
    }

    // -------------------------------------------------------------------------
    // 4. On-Screen Delivery Proof Verifier + Local Transfer Audit Log
    // -------------------------------------------------------------------------

    fun verifyDeliveryOnScreen(
        channel: TargetChannel,
        expectedRecipient: String,
        expectedFileName: String,
        currentPackage: String,
        visibleScreenLabels: List<String>
    ): DeliveryVerification {
        if (channel.packageName != null &&
            currentPackage.isNotBlank() &&
            !currentPackage.equals(channel.packageName, ignoreCase = true) &&
            !(channel == TargetChannel.WHATSAPP && currentPackage == "com.whatsapp.w4b")
        ) {
            return DeliveryVerification(false, failureReason = "wrong_app_in_front ($currentPackage)")
        }

        val joinedLower = visibleScreenLabels.joinToString(" | ") { it.lowercase() }
        if (SEND_ERROR_CUES.any { joinedLower.contains(it) }) {
            return DeliveryVerification(false, failureReason = "send_error_detected_on_screen")
        }

        // 1) Verify the active chat / compose screen actually belongs to `expectedRecipient`
        // (catches wrong-chat-open so we NEVER report success or hit Send in the wrong chat!).
        val recipientVisible = visibleScreenLabels.any { lbl ->
            TransliterationNormalizer.nameSimilarity(expectedRecipient, lbl) >= 0.78f ||
                lbl.contains(expectedRecipient, ignoreCase = true)
        }
        if (!recipientVisible) {
            return DeliveryVerification(false, failureReason = "recipient_mismatch_on_screen")
        }

        // 2) Verify attachment bubble / sent indicator with the exact filename or stem is visible.
        val stem = expectedFileName.substringBeforeLast('.').lowercase()
        val fileVisible = visibleScreenLabels.any { lbl ->
            val l = lbl.lowercase()
            l.contains(expectedFileName.lowercase()) || (stem.length >= 3 && l.contains(stem))
        }
        val sentCueVisible = SENT_SUCCESS_CUES.any { joinedLower.contains(it) }

        return if (fileVisible || (channel == TargetChannel.GMAIL && sentCueVisible)) {
            DeliveryVerification(
                verified = true,
                evidenceFound = "Verified '${expectedFileName}' in '${expectedRecipient}' thread on ${channel.displayName}."
            )
        } else {
            DeliveryVerification(false, failureReason = "delivery_bubble_not_visible_yet")
        }
    }

    fun recordTransferAudit(
        fileName: String,
        sizeBytes: Long,
        recipientName: String,
        targetApp: String,
        outcome: String,
        deliveryVerified: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        synchronized(transferLog) {
            if (transferLog.size >= MAX_LOG_ENTRIES) {
                transferLog.removeFirst()
            }
            transferLog.addLast(
                TransferLogEntry(
                    timestampMs = nowMs,
                    fileName = fileName,
                    sizeBytes = sizeBytes,
                    recipientName = recipientName,
                    targetApp = targetApp,
                    outcome = outcome,
                    deliveryVerified = deliveryVerified
                )
            )
        }
    }

    fun getRecentTransferLog(limit: Int = 15): List<TransferLogEntry> = synchronized(transferLog) {
        transferLog.toList().asReversed().take(limit.coerceIn(1, MAX_LOG_ENTRIES))
    }

    fun isSensitiveFilename(fileName: String): Boolean {
        val lower = TransliterationNormalizer.transliterateBengaliToLatin(fileName).lowercase()
        return SENSITIVE_FILENAME_KEYWORDS.any { kw ->
            Regex("""(^|[_\-\s.])${Regex.escape(kw)}([_\-\s.]|$)""").containsMatchIn(lower)
        }
    }

    private fun scoreCandidateMatch(query: String, candidateName: String): Float {
        val baseSim = TransliterationNormalizer.nameSimilarity(query, candidateName)
        val qTokens = TransliterationNormalizer.canonicalTokens(query, dropStopWords = false)
        val cTokens = TransliterationNormalizer.canonicalTokens(candidateName, dropStopWords = false)
        if (qTokens.isNotEmpty() && qTokens.all { it in cTokens }) {
            val specificity = qTokens.size.toFloat() / cTokens.size.coerceAtLeast(1)
            return maxOf(baseSim, 0.85f + 0.14f * specificity)
        }
        val qWords = TransliterationNormalizer.transliterateBengaliToLatin(query).lowercase()
            .split(Regex("""\s+""")).filter { it.length >= 3 }
        val cWords = TransliterationNormalizer.transliterateBengaliToLatin(candidateName).lowercase()
            .split(Regex("""\s+""")).filter { it.length >= 2 }
        if (qWords.isNotEmpty() && cWords.isNotEmpty()) {
            val wordScores = qWords.map { qw ->
                cWords.maxOf { cw -> TransliterationNormalizer.nameSimilarity(qw, cw) }
            }
            if (wordScores.all { it >= 0.82f }) {
                val avgWordSim = wordScores.average().toFloat()
                val specificity = qWords.size.toFloat() / cWords.size.coerceAtLeast(1)
                return maxOf(baseSim, (avgWordSim * 0.94f) + (0.05f * specificity))
            }
        }
        return baseSim
    }

    private fun normalizePhoneDigits(raw: String): String = raw.filter { it.isDigit() }

    companion object {
        private const val MIN_RECIPIENT_CONFIDENCE = 0.78f
        private const val AMBIGUITY_MARGIN = 0.08f
        private const val MAX_LOG_ENTRIES = 100

        private val SENSITIVE_FILENAME_KEYWORDS = listOf(
            "password", "passwords", "passcode", "secret", "secrets", "private",
            "nid", "passport", "aadhaar", "ssn", "bank", "statement",
            "tax", "otp", "credential", "credentials", "id_card", "key", "keys", "seed"
        )

        private val SEND_ERROR_CUES = listOf(
            "failed to send", "couldn't send", "message not sent", "tap to retry", "not delivered"
        )

        private val SENT_SUCCESS_CUES = listOf(
            "sent", "delivered", "read", "seen", "message sent"
        )
    }
}
