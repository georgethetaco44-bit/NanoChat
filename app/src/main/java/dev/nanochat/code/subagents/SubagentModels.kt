package dev.nanochat.code.subagents

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

enum class SubagentPermissionTier(val label: String) {
    READ_ONLY("Read-only"),
    READ_WRITE("Read+Write"),
    FULL("Full");

    companion object {
        fun parse(raw: String?): SubagentPermissionTier =
            entries.firstOrNull { it.name == raw } ?: READ_ONLY
    }
}

enum class SubagentModelChoice(val label: String) {
    INHERIT("Inherit"),
    FAST("Fast"),
    FULL("Full");

    companion object {
        fun parse(raw: String?): SubagentModelChoice =
            entries.firstOrNull { it.name == raw } ?: INHERIT
    }
}

data class SubagentDefinition(
    val id: String,
    val handle: String,
    val displayName: String,
    val description: String,
    val instructions: String,
    val permissionTier: SubagentPermissionTier = SubagentPermissionTier.READ_ONLY,
    val modelChoice: SubagentModelChoice = SubagentModelChoice.INHERIT,
    val maxToolRounds: Int = 6,
    val builtIn: Boolean = false,
)

enum class SubagentRunStatus { RUNNING, COMPLETED, FAILED, CANCELLED }

data class ToolCallLogEntry(
    val toolName: String,
    val argsSummary: String,
    val resultSummary: String,
    val ok: Boolean,
    val durationMs: Long = 0L,
)

data class SubagentRunTrace(
    val runId: String,
    val subagentHandle: String,
    val displayName: String,
    val permissionTier: SubagentPermissionTier,
    val modelUsed: String,
    val task: String,
    val status: SubagentRunStatus,
    val durationMs: Long,
    val report: String,
    val thoughts: String = "",
    val toolCalls: List<ToolCallLogEntry> = emptyList(),
    val modifiedFiles: List<String> = emptyList(),
)

object SubagentHandleValidator {
    private val PATTERN = Regex("^[a-z][a-z0-9_-]{1,23}$")
    val RESERVED_HANDLES: Set<String> = setOf("explore", "coder", "reviewer", "miniapp", "all", "coordinator")

    fun normalize(raw: String): String =
        raw.trim().removePrefix("@").lowercase(Locale.ROOT)

    fun isValidFormat(handle: String): Boolean =
        PATTERN.matches(handle)

    fun isReservedBuiltIn(handle: String): Boolean =
        handle in RESERVED_HANDLES
}

val BUILT_IN_SUBAGENTS: List<SubagentDefinition> = listOf(
    SubagentDefinition(
        id = "builtin_explore",
        handle = "explore",
        displayName = "Explore",
        description = "Fast read-only codebase researcher that finds files, greps symbols, and reads exact lines.",
        instructions = "You are Explore, a read-only codebase researcher. Inspect files systematically using listFiles, findFiles, grepFiles, and readFile. Cite exact file paths, symbols, and line numbers cleanly. Never claim to have read or checked anything you did not inspect via tools.",
        permissionTier = SubagentPermissionTier.READ_ONLY,
        modelChoice = SubagentModelChoice.FAST,
        maxToolRounds = 6,
        builtIn = true,
    ),
    SubagentDefinition(
        id = "builtin_coder",
        handle = "coder",
        displayName = "Coder",
        description = "Focused implementation and refactoring specialist with file edit and Python sandbox execution permissions.",
        instructions = "You are Coder, a focused software engineer. Read existing files before changing them, make clean minimal edits with editFile or writeFile, and verify changes with runPython when applicable. Report exact changed files and verified test outputs.",
        permissionTier = SubagentPermissionTier.FULL,
        modelChoice = SubagentModelChoice.FULL,
        maxToolRounds = 8,
        builtIn = true,
    ),
    SubagentDefinition(
        id = "builtin_reviewer",
        handle = "reviewer",
        displayName = "Reviewer",
        description = "Read-only code and logic reviewer checking bugs, edge cases, security issues, and regressions.",
        instructions = "You are Reviewer, an independent read-only code reviewer. Read all relevant files thoroughly, check edge cases, error handling, invariants, and test coverage. Prioritize concrete bugs and missing tests with file paths and line numbers.",
        permissionTier = SubagentPermissionTier.READ_ONLY,
        modelChoice = SubagentModelChoice.FULL,
        maxToolRounds = 5,
        builtIn = true,
    ),
    SubagentDefinition(
        id = "builtin_miniapp",
        handle = "miniapp",
        displayName = "MiniAppBuilder",
        description = "Builds and repairs offline HTML/CSS/JS NanoKit mini-apps with automatic headless WebView verification.",
        instructions = "You build and repair self-contained offline HTML/CSS/JS NanoKit mini-apps stored as .html files in the workspace. Produce clean <!DOCTYPE html> apps using NanoKit runtime helpers, zero external URLs, and verified interactivity.",
        permissionTier = SubagentPermissionTier.FULL,
        modelChoice = SubagentModelChoice.FULL,
        maxToolRounds = 4,
        builtIn = true,
    ),
)

object SubagentRunTraceJson {
    fun encodeToCardParams(trace: SubagentRunTrace): Map<String, String> = mapOf(
        "run_id" to trace.runId,
        "handle" to trace.subagentHandle,
        "display_name" to trace.displayName,
        "tier" to trace.permissionTier.name,
        "model" to trace.modelUsed,
        "task" to trace.task,
        "status" to trace.status.name,
        "duration_ms" to trace.durationMs.toString(),
        "report" to trace.report,
        "thoughts" to trace.thoughts,
        "tool_count" to trace.toolCalls.size.toString(),
        "tool_calls_json" to encodeToolCalls(trace.toolCalls),
        "modified_files_json" to JSONArray(trace.modifiedFiles).toString(),
    )

    fun decodeFromCardParams(params: Map<String, String>): SubagentRunTrace? {
        val handle = params["handle"]?.takeIf { it.isNotBlank() } ?: return null
        val toolCalls = decodeToolCalls(params["tool_calls_json"])
        val modified = runCatching {
            val arr = JSONArray(params["modified_files_json"].orEmpty())
            List(arr.length()) { arr.optString(it, "") }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
        return SubagentRunTrace(
            runId = params["run_id"].orEmpty(),
            subagentHandle = handle,
            displayName = params["display_name"] ?: handle,
            permissionTier = SubagentPermissionTier.parse(params["tier"]),
            modelUsed = params["model"].orEmpty(),
            task = params["task"].orEmpty(),
            status = runCatching { SubagentRunStatus.valueOf(params["status"].orEmpty()) }
                .getOrDefault(SubagentRunStatus.COMPLETED),
            durationMs = params["duration_ms"]?.toLongOrNull() ?: 0L,
            report = params["report"].orEmpty(),
            thoughts = params["thoughts"].orEmpty(),
            toolCalls = toolCalls,
            modifiedFiles = modified,
        )
    }

    private fun encodeToolCalls(calls: List<ToolCallLogEntry>): String {
        val arr = JSONArray()
        for (c in calls) {
            arr.put(
                JSONObject()
                    .put("tool", c.toolName)
                    .put("args", c.argsSummary)
                    .put("result", c.resultSummary)
                    .put("ok", c.ok)
                    .put("ms", c.durationMs),
            )
        }
        return arr.toString()
    }

    private fun decodeToolCalls(json: String?): List<ToolCallLogEntry> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val tool = obj.optString("tool", "").trim()
                    if (tool.isNotEmpty()) {
                        add(
                            ToolCallLogEntry(
                                toolName = tool,
                                argsSummary = obj.optString("args", ""),
                                resultSummary = obj.optString("result", ""),
                                ok = obj.optBoolean("ok", true),
                                durationMs = obj.optLong("ms", 0L),
                            ),
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }
}
