package dev.nanochat.code.agent

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.Turn
import dev.nanochat.ai.WebSource
import dev.nanochat.code.subagents.SubagentRunStatus
import dev.nanochat.code.subagents.SubagentRunTrace
import dev.nanochat.code.workspace.FileChangesJson
import dev.nanochat.code.workspace.TurnChangeSnapshot
import org.json.JSONArray
import org.json.JSONObject

data class CodeRunnerConfig(
    val maxToolRounds: Int = 16,
    val maxPlanBookkeepingRounds: Int = 6,
    val maxSubagentDepth: Int = 1,
    val sandboxTimeoutMs: Long = 8_000L,
    val maxToolHistoryChars: Int = 6_000,
    val maxStepAttempts: Int = 3,
    val maxStepRetries: Int = 1,
    val enableVisualMiniAppQa: Boolean = true,
)

data class CodeTurnRequest(
    val conversationId: Long,
    val userMessage: String,
    val history: List<Turn>,
    val interactionMode: CodeInteractionMode,
    val modelMode: NanoMode,
    val thinking: Boolean,
    val reviewEdits: Boolean,
    val webSearchEnabled: Boolean = false,
    val urlFetchEnabled: Boolean = true,
    val braveApiKey: String = "",
    val systemPrompt: String? = null,
    val temperature: Float? = null,
    val maxOutputTokens: Int? = null,
    val approvedPlan: CodePlan? = null,
    val attachedDocNames: List<String> = emptyList(),
    val orchestrateApprovedPlan: Boolean = false,
)

data class CodeLiveUpdate(
    val text: String = "",
    val thoughts: String = "",
    val activity: String? = null,
    val activeSubagent: String? = null,
    val currentPlan: CodePlan? = null,
    val pendingApproval: PendingEditApproval? = null,
    val actionCards: List<ActionCard> = emptyList(),
    val sources: List<WebSource> = emptyList(),
    val searchQuery: String? = null,
)

data class CodeTurnOutcome(
    val text: String,
    val thoughts: String,
    val actionCards: List<ActionCard>,
    val sources: List<WebSource> = emptyList(),
    val searchQuery: String? = null,
    val subagentTraces: List<SubagentRunTrace> = emptyList(),
    val plan: CodePlan? = null,
    val snapshot: TurnChangeSnapshot? = null,
    val toolCallsCount: Int = 0,
    val subagentCallsCount: Int = 0,
    val qaScreenshotPath: String? = null,
)

data class RunSummarySubagent(
    val handle: String,
    val status: SubagentRunStatus,
    val durationMs: Long,
)

data class RunSummaryData(
    val planTitle: String,
    val completedSteps: Int,
    val totalSteps: Int,
    val failedSteps: Int,
    val snapshotId: String?,
    val fileCount: Int,
    val addedLines: Int,
    val removedLines: Int,
    val files: List<FileChangesJson.SummaryItem>,
    val subagents: List<RunSummarySubagent>,
    val elapsedMs: Long?,
    val tokPerSec: String?,
    val hasMiniApp: Boolean,
)

object RunSummaryJson {
    fun buildCard(
        plan: CodePlan?,
        snapshot: TurnChangeSnapshot?,
        subagentTraces: List<SubagentRunTrace>,
        hasMiniApp: Boolean,
        elapsedMs: Long? = null,
        tokPerSec: String? = null,
    ): ActionCard {
        val totalSteps = plan?.steps?.size ?: 0
        val completedSteps = plan?.steps?.count { it.status == CodePlanStep.STATUS_DONE } ?: 0
        val failedSteps = plan?.steps?.count { it.status == CodePlanStep.STATUS_FAILED } ?: 0
        val planTitle = plan?.title?.takeIf { it.isNotBlank() } ?: "Orchestrated run"

        val changes = snapshot?.changes.orEmpty()
        val totalAdded = changes.sumOf { it.addedLines }
        val totalRemoved = changes.sumOf { it.removedLines }
        val filesArr = JSONArray()
        for (c in changes) {
            filesArr.put(
                JSONObject()
                    .put("path", c.path)
                    .put("op", c.operation)
                    .put("added", c.addedLines)
                    .put("removed", c.removedLines),
            )
        }

        val subagentsArr = JSONArray()
        for (t in subagentTraces) {
            subagentsArr.put(
                JSONObject()
                    .put("handle", t.subagentHandle)
                    .put("status", t.status.name)
                    .put("duration_ms", t.durationMs),
            )
        }

        val params = buildMap {
            put("plan_title", planTitle)
            put("completed_steps", completedSteps.toString())
            put("total_steps", totalSteps.toString())
            put("failed_steps", failedSteps.toString())
            snapshot?.id?.let { put("snapshot_id", it) }
            put("file_count", changes.size.toString())
            put("added", totalAdded.toString())
            put("removed", totalRemoved.toString())
            put("files_json", filesArr.toString())
            put("subagents_json", subagentsArr.toString())
            put("has_mini_app", hasMiniApp.toString())
            if (elapsedMs != null && elapsedMs > 0L) {
                put("elapsed_ms", elapsedMs.toString())
            }
            if (!tokPerSec.isNullOrBlank()) {
                put("tok_per_sec", tokPerSec)
            }
        }

        return ActionCard(
            kind = dev.nanochat.ai.ActionCardKind.RUN_SUMMARY,
            title = planTitle,
            subtitle = if (failedSteps > 0) "$completedSteps/$totalSteps steps · $failedSteps failed" else "$completedSteps/$totalSteps steps",
            params = params,
        )
    }

    fun enrichTiming(
        cards: List<ActionCard>,
        elapsedMs: Long,
        tokPerSec: String?,
    ): List<ActionCard> = cards.map { card ->
        if (card.kind != dev.nanochat.ai.ActionCardKind.RUN_SUMMARY) {
            card
        } else {
            val updated = card.params.toMutableMap()
            if (elapsedMs > 0L) {
                updated["elapsed_ms"] = elapsedMs.toString()
            }
            if (!tokPerSec.isNullOrBlank()) {
                updated["tok_per_sec"] = tokPerSec
            }
            card.copy(params = updated)
        }
    }

    fun decodeFromCardParams(params: Map<String, String>): RunSummaryData? {
        val planTitle = params["plan_title"]?.takeIf { it.isNotBlank() } ?: return null
        val files = FileChangesJson.decodeSummaryItems(params["files_json"])
        val subagents = runCatching {
            val arr = JSONArray(params["subagents_json"].orEmpty())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val handle = obj.optString("handle", "").trim()
                    if (handle.isNotEmpty()) {
                        val status = runCatching {
                            SubagentRunStatus.valueOf(obj.optString("status", SubagentRunStatus.COMPLETED.name))
                        }.getOrDefault(SubagentRunStatus.COMPLETED)
                        add(
                            RunSummarySubagent(
                                handle = handle,
                                status = status,
                                durationMs = obj.optLong("duration_ms", 0L),
                            ),
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())

        return RunSummaryData(
            planTitle = planTitle,
            completedSteps = params["completed_steps"]?.toIntOrNull() ?: 0,
            totalSteps = params["total_steps"]?.toIntOrNull() ?: 0,
            failedSteps = params["failed_steps"]?.toIntOrNull() ?: 0,
            snapshotId = params["snapshot_id"]?.takeIf { it.isNotBlank() },
            fileCount = params["file_count"]?.toIntOrNull() ?: files.size,
            addedLines = params["added"]?.toIntOrNull() ?: files.sumOf { it.addedLines },
            removedLines = params["removed"]?.toIntOrNull() ?: files.sumOf { it.removedLines },
            files = files,
            subagents = subagents,
            elapsedMs = params["elapsed_ms"]?.toLongOrNull(),
            tokPerSec = params["tok_per_sec"]?.takeIf { it.isNotBlank() },
            hasMiniApp = params["has_mini_app"] == "true",
        )
    }
}
