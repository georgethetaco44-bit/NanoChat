package dev.nanochat.ai.agent

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat

/** Sequential specialist roles executed one AICore call at a time. */
enum class AgentRole {
    PLANNER,
    SUB_ORCHESTRATOR,
    EXECUTOR,
    SCRAPER,
    VERIFIER,
    COMPACTOR,
    SYNTHESIZER,
}

/** Lifecycle status of an individual step in an agent plan. */
enum class AgentStepState {
    PENDING,
    RUNNING,
    PASSED,
    FAILED,
    SPLIT,
}

data class AgentPlanStep(
    val id: String,
    val title: String,
    val instructions: String,
    val check: String,
    val needsCode: Boolean = true,
    val depth: Int = 0,
    val createsApp: Boolean = false,
)

data class AgentStepStatus(
    val id: String,
    val title: String,
    val state: AgentStepState,
)

data class AgentRunProgress(
    val phase: String,
    val callsUsed: Int,
    val maxCalls: Int,
    val steps: List<AgentStepStatus>,
)

data class AgentStepTrace(
    val id: String,
    val title: String,
    val state: AgentStepState,
    val attempts: Int = 0,
    val summary: String = "",
    val error: String? = null,
    val durationMs: Long = 0L,
)

/** Virtual multi-file scratch workspace carried across sequential agent steps. */
data class AgentWorkspace(
    val files: Map<String, String> = emptyMap(),
) {
    fun withFile(name: String, content: String): AgentWorkspace {
        if (!isSafeFilename(name)) return this
        if (name !in files && files.size >= MAX_FILES) return this
        val (clamped, _) = PromptFormat.clamp(content, MAX_FILE_CHARS)
        val next = LinkedHashMap(files)
        next[name] = clamped
        return AgentWorkspace(next)
    }

    fun withFiles(updates: Map<String, String>): AgentWorkspace {
        var current = this
        for ((name, content) in updates) {
            current = current.withFile(name, content)
        }
        return current
    }

    fun manifestSummary(maxChars: Int = 1_400): String {
        if (files.isEmpty() || maxChars <= 0) return "(empty workspace)"
        val lines = ArrayList<String>(files.size)
        for ((name, content) in files) {
            val lineCount = content.count { it == '\n' } + if (content.isEmpty()) 0 else 1
            val preview = if (name.endsWith(".py")) {
                val defs = content.lineSequence()
                    .map { it.trimEnd() }
                    .filter { it.startsWith("def ") || it.startsWith("class ") }
                    .map { it.substringBefore(':').trim() }
                    .take(4)
                    .joinToString(", ")
                if (defs.isNotEmpty()) defs else firstNonBlankLine(content)
            } else {
                firstNonBlankLine(content)
            }
            val cleanPreview = preview.take(90)
            lines += if (cleanPreview.isNotEmpty()) {
                "- $name ($lineCount lines): $cleanPreview"
            } else {
                "- $name ($lineCount lines)"
            }
        }
        return PromptFormat.clamp(lines.joinToString("\n"), maxChars).first
    }

    companion object {
        const val MAX_FILES = 20
        const val MAX_FILE_CHARS = 65_536
        const val MAX_FILENAME_CHARS = 64

        fun isSafeFilename(name: String): Boolean =
            name.isNotEmpty() &&
                name.length <= MAX_FILENAME_CHARS &&
                '/' !in name &&
                '\\' !in name &&
                ".." !in name &&
                '\u0000' !in name &&
                !name.startsWith('.')

        private fun firstNonBlankLine(text: String): String =
            text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    }
}

data class OrchestratorConfig(
    val mode: NanoMode = NanoMode.FULL,
    val maxInferenceCalls: Int = 14,
    val maxPlanSteps: Int = 4,
    val maxRetriesPerStep: Int = 2,
    val maxStepSplits: Int = 1,
    val sandboxTimeoutMs: Long = 8_000L,
    val enableOutputScraper: Boolean = true,
    val enableSubStepsOnRepeatedFailure: Boolean = true,
    val stateCompactThresholdChars: Int = 2_400,
)

data class AgentCheckpoint(
    val conversationId: Long,
    val userGoal: String,
    val backgroundContext: String?,
    val mode: NanoMode,
    val steps: List<AgentPlanStep>,
    val nextStepIndex: Int,
    val traces: List<AgentStepTrace>,
    val verifiedNotes: List<String>,
    val compactedMemory: String?,
    val workspaceFiles: Map<String, String>,
    val splitsUsed: Int,
    val callsUsedSoFar: Int,
    val userImages: List<String> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
)

data class AgentRunOutcome(
    val finalText: String,
    val thoughts: String,
    val actionCards: List<ActionCard>,
    val completed: Boolean,
    val interruptedReason: String? = null,
    val checkpoint: AgentCheckpoint? = null,
    val callsUsed: Int = 0,
    val stepsPassed: Int = 0,
    val totalLeafSteps: Int = 0,
)

data class AgentLiveUpdate(
    val progress: AgentRunProgress,
    val streamedText: String = "",
    val thoughts: String = "",
    val actionCards: List<ActionCard> = emptyList(),
)
