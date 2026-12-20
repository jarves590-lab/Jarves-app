package com.jarvis.assistant.memory

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.math.ln

enum class MemoryLayer {
    WORKING,
    EPISODIC,
    SEMANTIC,
    PROCEDURAL
}

data class MemoryRecord(
    val id: String,
    val layer: MemoryLayer,
    val category: String,
    val content: String,
    val source: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastUsedAtMs: Long,
    val importance: Float,
    val confidence: Float,
    val useCount: Int,
    val sensitivityTag: String,
    val expiresAtMs: Long? = null,
    val supersedesId: String? = null,
    val userPinned: Boolean = false,
    val active: Boolean = true,
    val subjectHash: String = "",
    val blindedTokens: Set<String> = emptySet()
)

/**
 * Encrypted at-rest representation persisted in SQLite or file backend.
 * Zero plaintext memory content, subject names, or search keywords appear here.
 */
data class StoredMemoryRow(
    val id: String,
    val layer: String,
    val category: String,
    val contentCiphertext: String,
    val subjectHash: String,
    val tokenHashesCsv: String,
    val source: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastUsedAtMs: Long,
    val importance: Float,
    val confidence: Float,
    val useCount: Int,
    val sensitivityTag: String,
    val expiresAtMs: Long?,
    val supersedesId: String?,
    val userPinned: Boolean,
    val active: Boolean
)

interface MemoryStorageBackend {
    fun loadAllRows(): List<StoredMemoryRow>
    fun upsertRow(row: StoredMemoryRow)
    fun deleteRowsByIds(ids: Set<String>): Int
    fun deleteAllRows(): Int
    fun saveWorkingCheckpoint(ciphertext: String)
    fun loadWorkingCheckpoint(): String?
}

/**
 * Encrypted file-backed storage backend (used in JVM unit tests and as a resilient fallback).
 * Every row's content is AES-256-GCM ciphertext and every search token is HMAC-SHA256 blinded.
 */
class EncryptedFileMemoryBackend(
    private val dbFile: File,
    private val checkpointFile: File = File(dbFile.parentFile ?: File("."), "${dbFile.name}.working")
) : MemoryStorageBackend {

    private val gson = Gson()
    private val lock = Any()

    override fun loadAllRows(): List<StoredMemoryRow> = synchronized(lock) {
        if (!dbFile.exists()) return emptyList()
        dbFile.readLines(StandardCharsets.UTF_8)
            .mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) null
                else runCatching { gson.fromJson(trimmed, StoredMemoryRow::class.java) }.getOrNull()
            }
    }

    override fun upsertRow(row: StoredMemoryRow) = synchronized(lock) {
        val current = loadAllRows().toMutableList()
        val idx = current.indexOfFirst { it.id == row.id }
        if (idx >= 0) current[idx] = row else current.add(row)
        persistRows(current)
    }

    override fun deleteRowsByIds(ids: Set<String>): Int = synchronized(lock) {
        if (ids.isEmpty()) return 0
        val current = loadAllRows()
        val remaining = current.filterNot { it.id in ids }
        val removed = current.size - remaining.size
        persistRows(remaining)
        removed
    }

    override fun deleteAllRows(): Int = synchronized(lock) {
        val count = loadAllRows().size
        if (dbFile.exists()) dbFile.writeText("", StandardCharsets.UTF_8)
        if (checkpointFile.exists()) checkpointFile.delete()
        count
    }

    override fun saveWorkingCheckpoint(ciphertext: String) = synchronized(lock) {
        checkpointFile.parentFile?.mkdirs()
        checkpointFile.writeText(ciphertext, StandardCharsets.UTF_8)
    }

    override fun loadWorkingCheckpoint(): String? = synchronized(lock) {
        if (!checkpointFile.exists()) null
        else checkpointFile.readText(StandardCharsets.UTF_8).trim().ifEmpty { null }
    }

    private fun persistRows(rows: List<StoredMemoryRow>) {
        dbFile.parentFile?.mkdirs()
        val text = rows.joinToString("\n") { gson.toJson(it) }
        dbFile.writeText(text, StandardCharsets.UTF_8)
    }
}

data class WorkingTaskCheckpoint(
    val taskId: String,
    val goal: String,
    val planSteps: List<String>,
    val completedSteps: List<String>,
    val lastGoodPackage: String,
    val lastGoodScreenHash: String,
    val updatedAtMs: Long
)

/**
 * Full 4-layer encrypted private Memory Vault with secret redaction, conflict superseding,
 * Bengali/Banglish/English hybrid retrieval, strict token budgets, consolidation,
 * incognito pause mode, and verified hard deletion.
 */
class MemoryVault(
    private val backend: MemoryStorageBackend,
    private val cipher: MemoryCipher,
    private val isEnabledProvider: () -> Boolean = { true },
    private val isIncognitoProvider: () -> Boolean = { false }
) {

    data class WriteResult(
        val saved: Boolean,
        val record: MemoryRecord? = null,
        val blockedReason: String? = null,
        val supersededContent: String? = null,
        val significantConflict: Boolean = false,
        val deduplicated: Boolean = false
    )

    data class ScoredMemory(
        val record: MemoryRecord,
        val score: Float
    )

    private val gson = Gson()
    private val lock = Any()
    @Volatile
    private var workingCheckpoint: WorkingTaskCheckpoint? = null

    init {
        // Restore working-memory checkpoint if process restarted mid-task.
        runCatching {
            val enc = backend.loadWorkingCheckpoint()
            if (!enc.isNullOrBlank()) {
                val json = cipher.decrypt(enc)
                if (!json.isNullOrBlank()) {
                    workingCheckpoint = gson.fromJson(json, WorkingTaskCheckpoint::class.java)
                }
            }
        }
    }

    fun isMemoryActive(): Boolean = isEnabledProvider() && !isIncognitoProvider()

    // -------------------------------------------------------------------------
    // Working Memory (RAM + Encrypted Checkpoint across calls/reconnects/restarts)
    // -------------------------------------------------------------------------

    fun updateWorkingTask(checkpoint: WorkingTaskCheckpoint) {
        if (!isMemoryActive()) return
        workingCheckpoint = checkpoint
        val cleanGoal = SecretRedactor.scrubForLog(checkpoint.goal)
        val safeCopy = checkpoint.copy(goal = cleanGoal)
        runCatching {
            backend.saveWorkingCheckpoint(cipher.encrypt(gson.toJson(safeCopy)))
        }
    }

    fun getWorkingTask(): WorkingTaskCheckpoint? = if (isMemoryActive()) workingCheckpoint else null

    fun clearWorkingTask() {
        workingCheckpoint = null
        runCatching { backend.saveWorkingCheckpoint("") }
    }

    // -------------------------------------------------------------------------
    // Writing Memory (Explicit, Implicit, Alias, Procedural)
    // -------------------------------------------------------------------------

    fun remember(
        rawContent: String,
        layer: MemoryLayer = MemoryLayer.SEMANTIC,
        category: String = "general",
        subjectKey: String? = null,
        source: String = SOURCE_EXPLICIT_USER,
        importance: Float = 0.85f,
        confidence: Float = 0.95f,
        sensitivityTag: String = "NORMAL",
        expiresAtMs: Long? = null,
        userPinned: Boolean = (source == SOURCE_EXPLICIT_USER),
        fromRestrictedScreen: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): WriteResult = synchronized(lock) {
        if (!isEnabledProvider()) {
            return WriteResult(saved = false, blockedReason = "memory_disabled")
        }
        if (isIncognitoProvider()) {
            return WriteResult(saved = false, blockedReason = "incognito_paused")
        }

        val redaction = SecretRedactor.inspectForMemoryWrite(rawContent, fromRestrictedScreen)
        if (!redaction.allowed) {
            return WriteResult(saved = false, blockedReason = redaction.blockedReason)
        }

        val cleanText = redaction.cleanedText.take(MAX_RECORD_CHARS)
        val inferredSubject = (subjectKey?.trim()?.takeIf { it.isNotEmpty() } ?: inferSubjectKey(cleanText, category))
            .lowercase()
        val subjectHash = if (inferredSubject.isNotEmpty()) cipher.blindToken("subj:$inferredSubject") else ""
        val tokens = TransliterationNormalizer.canonicalTokens("$category $inferredSubject $cleanText", dropStopWords = false)
            .map { cipher.blindToken(it) }
            .toSet()

        val activeRecords = loadDecodedRecords(includeSuperseded = false, nowMs = nowMs)

        // 1) Exact / near-exact content deduplication within the same layer.
        val exactDup = activeRecords.firstOrNull {
            it.layer == layer && normalizeWhitespace(it.content).equals(normalizeWhitespace(cleanText), ignoreCase = true)
        }
        if (exactDup != null) {
            val merged = exactDup.copy(
                updatedAtMs = nowMs,
                lastUsedAtMs = nowMs,
                importance = maxOf(exactDup.importance, importance).coerceIn(0f, 1f),
                confidence = maxOf(exactDup.confidence, confidence).coerceIn(0f, 1f),
                useCount = exactDup.useCount + 1,
                userPinned = exactDup.userPinned || userPinned,
                blindedTokens = exactDup.blindedTokens + tokens
            )
            backend.upsertRow(encodeRow(merged))
            return WriteResult(saved = true, record = merged, deduplicated = true)
        }

        // 2) Subject conflict detection: keep newest active and link old record via supersedesId.
        var supersededOld: MemoryRecord? = null
        if (subjectHash.isNotEmpty() && layer == MemoryLayer.SEMANTIC) {
            supersededOld = activeRecords.firstOrNull {
                it.layer == MemoryLayer.SEMANTIC && it.subjectHash == subjectHash
            }
            if (supersededOld != null) {
                val deactivated = supersededOld.copy(active = false, updatedAtMs = nowMs)
                backend.upsertRow(encodeRow(deactivated))
            }
        }

        val fresh = MemoryRecord(
            id = UUID.randomUUID().toString(),
            layer = layer,
            category = category.lowercase().trim().ifEmpty { "general" },
            content = cleanText,
            source = source,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            lastUsedAtMs = nowMs,
            importance = importance.coerceIn(0f, 1f),
            confidence = confidence.coerceIn(0f, 1f),
            useCount = 1,
            sensitivityTag = sensitivityTag,
            expiresAtMs = expiresAtMs,
            supersedesId = supersededOld?.id,
            userPinned = userPinned,
            active = true,
            subjectHash = subjectHash,
            blindedTokens = tokens
        )
        backend.upsertRow(encodeRow(fresh))

        return WriteResult(
            saved = true,
            record = fresh,
            supersededContent = supersededOld?.content,
            significantConflict = supersededOld != null && (supersededOld.userPinned || supersededOld.confidence >= 0.75f)
        )
    }

    /**
     * Saves a verified contact alias (e.g. "Rahim bhai" -> "Md. Abdur Rahim (+88017...)")
     * so future file transfers and calls resolve unambiguously.
     */
    fun rememberContactAlias(
        aliasPhrase: String,
        canonicalContactName: String,
        targetAppOrPhone: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): WriteResult {
        val cleanAlias = aliasPhrase.trim()
        val cleanTarget = canonicalContactName.trim()
        if (cleanAlias.isEmpty() || cleanTarget.isEmpty()) {
            return WriteResult(saved = false, blockedReason = "empty_alias")
        }
        val extra = if (targetAppOrPhone.isNotBlank()) " [$targetAppOrPhone]" else ""
        val skel = TransliterationNormalizer.canonicalTokens(cleanAlias, dropStopWords = false).joinToString("_")
        return remember(
            rawContent = "Contact alias '$cleanAlias' refers to '$cleanTarget'$extra",
            layer = MemoryLayer.SEMANTIC,
            category = "contact_alias",
            subjectKey = "alias:$skel",
            source = SOURCE_CONTACT_ALIAS,
            importance = 0.92f,
            confidence = 0.96f,
            sensitivityTag = "ALIAS",
            userPinned = true,
            nowMs = nowMs
        )
    }

    /**
     * Records a concise episodic task summary and extracts low-risk procedural wins.
     */
    fun recordTaskEpisode(
        taskSummary: String,
        appName: String,
        succeeded: Boolean,
        issueHit: String? = null,
        recoverySolution: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (!isMemoryActive()) return
        val outcome = if (succeeded) "succeeded" else "failed"
        val issueNote = if (!issueHit.isNullOrBlank()) "; issue: $issueHit" else ""
        val fixNote = if (!recoverySolution.isNullOrBlank()) "; solved by: $recoverySolution" else ""
        val episodeText = "Task on ${appName.ifBlank { "phone" }} ($outcome): $taskSummary$issueNote$fixNote"
        remember(
            rawContent = episodeText,
            layer = MemoryLayer.EPISODIC,
            category = "episode",
            source = SOURCE_IMPLICIT_TASK,
            importance = if (succeeded) 0.55f else 0.65f,
            confidence = 0.90f,
            userPinned = false,
            nowMs = nowMs
        )
        if (succeeded && !issueHit.isNullOrBlank() && !recoverySolution.isNullOrBlank()) {
            remember(
                rawContent = "In ${appName.ifBlank { "app" }}, when '$issueHit' occurs, '$recoverySolution' resolves it.",
                layer = MemoryLayer.PROCEDURAL,
                category = "recovery",
                subjectKey = "proc:${appName.lowercase()}:${issueHit.lowercase().take(40)}",
                source = SOURCE_RECOVERY_WIN,
                importance = 0.80f,
                confidence = 0.88f,
                userPinned = false,
                nowMs = nowMs
            )
        }
    }

    // -------------------------------------------------------------------------
    // Hybrid Retrieval (Blinded Keyword/Transliteration + Importance x Recency)
    // -------------------------------------------------------------------------

    fun queryRelevant(
        query: String,
        layers: Set<MemoryLayer> = MemoryLayer.entries.toSet(),
        topK: Int = 8,
        minScore: Float = 0.12f,
        touchUsed: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): List<ScoredMemory> = synchronized(lock) {
        if (!isMemoryActive()) return emptyList()
        val active = loadDecodedRecords(includeSuperseded = false, nowMs = nowMs)
            .filter { it.layer in layers }
        if (active.isEmpty()) return emptyList()

        val qTokens = TransliterationNormalizer.canonicalTokens(query, dropStopWords = true)
            .ifEmpty { TransliterationNormalizer.canonicalTokens(query, dropStopWords = false) }
        val blindedQuery = qTokens.map { cipher.blindToken(it) }.toSet()

        val scored = ArrayList<ScoredMemory>(active.size)
        for (rec in active) {
            val overlapCount = if (blindedQuery.isEmpty()) {
                0
            } else {
                blindedQuery.count { it in rec.blindedTokens }
            }
            if (blindedQuery.isNotEmpty() && overlapCount == 0) continue

            val keywordRelevance = if (blindedQuery.isEmpty()) {
                0.4f
            } else {
                val ratio = overlapCount.toFloat() / blindedQuery.size.coerceAtLeast(1)
                val multiHitBoost = if (overlapCount >= 2) 1.25f else 1.0f
                (ratio * multiHitBoost).coerceAtMost(1.35f)
            }
            val daysSinceUse = ((nowMs - rec.lastUsedAtMs).coerceAtLeast(0L)) / 86_400_000.0
            val recency = (1.0 / (1.0 + daysSinceUse * 0.04)).toFloat().coerceIn(0.35f, 1.0f)
            val usageBoost = (1.0 + ln(1.0 + rec.useCount.toDouble()) * 0.08).toFloat()

            val totalScore = (keywordRelevance * 0.64f + rec.importance * 0.22f + recency * 0.14f) * usageBoost
            if (totalScore >= minScore) {
                scored.add(ScoredMemory(rec, totalScore))
            }
        }

        val winners = scored.sortedByDescending { it.score }.take(topK)
        if (touchUsed && winners.isNotEmpty()) {
            for (w in winners) {
                val touched = w.record.copy(
                    lastUsedAtMs = nowMs,
                    useCount = w.record.useCount + 1
                )
                backend.upsertRow(encodeRow(touched))
            }
        }
        return winners
    }

    /**
     * Resolves a stored contact alias (e.g. "রহিম ভাই" / "Rahim vai") to the canonical contact name.
     */
    fun resolveStoredAlias(queryName: String, nowMs: Long = System.currentTimeMillis()): String? {
        val hits = queryRelevant(
            query = queryName,
            layers = setOf(MemoryLayer.SEMANTIC),
            topK = 3,
            minScore = 0.25f,
            touchUsed = true,
            nowMs = nowMs
        ).filter { it.record.category == "contact_alias" }

        val regex = Regex("""Contact alias '([^']+)' refers to '([^']+)'""")
        for (hit in hits) {
            val m = regex.find(hit.record.content) ?: continue
            val savedAlias = m.groupValues[1]
            val target = m.groupValues[2]
            if (TransliterationNormalizer.nameSimilarity(queryName, savedAlias) >= 0.76f) {
                return target
            }
        }
        return null
    }

    /**
     * Builds the compact token-budgeted MEMORY VAULT prompt block (profile <= 280 tokens,
     * top-K turn context <= 380 tokens) for injection into PromptBuilder across sessions & reconnects.
     */
    fun buildPromptMemoryBlock(
        currentTurnQuery: String = "",
        profileTokenBudget: Int = 280,
        turnTokenBudget: Int = 380,
        nowMs: Long = System.currentTimeMillis()
    ): String = synchronized(lock) {
        if (!isMemoryActive()) {
            return "(Memory Vault paused / incognito mode active — do not read or save personal memories.)"
        }

        val allActive = loadDecodedRecords(includeSuperseded = false, nowMs = nowMs)
        val profileItems = allActive
            .filter { it.layer == MemoryLayer.SEMANTIC }
            .sortedWith(compareByDescending<MemoryRecord> { it.userPinned }.thenByDescending { it.importance * it.confidence }.thenByDescending { it.updatedAtMs })

        val sb = StringBuilder()
        sb.append("STRUCTURED MEMORY VAULT (ON-DEVICE ENCRYPTED)\n")
        sb.append("Rule: Use memory when relevant. NEVER invent or hallucinate memories. If a fact or past task is not listed below, say honestly 'আমার মনে নেই' / 'I don't remember'. Low-confidence items must be phrased as a question.\n")

        var profileTokens = 0
        val includedIds = HashSet<String>()
        if (profileItems.isNotEmpty()) {
            sb.append("Core User Profile & Preferences:\n")
            for (rec in profileItems) {
                val line = formatMemoryLine(rec)
                val cost = estimateTokens(line)
                if (profileTokens + cost > profileTokenBudget) break
                sb.append(line).append('\n')
                profileTokens += cost
                includedIds.add(rec.id)
            }
        }

        val turnCandidates = if (currentTurnQuery.isNotBlank()) {
            queryRelevant(currentTurnQuery, topK = 8, touchUsed = false, nowMs = nowMs).map { it.record }
        } else {
            allActive
                .filter { it.layer == MemoryLayer.EPISODIC || it.layer == MemoryLayer.PROCEDURAL }
                .sortedByDescending { it.updatedAtMs }
                .take(5)
        }.filterNot { it.id in includedIds }

        var turnTokens = 0
        if (turnCandidates.isNotEmpty()) {
            sb.append("Relevant Context, Past Episodes & Playbook Wins:\n")
            for (rec in turnCandidates) {
                val line = formatMemoryLine(rec)
                val cost = estimateTokens(line)
                if (turnTokens + cost > turnTokenBudget) break
                sb.append(line).append('\n')
                turnTokens += cost
            }
        }

        workingCheckpoint?.let { wp ->
            sb.append("Active Task Checkpoint: ${wp.goal} (done ${wp.completedSteps.size}/${wp.planSteps.size} steps)\n")
        }

        if (includedIds.isEmpty() && turnCandidates.isEmpty() && workingCheckpoint == null) {
            sb.append("(No stored memories yet.)\n")
        }
        return sb.toString().trimEnd()
    }

    // -------------------------------------------------------------------------
    // User Control: View, Edit, Forget (Verified Hard Delete), Wipe, Consolidation
    // -------------------------------------------------------------------------

    fun listActiveRecords(
        layer: MemoryLayer? = null,
        nowMs: Long = System.currentTimeMillis()
    ): List<MemoryRecord> = synchronized(lock) {
        loadDecodedRecords(includeSuperseded = false, nowMs = nowMs)
            .filter { layer == null || it.layer == layer }
            .sortedByDescending { it.updatedAtMs }
    }

    fun editRecord(id: String, newContent: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val redaction = SecretRedactor.inspectForMemoryWrite(newContent)
        if (!redaction.allowed) return false
        val existing = loadDecodedRecords(includeSuperseded = true, nowMs = nowMs).firstOrNull { it.id == id } ?: return false
        val clean = redaction.cleanedText.take(MAX_RECORD_CHARS)
        val tokens = TransliterationNormalizer.canonicalTokens("${existing.category} $clean", dropStopWords = false)
            .map { cipher.blindToken(it) }
            .toSet()
        val updated = existing.copy(
            content = clean,
            updatedAtMs = nowMs,
            blindedTokens = tokens
        )
        backend.upsertRow(encodeRow(updated))
        true
    }

    fun deleteById(id: String): Boolean = synchronized(lock) {
        val removed = backend.deleteRowsByIds(setOf(id))
        val stillPresent = backend.loadAllRows().any { it.id == id }
        removed > 0 && !stillPresent
    }

    /**
     * Hard-deletes all records (including superseded history) matching `query` via
     * blinded token overlap or substring match, and verifies 0 matching rows remain.
     */
    fun forgetMatching(query: String): Int = synchronized(lock) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return 0
        val qTokens = TransliterationNormalizer.canonicalTokens(trimmed, dropStopWords = true)
            .ifEmpty { TransliterationNormalizer.canonicalTokens(trimmed, dropStopWords = false) }
        val blinded = qTokens.map { cipher.blindToken(it) }.toSet()
        val normQuery = TransliterationNormalizer.transliterateBengaliToLatin(trimmed).lowercase()

        val all = loadDecodedRecords(includeSuperseded = true, nowMs = Long.MAX_VALUE / 2)
        val matchingIds = all.filter { rec ->
            val latinContent = TransliterationNormalizer.transliterateBengaliToLatin(rec.content).lowercase()
            latinContent.contains(normQuery) ||
                rec.content.lowercase().contains(trimmed.lowercase()) ||
                (blinded.isNotEmpty() && blinded.all { it in rec.blindedTokens })
        }.map { it.id }.toSet()

        if (matchingIds.isEmpty()) return 0
        val removed = backend.deleteRowsByIds(matchingIds)
        // Verify hard deletion
        val leftover = backend.loadAllRows().any { it.id in matchingIds }
        if (leftover) 0 else removed
    }

    fun wipeAll(): Int = synchronized(lock) {
        workingCheckpoint = null
        val removed = backend.deleteAllRows()
        val emptyVerified = backend.loadAllRows().isEmpty()
        if (emptyVerified) removed else 0
    }

    /**
     * Maintenance consolidation: removes expired items, prunes old inactive/superseded rows,
     * and enforces per-layer quotas while NEVER auto-deleting `userPinned` items.
     */
    fun runConsolidation(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val allRows = loadDecodedRecords(includeSuperseded = true, nowMs = 0L)
        val toDelete = HashSet<String>()

        // 1) Remove expired records (unless explicitly user-pinned without expiry).
        for (rec in allRows) {
            if (rec.expiresAtMs != null && rec.expiresAtMs <= nowMs) {
                toDelete.add(rec.id)
            }
            // Prune superseded inactive records older than 30 days.
            if (!rec.active && !rec.userPinned && nowMs - rec.updatedAtMs > 30L * 86_400_000L) {
                toDelete.add(rec.id)
            }
        }

        // 2) Enforce per-layer unpinned quotas (keep highest importance * recency).
        val quotas = mapOf(
            MemoryLayer.SEMANTIC to 300,
            MemoryLayer.EPISODIC to 150,
            MemoryLayer.PROCEDURAL to 150,
            MemoryLayer.WORKING to 20
        )
        for ((layer, cap) in quotas) {
            val activeLayer = allRows.filter { it.active && it.layer == layer && it.id !in toDelete }
            if (activeLayer.size > cap) {
                val unpinned = activeLayer
                    .filterNot { it.userPinned }
                    .sortedBy { it.importance * (1f / (1f + ((nowMs - it.lastUsedAtMs).coerceAtLeast(0L) / 86_400_000f))) }
                val excess = (activeLayer.size - cap).coerceAtMost(unpinned.size)
                for (i in 0 until excess) {
                    toDelete.add(unpinned[i].id)
                }
            }
        }

        return if (toDelete.isEmpty()) 0 else backend.deleteRowsByIds(toDelete)
    }

    fun exportToJson(nowMs: Long = System.currentTimeMillis()): String = synchronized(lock) {
        val records = listActiveRecords(nowMs = nowMs)
        val root = JsonObject().apply {
            addProperty("version", 2)
            addProperty("exported_at_ms", nowMs)
            addProperty("count", records.size)
            add("records", gson.toJsonTree(records.map {
                mapOf(
                    "layer" to it.layer.name,
                    "category" to it.category,
                    "content" to it.content,
                    "importance" to it.importance,
                    "confidence" to it.confidence,
                    "user_pinned" to it.userPinned
                )
            }))
        }
        gson.toJson(root)
    }

    // -------------------------------------------------------------------------
    // Internal Helpers
    // -------------------------------------------------------------------------

    private fun formatMemoryLine(rec: MemoryRecord): String {
        val tag = when (rec.layer) {
            MemoryLayer.SEMANTIC -> rec.category
            MemoryLayer.EPISODIC -> "past_task"
            MemoryLayer.PROCEDURAL -> "playbook"
            MemoryLayer.WORKING -> "working"
        }
        return if (rec.confidence < LOW_CONFIDENCE_THRESHOLD) {
            "- [$tag | LOW_CONFIDENCE — ask to confirm] ${rec.content}"
        } else {
            "- [$tag] ${rec.content}"
        }
    }

    private fun loadDecodedRecords(includeSuperseded: Boolean, nowMs: Long): List<MemoryRecord> {
        val rows = backend.loadAllRows()
        val out = ArrayList<MemoryRecord>(rows.size)
        for (row in rows) {
            if (!includeSuperseded && !row.active) continue
            if (nowMs > 0L && row.expiresAtMs != null && row.expiresAtMs <= nowMs) continue
            val plain = cipher.decrypt(row.contentCiphertext) ?: continue
            val layer = runCatching { MemoryLayer.valueOf(row.layer) }.getOrDefault(MemoryLayer.SEMANTIC)
            val tokens = if (row.tokenHashesCsv.isBlank()) {
                emptySet()
            } else {
                row.tokenHashesCsv.split(',').filter { it.isNotEmpty() }.toSet()
            }
            out.add(
                MemoryRecord(
                    id = row.id,
                    layer = layer,
                    category = row.category,
                    content = plain,
                    source = row.source,
                    createdAtMs = row.createdAtMs,
                    updatedAtMs = row.updatedAtMs,
                    lastUsedAtMs = row.lastUsedAtMs,
                    importance = row.importance,
                    confidence = row.confidence,
                    useCount = row.useCount,
                    sensitivityTag = row.sensitivityTag,
                    expiresAtMs = row.expiresAtMs,
                    supersedesId = row.supersedesId,
                    userPinned = row.userPinned,
                    active = row.active,
                    subjectHash = row.subjectHash,
                    blindedTokens = tokens
                )
            )
        }
        return out
    }

    private fun encodeRow(rec: MemoryRecord): StoredMemoryRow {
        return StoredMemoryRow(
            id = rec.id,
            layer = rec.layer.name,
            category = rec.category,
            contentCiphertext = cipher.encrypt(rec.content),
            subjectHash = rec.subjectHash,
            tokenHashesCsv = rec.blindedTokens.joinToString(","),
            source = rec.source,
            createdAtMs = rec.createdAtMs,
            updatedAtMs = rec.updatedAtMs,
            lastUsedAtMs = rec.lastUsedAtMs,
            importance = rec.importance,
            confidence = rec.confidence,
            useCount = rec.useCount,
            sensitivityTag = rec.sensitivityTag,
            expiresAtMs = rec.expiresAtMs,
            supersedesId = rec.supersedesId,
            userPinned = rec.userPinned,
            active = rec.active
        )
    }

    private fun inferSubjectKey(text: String, category: String): String {
        val latin = TransliterationNormalizer.transliterateBengaliToLatin(text).lowercase()
        return when {
            Regex("""\b(live in|lives in|my city|current city|hometown|thaki|basha holo|shohor)\b""").containsMatchIn(latin) ->
                "user_city"
            Regex("""\b(my name is|call me|address me as|amar naam|amar nam|amake dakbe)\b""").containsMatchIn(latin) ->
                "user_name"
            Regex("""\b(favorite food|favourite food|priyo khabar|pochonder khabar)\b""").containsMatchIn(latin) ->
                "user_favorite_food"
            Regex("""\b(favorite drink|favourite drink|priyo paniyo|coffee or tea)\b""").containsMatchIn(latin) ->
                "user_favorite_drink"
            Regex("""\b(preferred language|speak in|reply in|kotha bolbe)\b""").containsMatchIn(latin) ->
                "user_preferred_language"
            Regex("""\b(my birthday|amar jonmodin)\b""").containsMatchIn(latin) ->
                "user_birthday"
            category.equals("contact_alias", ignoreCase = true) -> {
                val m = Regex("""alias '([^']+)'""").find(text)
                if (m != null) "alias:${m.groupValues[1].lowercase()}" else ""
            }
            else -> ""
        }
    }

    private fun normalizeWhitespace(s: String): String = s.trim().replace(Regex("""\s+"""), " ")

    companion object {
        const val SOURCE_EXPLICIT_USER = "EXPLICIT_USER"
        const val SOURCE_IMPLICIT_TASK = "IMPLICIT_TASK"
        const val SOURCE_CONTACT_ALIAS = "CONTACT_ALIAS"
        const val SOURCE_RECOVERY_WIN = "RECOVERY_WIN"
        private const val MAX_RECORD_CHARS = 500
        private const val LOW_CONFIDENCE_THRESHOLD = 0.65f

        fun estimateTokens(text: String): Int = (text.length + 3) / 4
    }
}
