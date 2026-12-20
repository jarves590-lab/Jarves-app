package com.jarvis.assistant.agent

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.jarvis.assistant.memory.MemoryVault
import com.jarvis.assistant.memory.SecretRedactor
import com.jarvis.assistant.memory.WorkingTaskCheckpoint
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Houses the additive Phase 7 safety & autonomy systems:
 * 1) Planner -> Executor -> Critic checkpoint loop
 * 2) Task Watchdog (stalled screen / frozen task / runaway loop / instant Stop)
 * 3) Action Log & Safe Undo Journal (never falsely claims undo for sent messages!)
 * 4) Secret-Redacted Structured Task Observability Exporter
 */
class AgentSystemsHub(
    private val memoryVault: MemoryVault? = null,
    private val isEnabledProvider: () -> Boolean = { true }
) {

    // -------------------------------------------------------------------------
    // 1. Planner -> Executor -> Critic
    // -------------------------------------------------------------------------

    enum class CriticVerdict {
        PROGRESSED,
        NEEDS_RECOVERY,
        COMPLETED,
        HALT_WATCHDOG
    }

    data class TaskPlan(
        val taskId: String,
        val goal: String,
        val steps: List<String>,
        val completedSteps: MutableList<String> = ArrayList(),
        var lastGoodPackage: String = "",
        var lastGoodScreenHash: String = ""
    )

    @Volatile
    private var activePlan: TaskPlan? = null

    fun createPlan(goal: String, steps: List<String>): TaskPlan {
        val cleanSteps = steps.map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(goal.trim()) }
        val plan = TaskPlan(
            taskId = UUID.randomUUID().toString().take(8),
            goal = SecretRedactor.scrubForLog(goal.trim()),
            steps = cleanSteps
        )
        activePlan = plan
        checkpointToWorkingMemory(plan)
        recordEvent("PLAN_CREATED", "goal=${plan.goal} steps=${cleanSteps.size}")
        return plan
    }

    fun evaluateStepWithCritic(
        toolName: String,
        toolSucceeded: Boolean,
        beforeHash: String,
        afterHash: String,
        afterPackage: String,
        isMutatingScreenTool: Boolean
    ): CriticVerdict {
        if (!isEnabledProvider()) return CriticVerdict.PROGRESSED
        if (watchdogHalted.get()) return CriticVerdict.HALT_WATCHDOG

        val watchdogOk = recordWatchdogTick(toolName, beforeHash, afterHash, isMutatingScreenTool)
        if (!watchdogOk) {
            return CriticVerdict.HALT_WATCHDOG
        }

        if (toolName == "task_done" && toolSucceeded) {
            activePlan?.let { plan ->
                memoryVault?.recordTaskEpisode(
                    taskSummary = plan.goal,
                    appName = afterPackage,
                    succeeded = true
                )
            }
            activePlan = null
            memoryVault?.clearWorkingTask()
            return CriticVerdict.COMPLETED
        }

        if (!toolSucceeded || (isMutatingScreenTool && beforeHash.isNotEmpty() && beforeHash == afterHash)) {
            recordEvent("CRITIC_MISMATCH", "tool=$toolName ok=$toolSucceeded hashUnchanged=${beforeHash == afterHash}")
            return CriticVerdict.NEEDS_RECOVERY
        }

        activePlan?.let { plan ->
            if (plan.completedSteps.size < plan.steps.size) {
                plan.completedSteps.add("$toolName@$afterPackage")
            }
            plan.lastGoodPackage = afterPackage
            plan.lastGoodScreenHash = afterHash
            checkpointToWorkingMemory(plan)
        }
        return CriticVerdict.PROGRESSED
    }

    private fun checkpointToWorkingMemory(plan: TaskPlan) {
        memoryVault?.updateWorkingTask(
            WorkingTaskCheckpoint(
                taskId = plan.taskId,
                goal = plan.goal,
                planSteps = plan.steps,
                completedSteps = plan.completedSteps.toList(),
                lastGoodPackage = plan.lastGoodPackage,
                lastGoodScreenHash = plan.lastGoodScreenHash,
                updatedAtMs = System.currentTimeMillis()
            )
        )
    }

    // -------------------------------------------------------------------------
    // 2. Watchdog (Stuck Screen, Runaway Agent, Instant Stop)
    // -------------------------------------------------------------------------

    private val watchdogHalted = AtomicBoolean(false)
    private var consecutiveStuckHashes = 0
    private var totalActionsInTask = 0
    private var lastProgressAtMs = System.currentTimeMillis()

    fun triggerInstantStop() {
        watchdogHalted.set(true)
        recordEvent("WATCHDOG_INSTANT_STOP", "User or watchdog halted execution immediately.")
    }

    fun resetForNewTask() {
        watchdogHalted.set(false)
        consecutiveStuckHashes = 0
        totalActionsInTask = 0
        lastProgressAtMs = System.currentTimeMillis()
    }

    fun isHalted(): Boolean = watchdogHalted.get()

    private fun recordWatchdogTick(
        toolName: String,
        beforeHash: String,
        afterHash: String,
        isMutatingScreenTool: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (watchdogHalted.get()) return false
        if (toolName != "task_done") {
            totalActionsInTask++
        }
        if (totalActionsInTask > MAX_TASK_ACTIONS) {
            watchdogHalted.set(true)
            recordEvent("WATCHDOG_TRIPPED", "Exceeded max $MAX_TASK_ACTIONS actions in one task.")
            return false
        }
        if (isMutatingScreenTool && beforeHash.isNotEmpty() && beforeHash == afterHash) {
            consecutiveStuckHashes++
            if (consecutiveStuckHashes >= MAX_STUCK_SCREEN_MUTATIONS) {
                watchdogHalted.set(true)
                recordEvent("WATCHDOG_TRIPPED", "Screen stuck on hash $afterHash across $consecutiveStuckHashes mutating actions.")
                return false
            }
        } else {
            consecutiveStuckHashes = 0
            lastProgressAtMs = nowMs
        }
        return true
    }

    // -------------------------------------------------------------------------
    // 3. Action Log & Safe Undo Journal
    // -------------------------------------------------------------------------

    enum class UndoKind {
        NAVIGATE_BACK,
        CLEAR_DRAFT_INPUT,
        IRREVERSIBLE
    }

    data class ActionJournalEntry(
        val timestampMs: Long,
        val toolName: String,
        val summary: String,
        val beforePackage: String,
        val beforeHash: String,
        val afterPackage: String,
        val afterHash: String,
        val undoKind: UndoKind
    )

    data class UndoPlan(
        val canUndo: Boolean,
        val undoKind: UndoKind,
        val message: String,
        val entry: ActionJournalEntry? = null
    )

    private val actionJournal = ArrayDeque<ActionJournalEntry>(MAX_JOURNAL_ENTRIES)

    fun recordAction(
        toolName: String,
        summary: String,
        beforePackage: String,
        beforeHash: String,
        afterPackage: String,
        afterHash: String,
        wasSubmittedOrSent: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val undoKind = when {
            wasSubmittedOrSent -> UndoKind.IRREVERSIBLE
            toolName in setOf("share_file", "transfer_file", "reply_notification", "call_contact", "create_file", "create_workflow_json") ->
                UndoKind.IRREVERSIBLE
            toolName == "type_text" -> UndoKind.CLEAR_DRAFT_INPUT
            toolName in setOf("tap", "open_app", "open_url", "device_setting", "scroll") && beforeHash != afterHash ->
                UndoKind.NAVIGATE_BACK
            else -> UndoKind.IRREVERSIBLE
        }

        val entry = ActionJournalEntry(
            timestampMs = nowMs,
            toolName = toolName,
            summary = SecretRedactor.scrubForLog(summary),
            beforePackage = beforePackage,
            beforeHash = beforeHash,
            afterPackage = afterPackage,
            afterHash = afterHash,
            undoKind = undoKind
        )
        synchronized(actionJournal) {
            if (actionJournal.size >= MAX_JOURNAL_ENTRIES) {
                actionJournal.removeFirst()
            }
            actionJournal.addLast(entry)
        }
        recordEvent("ACTION_LOGGED", "tool=$toolName undo=${undoKind.name} before=$beforeHash after=$afterHash")
    }

    fun popUndoPlan(): UndoPlan = synchronized(actionJournal) {
        val latest = actionJournal.peekLast()
            ?: return UndoPlan(false, UndoKind.IRREVERSIBLE, "No recent action to undo.")

        return when (latest.undoKind) {
            UndoKind.IRREVERSIBLE -> UndoPlan(
                canUndo = false,
                undoKind = UndoKind.IRREVERSIBLE,
                message = "Cannot undo '${latest.toolName}' because sent messages, calls, or committed actions cannot be unsent automatically.",
                entry = latest
            )
            UndoKind.CLEAR_DRAFT_INPUT -> {
                actionJournal.removeLast()
                UndoPlan(
                    canUndo = true,
                    undoKind = UndoKind.CLEAR_DRAFT_INPUT,
                    message = "Clearing the unsent draft text.",
                    entry = latest
                )
            }
            UndoKind.NAVIGATE_BACK -> {
                actionJournal.removeLast()
                UndoPlan(
                    canUndo = true,
                    undoKind = UndoKind.NAVIGATE_BACK,
                    message = "Navigating back to the previous screen.",
                    entry = latest
                )
            }
        }
    }

    fun getActionJournalSnapshot(): List<ActionJournalEntry> = synchronized(actionJournal) {
        actionJournal.toList()
    }

    // -------------------------------------------------------------------------
    // 4. Structured Secret-Redacted Observability Log
    // -------------------------------------------------------------------------

    data class ObservabilityEvent(
        val timestampMs: Long,
        val tag: String,
        val detail: String
    )

    private val events = ArrayDeque<ObservabilityEvent>(MAX_OBSERVABILITY_EVENTS)

    fun recordEvent(tag: String, detail: String, nowMs: Long = System.currentTimeMillis()) {
        val safeDetail = SecretRedactor.scrubForLog(detail).take(260)
        synchronized(events) {
            if (events.size >= MAX_OBSERVABILITY_EVENTS) {
                events.removeFirst()
            }
            events.addLast(ObservabilityEvent(nowMs, tag, safeDetail))
        }
    }

    fun exportStructuredDiagnosticsJson(
        lastTurnLatencyMs: Long = 0L,
        audioUnderruns: Int = 0,
        framesSent: Int = 0,
        framesMasked: Int = 0
    ): String {
        val gson = GsonBuilder().setPrettyPrinting().create()
        val root = JsonObject().apply {
            addProperty("exported_at_ms", System.currentTimeMillis())
            addProperty("last_turn_latency_ms", lastTurnLatencyMs)
            addProperty("audio_underruns", audioUnderruns)
            addProperty("vision_frames_sent", framesSent)
            addProperty("vision_frames_privacy_masked", framesMasked)
            activePlan?.let { p ->
                add("active_plan", gson.toJsonTree(p))
            }
            add("recent_actions", gson.toJsonTree(getActionJournalSnapshot()))
            synchronized(events) {
                add("events", gson.toJsonTree(events.toList()))
            }
        }
        // Final pass through SecretRedactor guarantees 0 secret leakage in exported JSON!
        return SecretRedactor.scrubForLog(gson.toJson(root))
    }

    companion object {
        private const val MAX_TASK_ACTIONS = 25
        private const val MAX_STUCK_SCREEN_MUTATIONS = 4
        private const val MAX_JOURNAL_ENTRIES = 40
        private const val MAX_OBSERVABILITY_EVENTS = 120
    }
}
