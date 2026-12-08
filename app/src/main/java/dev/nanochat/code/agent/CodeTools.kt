package dev.nanochat.code.agent

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.embeddings.EmbeddingIndexStore
import dev.nanochat.ai.embeddings.SemanticRetriever
import dev.nanochat.ai.embeddings.TextEmbedder
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.miniapp.MiniAppValidationResult
import dev.nanochat.ai.miniapp.SvgSanitizer
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.sandbox.OutputScraper
import dev.nanochat.ai.sandbox.ScrapedOutput
import dev.nanochat.ai.search.WebSearch
import dev.nanochat.ai.tools.FetchUrlTool
import dev.nanochat.ai.tools.NanoTool
import dev.nanochat.ai.tools.ToolOutput
import dev.nanochat.ai.tools.ToolRegistry
import dev.nanochat.ai.tools.WebSearchTool
import dev.nanochat.ai.tools.boolArg
import dev.nanochat.ai.tools.intArg
import dev.nanochat.ai.tools.listArg
import dev.nanochat.ai.tools.stringArg
import dev.nanochat.code.subagents.SubagentDefinition
import dev.nanochat.code.subagents.SubagentHandleValidator
import dev.nanochat.code.subagents.SubagentModelChoice
import dev.nanochat.code.subagents.SubagentPermissionTier
import dev.nanochat.code.subagents.SubagentRunStatus
import dev.nanochat.code.subagents.SubagentRunTrace
import dev.nanochat.code.subagents.SubagentStore
import dev.nanochat.code.workspace.CodePathPolicy
import dev.nanochat.code.workspace.CodeWorkspaceBackend
import dev.nanochat.code.workspace.FileChangeSnapshot
import dev.nanochat.code.workspace.computeUnifiedDiff
import dev.nanochat.code.workspace.countDiffStats
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException

/**
 * Tracks the initial pre-turn content and latest post-edit content for every workspace path
 * touched in a single turn so multi-edit turns produce one clean [FileChangeSnapshot] per file.
 */
class TurnMutationTracker {
    private data class TrackedFile(
        val beforeContent: String?,
        var afterContent: String?,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, TrackedFile>()

    fun recordChange(path: String, beforeIfFirst: String?, after: String?) {
        synchronized(lock) {
            val existing = entries[path]
            if (existing == null) {
                entries[path] = TrackedFile(beforeContent = beforeIfFirst, afterContent = after)
            } else {
                existing.afterContent = after
            }
        }
    }

    fun touchedPaths(): List<String> = synchronized(lock) { entries.keys.toList() }

    fun buildSnapshots(): List<FileChangeSnapshot> {
        val copy = synchronized(lock) {
            entries.entries.map { (k, v) -> k to (v.beforeContent to v.afterContent) }
        }
        return buildList {
            for ((path, pair) in copy) {
                val (before, after) = pair
                if (before == after) continue
                val op = when {
                    before == null && after != null -> FileChangeSnapshot.OP_CREATE
                    before != null && after == null -> FileChangeSnapshot.OP_DELETE
                    else -> FileChangeSnapshot.OP_EDIT
                }
                val (added, removed) = countDiffStats(before, after)
                val diff = computeUnifiedDiff(path = path, before = before, after = after)
                add(
                    FileChangeSnapshot(
                        path = path,
                        operation = op,
                        beforeContent = before,
                        afterContent = after,
                        addedLines = added,
                        removedLines = removed,
                        diff = diff,
                    ),
                )
            }
        }
    }
}

/**
 * Coordinates per-turn user approval of file edits when Review Edits mode is active.
 */
class TurnApprovalController(
    val reviewEdits: Boolean,
    private val approvalHandler: EditApprovalHandler? = null,
    private val onPendingApproval: (suspend (PendingEditApproval?) -> Unit)? = null,
) {
    @Volatile
    private var approveAllForTurn: Boolean = false

    suspend fun requestApprovalIfNeeded(
        path: String,
        operation: String,
        before: String?,
        after: String?,
        summary: String,
    ): Boolean {
        if (!reviewEdits || approvalHandler == null || approveAllForTurn) return true
        val diff = computeUnifiedDiff(path = path, before = before, after = after)
        val pending = PendingEditApproval(
            requestId = UUID.randomUUID().toString(),
            path = path,
            operation = operation,
            diff = diff,
            summary = summary,
        )
        onPendingApproval?.invoke(pending)
        val decision = try {
            approvalHandler.requestApproval(pending)
        } finally {
            onPendingApproval?.invoke(null)
        }
        return when (decision) {
            EditApprovalDecision.APPROVE -> true
            EditApprovalDecision.APPROVE_ALL_TURN -> {
                approveAllForTurn = true
                true
            }
            EditApprovalDecision.REJECT -> false
        }
    }
}

/** Mutable holder for the active [CodePlan] across tool calls within a turn. */
class MutablePlanHolder(
    initialPlan: CodePlan? = null,
    private val onPlanChanged: (suspend (CodePlan) -> Unit)? = null,
) {
    @Volatile
    var currentPlan: CodePlan? = initialPlan
        private set

    @Volatile
    var wasCreated: Boolean = false
        private set

    @Volatile
    var wasUpdated: Boolean = false
        private set

    suspend fun setPlan(plan: CodePlan) {
        currentPlan = plan
        wasCreated = true
        wasUpdated = true
        onPlanChanged?.invoke(plan)
    }

    suspend fun updateStep(stepId: String, status: String, note: String?): Pair<CodePlan, CodePlanStep>? {
        val plan = currentPlan ?: return null
        val needle = stepId.trim()
        val matchIdx = plan.steps.indexOfFirst { it.id.equals(needle, ignoreCase = true) }
            .takeIf { it >= 0 }
            ?: needle.toIntOrNull()?.let { oneBased ->
                val idx = oneBased - 1
                if (idx in plan.steps.indices) idx else null
            }
            ?: plan.steps.indexOfFirst { it.title.equals(needle, ignoreCase = true) }
                .takeIf { it >= 0 }
            ?: return null

        val updatedSteps = plan.steps.toMutableList()
        val oldStep = updatedSteps[matchIdx]
        val newStep = oldStep.copy(
            status = status,
            note = note?.trim() ?: oldStep.note,
        )
        updatedSteps[matchIdx] = newStep
        val updatedPlan = plan.copy(steps = updatedSteps)
        currentPlan = updatedPlan
        wasUpdated = true
        onPlanChanged?.invoke(updatedPlan)
        return updatedPlan to newStep
    }
}

/** Result returned from running a subagent via `invokeSubagent`. */
data class SubagentInvocationOutcome(
    val trace: SubagentRunTrace,
    val actionCards: List<ActionCard> = emptyList(),
    val sources: List<WebSource> = emptyList(),
    val searchQuery: String? = null,
    val latestMiniAppPath: String? = null,
    val latestMiniAppCheck: MiniAppRuntimeCheckResult? = null,
)

/** Factory and implementations for all Code Mode [NanoTool]s. */
object CodeTools {
    const val TOOL_LIST_FILES = "listFiles"
    const val TOOL_FIND_FILES = "findFiles"
    const val TOOL_GREP_FILES = "grepFiles"
    const val TOOL_READ_FILE = "readFile"
    const val TOOL_SEARCH_CODE_SEMANTIC = "searchCodeSemantic"
    const val TOOL_WRITE_FILE = "writeFile"
    const val TOOL_EDIT_FILE = "editFile"
    const val TOOL_DELETE_FILE = "deleteFile"
    const val TOOL_RUN_PYTHON = "runPython"
    const val TOOL_VERIFY_MINI_APP = "verifyMiniApp"
    const val TOOL_SUBMIT_PLAN = "submitPlan"
    const val TOOL_UPDATE_PLAN_STEP = "updatePlanStep"
    const val TOOL_DEFINE_SUBAGENT = "defineSubagent"
    const val TOOL_INVOKE_SUBAGENT = "invokeSubagent"

    const val MAX_PYTHON_CODE_CHARS = 16_000
    private const val MAX_READ_CHARS = 12_000
    private const val MAX_CARD_PARAM_CHARS = 4_000
    private const val MAX_ERROR_FIELD_CHARS = 800
    private const val MINI_APP_ACTION_REQUIRED =
        "Verification FAILED. Do NOT report success — fix every error or delegate to @miniapp."

    /**
     * Builds the top-level tool registry for [mode], enforcing strict read-only boundaries
     * for [CodeInteractionMode.ASK] and [CodeInteractionMode.PLAN].
     */
    fun buildToolsForMode(
        mode: CodeInteractionMode,
        backend: CodeWorkspaceBackend,
        mutationTracker: TurnMutationTracker,
        approvalController: TurnApprovalController,
        subagentStore: SubagentStore,
        planHolder: MutablePlanHolder,
        sandbox: CodeSandbox? = null,
        miniAppVerifier: MiniAppRuntimeVerifier? = null,
        embeddingClient: TextEmbedder? = null,
        embeddingIndex: EmbeddingIndexStore? = null,
        webSearch: WebSearch? = null,
        urlFetchEnabled: Boolean = false,
        sandboxTimeoutMs: Long = CodeExecutionRequest.DEFAULT_TIMEOUT_MS,
        outputScraper: OutputScraper = OutputScraper(),
        onInvokeSubagent: (suspend (SubagentDefinition, String) -> SubagentInvocationOutcome)? = null,
    ): ToolRegistry {
        val tools = mutableListOf<NanoTool>()

        // Read-only workspace tools available in all modes
        tools += ListFilesTool(backend)
        tools += FindFilesTool(backend)
        tools += GrepFilesTool(backend)
        tools += ReadFileTool(backend)
        if (embeddingClient != null) {
            tools += SearchCodeSemanticTool(backend, embeddingClient, embeddingIndex)
        }

        // Optional web/docs tools
        if (webSearch != null) {
            tools += WebSearchTool(webSearch)
        }
        if (urlFetchEnabled) {
            tools += FetchUrlTool()
        }

        when (mode) {
            CodeInteractionMode.ASK -> {
                if (onInvokeSubagent != null) {
                    tools += InvokeSubagentTool(
                        subagentStore = subagentStore,
                        readOnlyOnly = true,
                        modeLabel = mode.label,
                        onInvoke = onInvokeSubagent,
                    )
                }
            }
            CodeInteractionMode.PLAN -> {
                tools += SubmitPlanTool(planHolder)
                tools += DefineSubagentTool(subagentStore)
                if (onInvokeSubagent != null) {
                    tools += InvokeSubagentTool(
                        subagentStore = subagentStore,
                        readOnlyOnly = true,
                        modeLabel = mode.label,
                        onInvoke = onInvokeSubagent,
                    )
                }
            }
            CodeInteractionMode.CODE -> {
                tools += WriteFileTool(backend, mutationTracker, approvalController, miniAppVerifier)
                tools += EditFileTool(backend, mutationTracker, approvalController, miniAppVerifier)
                tools += DeleteFileTool(backend, mutationTracker, approvalController)
                if (sandbox != null) {
                    tools += RunPythonWorkspaceTool(
                        backend = backend,
                        sandbox = sandbox,
                        mutationTracker = mutationTracker,
                        approvalController = approvalController,
                        miniAppVerifier = miniAppVerifier,
                        outputScraper = outputScraper,
                        timeoutMs = sandboxTimeoutMs,
                    )
                }
                tools += VerifyMiniAppTool(backend, miniAppVerifier)
                tools += SubmitPlanTool(planHolder)
                tools += UpdatePlanStepTool(planHolder)
                tools += DefineSubagentTool(subagentStore)
                if (onInvokeSubagent != null) {
                    tools += InvokeSubagentTool(
                        subagentStore = subagentStore,
                        readOnlyOnly = false,
                        modeLabel = mode.label,
                        onInvoke = onInvokeSubagent,
                    )
                }
            }
        }

        return ToolRegistry(tools)
    }

    /**
     * Builds the tool registry for a subagent according to its [tier].
     * Never includes `invokeSubagent` to enforce `maxSubagentDepth = 1`.
     */
    fun buildToolsForSubagent(
        tier: SubagentPermissionTier,
        backend: CodeWorkspaceBackend,
        mutationTracker: TurnMutationTracker,
        approvalController: TurnApprovalController,
        sandbox: CodeSandbox? = null,
        miniAppVerifier: MiniAppRuntimeVerifier? = null,
        embeddingClient: TextEmbedder? = null,
        embeddingIndex: EmbeddingIndexStore? = null,
        webSearch: WebSearch? = null,
        urlFetchEnabled: Boolean = false,
        sandboxTimeoutMs: Long = CodeExecutionRequest.DEFAULT_TIMEOUT_MS,
        outputScraper: OutputScraper = OutputScraper(),
    ): ToolRegistry {
        val tools = mutableListOf<NanoTool>()

        tools += ListFilesTool(backend)
        tools += FindFilesTool(backend)
        tools += GrepFilesTool(backend)
        tools += ReadFileTool(backend)
        if (embeddingClient != null) {
            tools += SearchCodeSemanticTool(backend, embeddingClient, embeddingIndex)
        }
        if (webSearch != null) {
            tools += WebSearchTool(webSearch)
        }
        if (urlFetchEnabled) {
            tools += FetchUrlTool()
        }

        if (tier == SubagentPermissionTier.READ_WRITE || tier == SubagentPermissionTier.FULL) {
            tools += WriteFileTool(backend, mutationTracker, approvalController, miniAppVerifier)
            tools += EditFileTool(backend, mutationTracker, approvalController, miniAppVerifier)
            tools += DeleteFileTool(backend, mutationTracker, approvalController)
        }
        if (tier == SubagentPermissionTier.FULL) {
            if (sandbox != null) {
                tools += RunPythonWorkspaceTool(
                    backend = backend,
                    sandbox = sandbox,
                    mutationTracker = mutationTracker,
                    approvalController = approvalController,
                    miniAppVerifier = miniAppVerifier,
                    outputScraper = outputScraper,
                    timeoutMs = sandboxTimeoutMs,
                )
            }
            tools += VerifyMiniAppTool(backend, miniAppVerifier)
        }

        return ToolRegistry(tools)
    }

    internal data class MiniAppHookResult(
        val fields: Map<String, Any>,
        val card: ActionCard?,
    )

    private data class MiniAppEvaluation(
        val validation: MiniAppValidationResult,
        val runtimeCheck: MiniAppRuntimeCheckResult?,
        val runtimeTested: Boolean,
        val blankCanvas: Boolean,
        val uiErrors: List<String>,
        val overflowBad: Boolean,
        val restartFailed: Boolean,
        val touchIssues: List<String>,
        val runtimePassed: Boolean,
        val allWarnings: List<String>,
        val card: ActionCard?,
    )

    private suspend fun evaluateMiniApp(
        path: String,
        content: String,
        miniAppVerifier: MiniAppRuntimeVerifier?,
    ): MiniAppEvaluation {
        val validation = MiniAppHtml.validate(content, fallbackTitle = path)
        val runtimeCheck: MiniAppRuntimeCheckResult? = if (validation.ok && miniAppVerifier != null) {
            miniAppVerifier.verify(validation.html)
        } else {
            null
        }
        val runtimeTested = runtimeCheck != null && !runtimeCheck.skipped
        val blankCanvas = runtimeCheck != null &&
            !runtimeCheck.skipped &&
            runtimeCheck.canvasCount > 0 &&
            runtimeCheck.canvasUniqueColors in 0..1
        val uiErrors = runtimeCheck?.warnings
            ?.filter { it.startsWith("UI displayed runtime error text") }
            .orEmpty()
        val overflowBad = (runtimeCheck?.canvasOverflowPx ?: 0) > 12 || (runtimeCheck?.horizontalOverflowPx ?: 0) > 12
        val restartFailed = runtimeCheck?.restartOk == false
        val touchIssues = runtimeCheck?.touchControlIssues.orEmpty()
        val runtimePassed = runtimeCheck != null &&
            runtimeCheck.ok &&
            runtimeCheck.jsErrors.isEmpty() &&
            !blankCanvas &&
            uiErrors.isEmpty() &&
            !overflowBad &&
            !restartFailed &&
            touchIssues.isEmpty()
        val allWarnings = buildList {
            addAll(validation.warnings)
            if (runtimeCheck != null) {
                addAll(runtimeCheck.warnings)
            }
        }
        val card = if (validation.ok && validation.html.isNotBlank()) {
            ActionCard(
                kind = ActionCardKind.MINI_APP,
                title = validation.title,
                subtitle = "Interactive mini-app · offline",
                params = mapOf(
                    "html" to PromptFormat.clamp(validation.html, MiniAppHtml.MAX_HTML_CHARS).first,
                    "filename" to path,
                    "title" to validation.title,
                    "verified" to (runtimeCheck != null && runtimePassed).toString(),
                ),
            )
        } else {
            null
        }
        return MiniAppEvaluation(
            validation = validation,
            runtimeCheck = runtimeCheck,
            runtimeTested = runtimeTested,
            blankCanvas = blankCanvas,
            uiErrors = uiErrors,
            overflowBad = overflowBad,
            restartFailed = restartFailed,
            touchIssues = touchIssues,
            runtimePassed = runtimePassed,
            allWarnings = allWarnings,
            card = card,
        )
    }

    internal suspend fun verifyHtmlMiniApp(
        path: String,
        content: String,
        miniAppVerifier: MiniAppRuntimeVerifier?,
    ): MiniAppHookResult {
        val eval = evaluateMiniApp(path, content, miniAppVerifier)
        val validation = eval.validation
        val runtimeCheck = eval.runtimeCheck

        val fields = buildMap<String, Any> {
            put("mini_app_static_ok", validation.ok)
            put("mini_app_runtime_tested", eval.runtimeTested)
            put("mini_app_runtime_ok", eval.runtimePassed)
            put("mini_app_title", validation.title)
            if (validation.errors.isNotEmpty()) {
                put("mini_app_errors", validation.errors)
            }
            if (runtimeCheck != null) {
                put("mini_app_runtime_skipped", runtimeCheck.skipped)
                if (runtimeCheck.jsErrors.isNotEmpty()) {
                    put("mini_app_js_errors", runtimeCheck.jsErrors)
                }
                if (eval.blankCanvas) {
                    put("mini_app_blank_canvas", true)
                }
                if (eval.uiErrors.isNotEmpty()) {
                    put("mini_app_ui_errors", eval.uiErrors)
                }
                put("mini_app_canvas_overflow_px", runtimeCheck.canvasOverflowPx)
                put("mini_app_controls_tested", runtimeCheck.controlsTested)
                put("mini_app_control_responsive", runtimeCheck.controlResponsive)
                if (eval.touchIssues.isNotEmpty()) {
                    put("mini_app_touch_issues", eval.touchIssues)
                }
                runtimeCheck.restartOk?.let { put("mini_app_restart_ok", it) }
            }
            if (eval.allWarnings.isNotEmpty()) {
                put("mini_app_warnings", eval.allWarnings)
            }
            if (!validation.ok || (runtimeCheck != null && !eval.runtimePassed)) {
                put("action_required", MINI_APP_ACTION_REQUIRED)
            }
        }

        return MiniAppHookResult(fields = fields, card = eval.card)
    }

    internal fun buildCodeRunCard(
        code: String,
        execResult: CodeExecutionResult,
        scraped: ScrapedOutput,
    ): ActionCard {
        val title = when {
            execResult.timedOut -> "Python timed out"
            execResult.ok -> "Python \u00b7 ${execResult.durationMs} ms"
            else -> "Python error \u00b7 ${execResult.durationMs} ms"
        }
        val previewSource = when {
            !execResult.error.isNullOrBlank() -> execResult.error
            scraped.text.isNotBlank() -> scraped.text
            else -> code
        }
        val subtitle = previewSource
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
            .take(120)

        val params = buildMap<String, String> {
            put("code", PromptFormat.clamp(code, MAX_CARD_PARAM_CHARS).first)
            if (scraped.text.isNotBlank()) {
                put("output", PromptFormat.clamp(scraped.text, MAX_CARD_PARAM_CHARS).first)
            }
            if (!execResult.error.isNullOrBlank()) {
                put("error", PromptFormat.clamp(execResult.error, MAX_CARD_PARAM_CHARS).first)
            }
            put("ok", execResult.ok.toString())
            put("duration_ms", execResult.durationMs.toString())
            if (scraped.scrapedByModel) put("distilled", "true")
        }

        return ActionCard(
            kind = ActionCardKind.CODE_RUN,
            title = title,
            subtitle = subtitle,
            params = params,
        )
    }

    internal fun buildSvgCardIfValid(path: String, content: String): ActionCard? {
        val sanitized = SvgSanitizer.sanitize(content, SvgSanitizer.titleFromFilename(path))
        if (!sanitized.ok) return null
        return ActionCard(
            kind = ActionCardKind.SVG_CHART,
            title = sanitized.title,
            subtitle = "$path · offline SVG",
            params = mapOf(
                "svg" to sanitized.svg,
                "filename" to path,
                "title" to sanitized.title,
            ),
        )
    }

    internal fun buildPlanCard(plan: CodePlan): ActionCard {
        val doneCount = plan.steps.count { it.status == CodePlanStep.STATUS_DONE }
        val subtitle = if (doneCount > 0) {
            "$doneCount/${plan.steps.size} steps done"
        } else {
            "${plan.steps.size} steps"
        }
        return ActionCard(
            kind = ActionCardKind.CODE_PLAN,
            title = plan.title,
            subtitle = subtitle,
            params = CodePlanJson.encodeToCardParams(plan),
        )
    }

    internal fun isHtmlPath(path: String): Boolean =
        path.endsWith(".html", ignoreCase = true) || path.endsWith(".htm", ignoreCase = true)

    private fun validateWritablePath(raw: String?): Pair<String?, String?> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null to "Missing required parameter 'path'."
        val normalized = CodePathPolicy.normalizeRelativePath(trimmed, allowHidden = false)
            ?: return null to "Invalid workspace path '$trimmed'. Use a relative path without '..' or hidden dot-segments."
        if (CodePathPolicy.hasIgnoredSegment(normalized)) {
            return null to "Refusing to modify path inside an ignored directory: '$normalized'."
        }
        return normalized to null
    }

    private fun validateReadablePath(raw: String?): Pair<String?, String?> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null to "Missing required parameter 'path'."
        val normalized = CodePathPolicy.normalizeRelativePath(trimmed, allowHidden = true)
            ?: return null to "Invalid workspace path '$trimmed'."
        return normalized to null
    }

    private fun Map<String, FunctionArgValue>.stringArgAlias(vararg keys: String): String? {
        for (k in keys) {
            stringArg(k)?.let { return it }
        }
        return null
    }

    private fun Map<String, FunctionArgValue>.intArgAlias(vararg keys: String): Int? {
        for (k in keys) {
            intArg(k)?.let { return it }
        }
        return null
    }

    private fun Map<String, FunctionArgValue>.boolArgAlias(vararg keys: String): Boolean? {
        for (k in keys) {
            boolArg(k)?.let { return it }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Read-only Workspace Tools
    // -------------------------------------------------------------------------

    private class ListFilesTool(
        private val backend: CodeWorkspaceBackend,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_LIST_FILES,
            "List files in the active workspace, optionally filtered by a directory prefix.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "prefix" to FunctionSchema(FunctionType.STRING, "Optional relative directory prefix, e.g. 'src'."),
                    "maxEntries" to FunctionSchema(FunctionType.INTEGER, "Maximum entries to return (default 100)."),
                ),
                emptyList(),
            ),
        )

        override val guidanceLine = "Use $TOOL_LIST_FILES to inspect workspace directory structure."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val prefix = args.stringArg("prefix")?.trim().orEmpty()
            return if (prefix.isNotEmpty()) "Listing $prefix" else "Listing workspace files"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val rawPrefix = args.stringArg("prefix")?.trim().orEmpty()
            val prefix = CodePathPolicy.normalizePrefix(rawPrefix)
                ?: return ToolOutput(mapOf("ok" to false, "error" to "Invalid prefix '$rawPrefix'."))
            val maxEntries = (args.intArgAlias("maxEntries", "max_entries") ?: 100).coerceIn(1, 200)
            val entries = backend.listFiles(prefix = prefix, maxEntries = maxEntries)
            return ToolOutput(
                mapOf(
                    "ok" to true,
                    "prefix" to prefix,
                    "count" to entries.size,
                    "files" to entries.map { e ->
                        mapOf(
                            "path" to e.path,
                            "is_dir" to e.isDirectory,
                            "size_bytes" to e.sizeBytes,
                        )
                    },
                ),
            )
        }
    }

    private class FindFilesTool(
        private val backend: CodeWorkspaceBackend,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_FIND_FILES,
            "Find workspace files matching a glob pattern like '*.py', '**/*.kt', or '*test*'.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "pattern" to FunctionSchema(FunctionType.STRING, "Glob pattern to match file paths."),
                    "maxMatches" to FunctionSchema(FunctionType.INTEGER, "Maximum matching paths (default 40)."),
                ),
                listOf("pattern"),
            ),
        )

        override val guidanceLine = "Use $TOOL_FIND_FILES to locate files by glob pattern."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val p = args.stringArg("pattern")?.trim().orEmpty()
            return if (p.isNotEmpty()) "Finding $p" else "Finding files"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val pattern = args.stringArg("pattern")?.trim()
            if (pattern.isNullOrEmpty()) {
                return ToolOutput(mapOf("ok" to false, "error" to "Missing required parameter 'pattern'."))
            }
            val maxMatches = (args.intArgAlias("maxMatches", "max_matches") ?: 40).coerceIn(1, 100)
            val matches = backend.findFiles(pattern = pattern, maxMatches = maxMatches)
            return ToolOutput(
                mapOf(
                    "ok" to true,
                    "pattern" to pattern,
                    "count" to matches.size,
                    "matches" to matches,
                ),
            )
        }
    }

    private class GrepFilesTool(
        private val backend: CodeWorkspaceBackend,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_GREP_FILES,
            "Search text across workspace files and return matching file paths, line numbers, and lines.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "query" to FunctionSchema(FunctionType.STRING, "Substring or regex pattern to search for."),
                    "pathPrefix" to FunctionSchema(FunctionType.STRING, "Optional relative directory prefix."),
                    "isRegex" to FunctionSchema(FunctionType.BOOLEAN, "Interpret query as a regular expression."),
                    "maxMatches" to FunctionSchema(FunctionType.INTEGER, "Maximum matches to return (default 30)."),
                ),
                listOf("query"),
            ),
        )

        override val guidanceLine = "Use $TOOL_GREP_FILES to find symbols, definitions, or text across files."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val q = args.stringArg("query")?.trim().orEmpty()
            return if (q.isNotEmpty()) "Searching for \u201c${q.take(28)}\u201d" else "Searching workspace"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val query = args.stringArg("query")?.trim()
            if (query.isNullOrEmpty()) {
                return ToolOutput(mapOf("ok" to false, "error" to "Missing required parameter 'query'."))
            }
            val rawPrefix = args.stringArgAlias("pathPrefix", "path_prefix")?.trim().orEmpty()
            val prefix = CodePathPolicy.normalizePrefix(rawPrefix)
                ?: return ToolOutput(mapOf("ok" to false, "error" to "Invalid pathPrefix '$rawPrefix'."))
            val isRegex = args.boolArgAlias("isRegex", "is_regex") ?: false
            val maxMatches = (args.intArgAlias("maxMatches", "max_matches") ?: 30).coerceIn(1, 80)

            val matches = try {
                backend.grepFiles(
                    query = query,
                    pathPrefix = prefix,
                    isRegex = isRegex,
                    maxMatches = maxMatches,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return ToolOutput(mapOf("ok" to false, "error" to (e.message ?: "Search failed.")))
            }

            return ToolOutput(
                mapOf(
                    "ok" to true,
                    "query" to query,
                    "count" to matches.size,
                    "matches" to matches.map { m ->
                        mapOf(
                            "path" to m.path,
                            "line" to m.lineNumber,
                            "text" to m.lineText.take(240),
                        )
                    },
                ),
            )
        }
    }

    private class ReadFileTool(
        private val backend: CodeWorkspaceBackend,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_READ_FILE,
            "Read a text file from the workspace with 1-based line numbers. Optionally pass startLine and endLine.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "path" to FunctionSchema(FunctionType.STRING, "Workspace-relative path to read."),
                    "startLine" to FunctionSchema(FunctionType.INTEGER, "Optional 1-based starting line number."),
                    "endLine" to FunctionSchema(FunctionType.INTEGER, "Optional 1-based ending line number (inclusive)."),
                ),
                listOf("path"),
            ),
        )

        override val guidanceLine = "Use $TOOL_READ_FILE to read exact file contents before analyzing or editing."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val p = args.stringArg("path")?.trim().orEmpty()
            return if (p.isNotEmpty()) "Reading $p" else "Reading file"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val (path, pathErr) = validateReadablePath(args.stringArg("path"))
            if (path == null) {
                return ToolOutput(mapOf("ok" to false, "error" to (pathErr ?: "Invalid path.")))
            }
            val content = backend.readFile(path)
                ?: return ToolOutput(mapOf("ok" to false, "error" to "File not found: $path"))

            val lines = content.split('\n')
            val totalLines = lines.size
            val reqStart = (args.intArgAlias("startLine", "start_line") ?: 1).coerceIn(1, totalLines.coerceAtLeast(1))
            val reqEnd = (args.intArgAlias("endLine", "end_line") ?: totalLines).coerceIn(reqStart, totalLines.coerceAtLeast(1))

            val numbered = buildString {
                for (ln in reqStart..reqEnd) {
                    if (isNotEmpty()) append('\n')
                    append(ln).append(": ").append(lines[ln - 1])
                }
            }
            val (clamped, truncated) = PromptFormat.clamp(numbered, MAX_READ_CHARS)
            return ToolOutput(
                buildMap {
                    put("ok", true)
                    put("path", path)
                    put("total_lines", totalLines)
                    put("start_line", reqStart)
                    put("end_line", reqEnd)
                    put("content", clamped)
                    if (truncated) put("truncated", true)
                },
            )
        }
    }

    private class SearchCodeSemanticTool(
        private val backend: CodeWorkspaceBackend,
        private val embedder: TextEmbedder,
        private val index: EmbeddingIndexStore?,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_SEARCH_CODE_SEMANTIC,
            "Semantically search workspace code using on-device embeddings to find conceptually related code snippets.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "query" to FunctionSchema(FunctionType.STRING, "Natural-language description of the logic to find."),
                    "maxResults" to FunctionSchema(FunctionType.INTEGER, "Maximum matching snippets (default 5)."),
                ),
                listOf("query"),
            ),
        )

        override val guidanceLine = "Use $TOOL_SEARCH_CODE_SEMANTIC for conceptual code lookups when exact symbol names are unknown."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Semantic code search"

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val query = args.stringArg("query")?.trim()
            if (query.isNullOrEmpty()) {
                return ToolOutput(mapOf("ok" to false, "error" to "Missing required parameter 'query'."))
            }
            if (!embedder.isReady()) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "On-device semantic embeddings are unavailable. Use $TOOL_GREP_FILES or $TOOL_FIND_FILES instead.",
                    ),
                )
            }
            val queryVec = embedder.embedQuery(query)
                ?: return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "Could not compute query embedding. Use $TOOL_GREP_FILES instead.",
                    ),
                )

            val maxResults = (args.intArgAlias("maxResults", "max_results") ?: 5).coerceIn(1, 10)
            val files = backend.readAllTextFiles(maxFiles = 40, maxFileChars = 32_768)
            if (files.isEmpty()) {
                return ToolOutput(mapOf("ok" to true, "query" to query, "results" to emptyList<Any>()))
            }

            data class ScoredHit(val path: String, val score: Float, val excerpt: String)

            val hits = mutableListOf<ScoredHit>()
            var chunksEvaluated = 0
            for ((path, content) in files) {
                if (chunksEvaluated >= MAX_SEMANTIC_CHUNKS) break
                val chunks = SemanticRetriever.chunkText(content, maxChars = 750, overlapChars = 120).take(6)
                for ((idx, chunk) in chunks.withIndex()) {
                    if (chunksEvaluated >= MAX_SEMANTIC_CHUNKS) break
                    chunksEvaluated++
                    val vec = if (index != null) {
                        index.getOrCompute("code:${backend.workspaceId}:$path:$idx", chunk.hashCode()) {
                            embedder.embedDocument(chunk, path)
                        }
                    } else {
                        embedder.embedDocument(chunk, path)
                    } ?: continue
                    val score = SemanticRetriever.cosineSimilarity(queryVec, vec)
                    if (score > 0.1f) {
                        hits += ScoredHit(path = path, score = score, excerpt = chunk.take(500))
                    }
                }
            }
            index?.flush()

            val top = hits.sortedByDescending { it.score }.take(maxResults)
            return ToolOutput(
                mapOf(
                    "ok" to true,
                    "query" to query,
                    "results" to top.map { h ->
                        mapOf(
                            "path" to h.path,
                            "score" to String.format(Locale.US, "%.3f", h.score),
                            "excerpt" to h.excerpt,
                        )
                    },
                ),
            )
        }

        private companion object {
            const val MAX_SEMANTIC_CHUNKS = 48
        }
    }

    // -------------------------------------------------------------------------
    // Write / Execution / Verify Tools
    // -------------------------------------------------------------------------

    private class WriteFileTool(
        private val backend: CodeWorkspaceBackend,
        private val mutationTracker: TurnMutationTracker,
        private val approvalController: TurnApprovalController,
        private val miniAppVerifier: MiniAppRuntimeVerifier?,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_WRITE_FILE,
            "Create a new workspace file or overwrite an existing file with complete text content.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "path" to FunctionSchema(FunctionType.STRING, "Workspace-relative file path to write."),
                    "content" to FunctionSchema(FunctionType.STRING, "Full text content to write to the file."),
                ),
                listOf("path", "content"),
            ),
        )

        override val guidanceLine = "Use $TOOL_WRITE_FILE to create new files or fully replace small files."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val p = args.stringArg("path")?.trim().orEmpty()
            return if (p.isNotEmpty()) "Writing $p" else "Writing file"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val (path, pathErr) = validateWritablePath(args.stringArg("path"))
            if (path == null) {
                return ToolOutput(mapOf("ok" to false, "error" to (pathErr ?: "Invalid path.")))
            }
            val content = args.stringArg("content")
                ?: return ToolOutput(mapOf("ok" to false, "error" to "Missing required parameter 'content'."))
            val byteSize = content.toByteArray(Charsets.UTF_8).size
            if (byteSize > CodePathPolicy.MAX_TEXT_FILE_BYTES) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "Content exceeds maximum file size of ${CodePathPolicy.MAX_TEXT_FILE_BYTES} bytes.",
                    ),
                )
            }

            val before = backend.readFile(path)
            val operation = if (before == null) FileChangeSnapshot.OP_CREATE else FileChangeSnapshot.OP_EDIT
            val approved = approvalController.requestApprovalIfNeeded(
                path = path,
                operation = operation,
                before = before,
                after = content,
                summary = if (before == null) "Create $path" else "Update $path",
            )
            if (!approved) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "rejected_by_user" to true,
                        "error" to "User rejected edit to $path.",
                    ),
                )
            }

            backend.writeFile(path, content)
            mutationTracker.recordChange(path = path, beforeIfFirst = before, after = content)

            val (added, removed) = countDiffStats(before, content)
            val cards = mutableListOf<ActionCard>()
            val extraFields = LinkedHashMap<String, Any>()

            if (isHtmlPath(path)) {
                val hook = verifyHtmlMiniApp(path, content, miniAppVerifier)
                extraFields.putAll(hook.fields)
                hook.card?.let { cards += it }
            } else if (path.endsWith(".svg", ignoreCase = true)) {
                buildSvgCardIfValid(path, content)?.let { cards += it }
            }

            return ToolOutput(
                result = buildMap {
                    put("ok", true)
                    put("path", path)
                    put("operation", operation)
                    put("bytes", byteSize)
                    put("added_lines", added)
                    put("removed_lines", removed)
                    putAll(extraFields)
                },
                actionCards = cards,
            )
        }
    }

    private class EditFileTool(
        private val backend: CodeWorkspaceBackend,
        private val mutationTracker: TurnMutationTracker,
        private val approvalController: TurnApprovalController,
        private val miniAppVerifier: MiniAppRuntimeVerifier?,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_EDIT_FILE,
            "Make a surgical text replacement in an existing workspace file by replacing exact oldText with newText.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "path" to FunctionSchema(FunctionType.STRING, "Workspace-relative file path to edit."),
                    "oldText" to FunctionSchema(FunctionType.STRING, "Exact existing text snippet to replace."),
                    "newText" to FunctionSchema(FunctionType.STRING, "Replacement text."),
                    "replaceAll" to FunctionSchema(FunctionType.BOOLEAN, "Replace all occurrences instead of requiring a unique match (default false)."),
                ),
                listOf("path", "oldText", "newText"),
            ),
        )

        override val guidanceLine = "Use $TOOL_EDIT_FILE for targeted changes to existing files."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val p = args.stringArg("path")?.trim().orEmpty()
            return if (p.isNotEmpty()) "Editing $p" else "Editing file"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val (path, pathErr) = validateWritablePath(args.stringArg("path"))
            if (path == null) {
                return ToolOutput(mapOf("ok" to false, "error" to (pathErr ?: "Invalid path.")))
            }
            val oldText = args.stringArgAlias("oldText", "old_text")
                ?: return ToolOutput(mapOf("ok" to false, "error" to "Missing required parameter 'oldText'."))
            val newText = args.stringArgAlias("newText", "new_text")
                ?: return ToolOutput(mapOf("ok" to false, "error" to "Missing required parameter 'newText'."))
            val replaceAll = args.boolArgAlias("replaceAll", "replace_all") ?: false

            if (oldText.isEmpty()) {
                return ToolOutput(mapOf("ok" to false, "error" to "Parameter 'oldText' must not be empty."))
            }
            if (oldText == newText) {
                return ToolOutput(mapOf("ok" to false, "error" to "'oldText' and 'newText' are identical; no edit needed."))
            }

            val before = backend.readFile(path)
                ?: return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "File not found: $path. Use $TOOL_WRITE_FILE to create a new file.",
                    ),
                )

            val occurrences = countOccurrences(before, oldText)
            if (occurrences == 0) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "Exact 'oldText' was not found in $path. Call $TOOL_READ_FILE first and match whitespace exactly.",
                    ),
                )
            }
            if (occurrences > 1 && !replaceAll) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "Found $occurrences occurrences of 'oldText' in $path. Provide more surrounding context to make it unique, or pass replaceAll=true.",
                    ),
                )
            }

            val after = if (replaceAll) {
                before.replace(oldText, newText)
            } else {
                before.replaceFirst(oldText, newText)
            }
            if (after.toByteArray(Charsets.UTF_8).size > CodePathPolicy.MAX_TEXT_FILE_BYTES) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "Edited file exceeds maximum size of ${CodePathPolicy.MAX_TEXT_FILE_BYTES} bytes.",
                    ),
                )
            }

            val approved = approvalController.requestApprovalIfNeeded(
                path = path,
                operation = FileChangeSnapshot.OP_EDIT,
                before = before,
                after = after,
                summary = "Edit $path",
            )
            if (!approved) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "rejected_by_user" to true,
                        "error" to "User rejected edit to $path.",
                    ),
                )
            }

            backend.writeFile(path, after)
            mutationTracker.recordChange(path = path, beforeIfFirst = before, after = after)

            val (added, removed) = countDiffStats(before, after)
            val cards = mutableListOf<ActionCard>()
            val extraFields = LinkedHashMap<String, Any>()

            if (isHtmlPath(path)) {
                val hook = verifyHtmlMiniApp(path, after, miniAppVerifier)
                extraFields.putAll(hook.fields)
                hook.card?.let { cards += it }
            } else if (path.endsWith(".svg", ignoreCase = true)) {
                buildSvgCardIfValid(path, after)?.let { cards += it }
            }

            return ToolOutput(
                result = buildMap {
                    put("ok", true)
                    put("path", path)
                    put("replacements", if (replaceAll) occurrences else 1)
                    put("added_lines", added)
                    put("removed_lines", removed)
                    putAll(extraFields)
                },
                actionCards = cards,
            )
        }

        private fun countOccurrences(haystack: String, needle: String): Int {
            var count = 0
            var idx = 0
            while (true) {
                val found = haystack.indexOf(needle, idx)
                if (found < 0) break
                count++
                idx = found + needle.length
            }
            return count
        }
    }

    private class DeleteFileTool(
        private val backend: CodeWorkspaceBackend,
        private val mutationTracker: TurnMutationTracker,
        private val approvalController: TurnApprovalController,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_DELETE_FILE,
            "Delete a file from the active workspace.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "path" to FunctionSchema(FunctionType.STRING, "Workspace-relative file path to delete."),
                ),
                listOf("path"),
            ),
        )

        override val guidanceLine = "Use $TOOL_DELETE_FILE to remove obsolete workspace files."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val p = args.stringArg("path")?.trim().orEmpty()
            return if (p.isNotEmpty()) "Deleting $p" else "Deleting file"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val (path, pathErr) = validateWritablePath(args.stringArg("path"))
            if (path == null) {
                return ToolOutput(mapOf("ok" to false, "error" to (pathErr ?: "Invalid path.")))
            }
            val exists = backend.exists(path)
            val before = backend.readFile(path)
            if (!exists && before == null) {
                return ToolOutput(mapOf("ok" to false, "error" to "File not found: $path"))
            }

            val approved = approvalController.requestApprovalIfNeeded(
                path = path,
                operation = FileChangeSnapshot.OP_DELETE,
                before = before,
                after = null,
                summary = "Delete $path",
            )
            if (!approved) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "rejected_by_user" to true,
                        "error" to "User rejected edit to $path.",
                    ),
                )
            }

            val deleted = backend.deleteFile(path)
            if (deleted) {
                mutationTracker.recordChange(path = path, beforeIfFirst = before, after = null)
            }
            return ToolOutput(
                mapOf(
                    "ok" to deleted,
                    "path" to path,
                    "deleted" to deleted,
                ),
            )
        }
    }

    private class RunPythonWorkspaceTool(
        private val backend: CodeWorkspaceBackend,
        private val sandbox: CodeSandbox,
        private val mutationTracker: TurnMutationTracker,
        private val approvalController: TurnApprovalController,
        private val miniAppVerifier: MiniAppRuntimeVerifier?,
        private val outputScraper: OutputScraper,
        private val timeoutMs: Long,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_RUN_PYTHON,
            "Execute headless Python 3 stdlib code (no pygame, tkinter, pip, or GUI) in an isolated sandbox preloaded with workspace text files (FILES dict, imports, read_file/write_file). Any files written via write_file are synced back to the workspace.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "code" to FunctionSchema(FunctionType.STRING, "Python 3 source code to run."),
                ),
                listOf("code"),
            ),
        )

        override val guidanceLine = "Use $TOOL_RUN_PYTHON to run tests, scripts, calculations, or generate SVG charts against workspace files."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Running Python"

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val code = args.stringArg("code")?.trim()
            if (code.isNullOrEmpty()) {
                return ToolOutput(mapOf("ok" to false, "error" to "Missing required parameter 'code'."))
            }
            if (code.length > MAX_PYTHON_CODE_CHARS) {
                return ToolOutput(
                    mapOf("ok" to false, "error" to "Code exceeds maximum length of $MAX_PYTHON_CODE_CHARS characters."),
                )
            }

            val workspaceFiles = backend.readAllTextFiles()
            val execResult = sandbox.execute(
                CodeExecutionRequest(
                    code = code,
                    timeoutMs = timeoutMs,
                    files = workspaceFiles,
                ),
            )

            val savedFiles = mutableListOf<String>()
            val rejectedByUser = mutableListOf<String>()
            val invalidPaths = mutableListOf<String>()
            val extraCards = mutableListOf<ActionCard>()

            for ((rawPath, fileContent) in execResult.writtenFiles) {
                val (normalized, err) = validateWritablePath(rawPath)
                if (normalized == null || err != null) {
                    invalidPaths += rawPath
                    continue
                }
                if (fileContent.toByteArray(Charsets.UTF_8).size > CodePathPolicy.MAX_TEXT_FILE_BYTES) {
                    invalidPaths += "$normalized (too large)"
                    continue
                }

                val before = backend.readFile(normalized)
                if (before != fileContent) {
                    val op = if (before == null) FileChangeSnapshot.OP_CREATE else FileChangeSnapshot.OP_EDIT
                    val approved = approvalController.requestApprovalIfNeeded(
                        path = normalized,
                        operation = op,
                        before = before,
                        after = fileContent,
                        summary = "Write $normalized from Python",
                    )
                    if (!approved) {
                        rejectedByUser += normalized
                        continue
                    }
                    backend.writeFile(normalized, fileContent)
                    mutationTracker.recordChange(path = normalized, beforeIfFirst = before, after = fileContent)
                }
                savedFiles += normalized

                if (normalized.endsWith(".svg", ignoreCase = true)) {
                    buildSvgCardIfValid(normalized, fileContent)?.let { extraCards += it }
                } else if (isHtmlPath(normalized)) {
                    verifyHtmlMiniApp(normalized, fileContent, miniAppVerifier).card?.let { extraCards += it }
                }
            }

            val scraped = outputScraper.process(code, execResult)
            val resultMap = buildMap<String, Any> {
                put("ok", execResult.ok)
                put("duration_ms", execResult.durationMs)
                if (scraped.scrapedByModel) {
                    put("output_summary", scraped.text)
                    put("distilled", true)
                    if (execResult.timedOut) put("timed_out", true)
                    if (!execResult.error.isNullOrBlank()) {
                        put("error", PromptFormat.clamp(execResult.error, MAX_ERROR_FIELD_CHARS).first)
                    }
                } else {
                    if (execResult.stdout.isNotEmpty()) {
                        put("stdout", PromptFormat.clamp(execResult.stdout, OutputScraper.FALLBACK_MAX_CHARS).first)
                    }
                    if (!execResult.result.isNullOrBlank()) {
                        put("result", PromptFormat.clamp(execResult.result, OutputScraper.FALLBACK_MAX_CHARS).first)
                    }
                    if (execResult.stderr.isNotEmpty()) {
                        put("stderr", PromptFormat.clamp(execResult.stderr, OutputScraper.FALLBACK_MAX_CHARS).first)
                    }
                    if (!execResult.error.isNullOrBlank()) {
                        put("error", PromptFormat.clamp(execResult.error, OutputScraper.FALLBACK_MAX_CHARS).first)
                    }
                    if (execResult.timedOut) put("timed_out", true)
                    if (scraped.truncated) put("truncated", true)
                }
                if (savedFiles.isNotEmpty()) put("written_files", savedFiles)
                if (rejectedByUser.isNotEmpty()) {
                    put("rejected_by_user", true)
                    put("rejected_files", rejectedByUser)
                }
                if (invalidPaths.isNotEmpty()) put("invalid_paths", invalidPaths)
            }

            val codeCard = buildCodeRunCard(code, execResult, scraped)
            return ToolOutput(
                result = resultMap,
                actionCards = buildList {
                    add(codeCard)
                    addAll(extraCards)
                },
            )
        }
    }

    private class VerifyMiniAppTool(
        private val backend: CodeWorkspaceBackend,
        private val miniAppVerifier: MiniAppRuntimeVerifier?,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_VERIFY_MINI_APP,
            "Statically validate and run an offline WebView smoke test on an HTML mini-app file in the workspace.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "path" to FunctionSchema(FunctionType.STRING, "Workspace-relative HTML path (default 'app.html')."),
                ),
                emptyList(),
            ),
        )

        override val guidanceLine = "Use $TOOL_VERIFY_MINI_APP to validate and smoke-test an offline .html mini-app."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val p = args.stringArg("path")?.trim().orEmpty().ifEmpty { MiniAppHtml.DEFAULT_FILENAME }
            return "Verifying $p"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val rawPath = args.stringArg("path")?.trim().orEmpty().ifEmpty { MiniAppHtml.DEFAULT_FILENAME }
            val (path, pathErr) = validateReadablePath(rawPath)
            if (path == null) {
                return ToolOutput(mapOf("ok" to false, "error" to (pathErr ?: "Invalid path.")))
            }
            val html = backend.readFile(path)
                ?: return ToolOutput(mapOf("ok" to false, "error" to "HTML file not found: $path"))

            val eval = evaluateMiniApp(path, html, miniAppVerifier)
            val validation = eval.validation
            val runtimeCheck = eval.runtimeCheck
            val overallOk = validation.ok && (miniAppVerifier == null || eval.runtimePassed)

            return ToolOutput(
                result = buildMap {
                    put("ok", overallOk)
                    put("path", path)
                    put("static_ok", validation.ok)
                    put("runtime_tested", eval.runtimeTested)
                    put("runtime_ok", eval.runtimePassed)
                    put("title", validation.title)
                    if (validation.errors.isNotEmpty()) put("errors", validation.errors)
                    if (eval.allWarnings.isNotEmpty()) put("warnings", eval.allWarnings)
                    if (runtimeCheck != null) {
                        put("skipped", runtimeCheck.skipped)
                        if (runtimeCheck.jsErrors.isNotEmpty()) put("js_errors", runtimeCheck.jsErrors)
                        put("interactive_count", runtimeCheck.interactiveCount)
                        put("canvas_count", runtimeCheck.canvasCount)
                        put("canvas_unique_colors", runtimeCheck.canvasUniqueColors)
                        put("canvas_changed", runtimeCheck.canvasChanged)
                        put("dom_changed", runtimeCheck.domChanged)
                        put("horizontal_overflow_px", runtimeCheck.horizontalOverflowPx)
                        put("canvas_overflow_px", runtimeCheck.canvasOverflowPx)
                        put("controls_tested", runtimeCheck.controlsTested)
                        put("control_responsive", runtimeCheck.controlResponsive)
                        runtimeCheck.restartOk?.let { put("restart_ok", it) }
                        if (eval.touchIssues.isNotEmpty()) put("touch_control_issues", eval.touchIssues)
                    }
                    if (!overallOk) {
                        put("action_required", MINI_APP_ACTION_REQUIRED)
                    }
                },
                actionCards = listOfNotNull(eval.card),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Plan Tools
    // -------------------------------------------------------------------------

    private class SubmitPlanTool(
        private val planHolder: MutablePlanHolder,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_SUBMIT_PLAN,
            "Submit an ordered implementation plan with concrete steps and target files.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "title" to FunctionSchema(FunctionType.STRING, "Short plan title."),
                    "summary" to FunctionSchema(FunctionType.STRING, "Brief summary of the approach."),
                    "designSpec" to FunctionSchema(
                        FunctionType.STRING,
                        "Concrete architecture, game entities/mechanics/controls/HUD, or module interfaces & test assertions.",
                    ),
                    "steps" to FunctionSchema(
                        type = FunctionType.ARRAY,
                        description = "Ordered list of implementation steps.",
                        items = FunctionSchema(
                            type = FunctionType.OBJECT,
                            description = null,
                            properties = mapOf(
                                "id" to FunctionSchema(FunctionType.STRING, "Optional short step id like '1'."),
                                "title" to FunctionSchema(FunctionType.STRING, "Short imperative step title."),
                                "details" to FunctionSchema(FunctionType.STRING, "Concrete implementation details."),
                                "files" to FunctionSchema(
                                    type = FunctionType.ARRAY,
                                    description = "Workspace file paths involved in this step.",
                                    items = FunctionSchema(FunctionType.STRING, "Relative file path."),
                                ),
                                "assignee" to FunctionSchema(
                                    FunctionType.STRING,
                                    "Assigned specialist handle without '@' (e.g. 'miniapp', 'coder', 'explore', 'reviewer', or a custom handle).",
                                ),
                                "acceptanceCheck" to FunctionSchema(
                                    FunctionType.STRING,
                                    "Objective verifiable check for when this step is done.",
                                ),
                            ),
                            required = listOf("title"),
                        ),
                    ),
                ),
                listOf("title", "steps"),
            ),
        )

        override val guidanceLine = "Use $TOOL_SUBMIT_PLAN to present a structured step-by-step plan before making large changes."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Creating plan"

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val title = args.stringArg("title")?.trim().orEmpty().ifEmpty { "Implementation plan" }
            val summary = args.stringArg("summary")?.trim().orEmpty()
            val designSpec = args.stringArgAlias("designSpec", "design_spec")?.trim().orEmpty()
            val rawSteps = args.listArg("steps").orEmpty()
            val parsedSteps = rawSteps.mapIndexedNotNull { idx, item ->
                when (item) {
                    is FunctionArgValue.MapValue -> {
                        val m = item.map
                        val stepTitle = m.stringArg("title")?.trim().orEmpty()
                        if (stepTitle.isEmpty()) return@mapIndexedNotNull null
                        val stepId = m.stringArg("id")?.trim().orEmpty().ifEmpty { "${idx + 1}" }
                        val details = m.stringArg("details")?.trim().orEmpty()
                        val files = m.listArg("files")
                            ?.mapNotNull { (it as? FunctionArgValue.StringValue)?.value?.trim()?.takeIf { s -> s.isNotEmpty() } }
                            .orEmpty()
                        val assignee = SubagentHandleValidator.normalize(
                            m.stringArgAlias("assignee", "subagent").orEmpty(),
                        )
                        val acceptanceCheck = m.stringArgAlias("acceptanceCheck", "acceptance_check")?.trim().orEmpty()
                        CodePlanStep(
                            id = stepId,
                            title = stepTitle,
                            details = details,
                            files = files,
                            status = CodePlanStep.STATUS_PENDING,
                            assignee = assignee,
                            acceptanceCheck = acceptanceCheck,
                        )
                    }
                    is FunctionArgValue.StringValue -> {
                        val stepTitle = item.value.trim()
                        if (stepTitle.isEmpty()) return@mapIndexedNotNull null
                        CodePlanStep(id = "${idx + 1}", title = stepTitle)
                    }
                    else -> null
                }
            }
            if (parsedSteps.isEmpty()) {
                return ToolOutput(mapOf("ok" to false, "error" to "Plan must include at least one step with a non-empty 'title'."))
            }

            val plan = CodePlan(
                id = UUID.randomUUID().toString(),
                title = title,
                summary = summary,
                steps = parsedSteps,
                approved = false,
                designSpec = designSpec,
            )
            planHolder.setPlan(plan)

            return ToolOutput(
                result = mapOf(
                    "ok" to true,
                    "plan_id" to plan.id,
                    "title" to plan.title,
                    "step_count" to plan.steps.size,
                ),
                actionCards = listOf(buildPlanCard(plan)),
            )
        }
    }

    private class UpdatePlanStepTool(
        private val planHolder: MutablePlanHolder,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_UPDATE_PLAN_STEP,
            "Update the status of a step in the active implementation plan.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "stepId" to FunctionSchema(FunctionType.STRING, "The step id (e.g. '1') to update."),
                    "status" to FunctionSchema(FunctionType.STRING, "One of: pending, in_progress, done, skipped, failed."),
                    "note" to FunctionSchema(FunctionType.STRING, "Optional short progress or result note."),
                ),
                listOf("stepId", "status"),
            ),
        )

        override val guidanceLine = "Use $TOOL_UPDATE_PLAN_STEP to mark completed or failed plan steps (batch with file/verify calls or call when a step finishes; avoid standalone in_progress calls)."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Updating plan"

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val stepId = args.stringArgAlias("stepId", "step_id")?.trim().orEmpty()
            if (stepId.isEmpty()) {
                return ToolOutput(mapOf("ok" to false, "error" to "Missing required parameter 'stepId'."))
            }
            val rawStatus = args.stringArg("status")?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (rawStatus !in VALID_STEP_STATUSES) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "Invalid status '$rawStatus'. Expected one of: ${VALID_STEP_STATUSES.joinToString(", ")}.",
                    ),
                )
            }
            val note = args.stringArg("note")
            val updated = planHolder.updateStep(stepId = stepId, status = rawStatus, note = note)
                ?: return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to if (planHolder.currentPlan == null) {
                            "No active plan to update."
                        } else {
                            "Step '$stepId' not found in active plan."
                        },
                    ),
                )

            val (plan, step) = updated
            return ToolOutput(
                result = mapOf(
                    "ok" to true,
                    "step_id" to step.id,
                    "status" to step.status,
                    "completed_steps" to plan.steps.count { it.status == CodePlanStep.STATUS_DONE },
                    "total_steps" to plan.steps.size,
                ),
                actionCards = listOf(buildPlanCard(plan)),
            )
        }

        private companion object {
            val VALID_STEP_STATUSES = setOf(
                CodePlanStep.STATUS_PENDING,
                CodePlanStep.STATUS_IN_PROGRESS,
                CodePlanStep.STATUS_DONE,
                CodePlanStep.STATUS_SKIPPED,
                CodePlanStep.STATUS_FAILED,
            )
        }
    }

    // -------------------------------------------------------------------------
    // Subagent Tools
    // -------------------------------------------------------------------------

    private class DefineSubagentTool(
        private val subagentStore: SubagentStore,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_DEFINE_SUBAGENT,
            "Define or update a reusable custom subagent saved in the user's subagent library.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "handle" to FunctionSchema(FunctionType.STRING, "Lowercase handle (2-24 chars, a-z/0-9/_/-), e.g. 'sql_auditor'."),
                    "displayName" to FunctionSchema(FunctionType.STRING, "Human-friendly subagent name."),
                    "description" to FunctionSchema(FunctionType.STRING, "Short summary of what this subagent specializes in."),
                    "instructions" to FunctionSchema(FunctionType.STRING, "System instructions guiding the subagent."),
                    "permissionTier" to FunctionSchema(FunctionType.STRING, "READ_ONLY, READ_WRITE, or FULL (default READ_ONLY)."),
                    "modelChoice" to FunctionSchema(FunctionType.STRING, "INHERIT, FAST, or FULL (default INHERIT)."),
                    "maxToolRounds" to FunctionSchema(FunctionType.INTEGER, "Max tool rounds 1-10 (default 6)."),
                ),
                listOf("handle", "description", "instructions"),
            ),
        )

        override val guidanceLine = "Use $TOOL_DEFINE_SUBAGENT to create a reusable specialist subagent when requested."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val h = args.stringArg("handle")?.trim().orEmpty()
            return if (h.isNotEmpty()) "Defining @$h" else "Defining subagent"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val handle = args.stringArg("handle")?.trim().orEmpty()
            val description = args.stringArg("description")?.trim().orEmpty()
            val instructions = args.stringArg("instructions")?.trim().orEmpty()
            if (handle.isEmpty() || instructions.isEmpty()) {
                return ToolOutput(
                    mapOf("ok" to false, "error" to "Parameters 'handle' and 'instructions' are required."),
                )
            }
            val displayName = args.stringArgAlias("displayName", "display_name")?.trim().orEmpty()
            val tier = SubagentPermissionTier.parse(args.stringArgAlias("permissionTier", "permission_tier")?.trim()?.uppercase(Locale.ROOT))
            val model = SubagentModelChoice.parse(args.stringArgAlias("modelChoice", "model_choice")?.trim()?.uppercase(Locale.ROOT))
            val maxRounds = args.intArgAlias("maxToolRounds", "max_tool_rounds") ?: 6

            val saved = subagentStore.upsertCustom(
                SubagentDefinition(
                    id = "",
                    handle = handle,
                    displayName = displayName,
                    description = description,
                    instructions = instructions,
                    permissionTier = tier,
                    modelChoice = model,
                    maxToolRounds = maxRounds,
                    builtIn = false,
                ),
            )
            return saved.fold(
                onSuccess = { def ->
                    ToolOutput(
                        mapOf(
                            "ok" to true,
                            "id" to def.id,
                            "handle" to def.handle,
                            "display_name" to def.displayName,
                            "permission_tier" to def.permissionTier.name,
                            "model_choice" to def.modelChoice.name,
                        ),
                    )
                },
                onFailure = { err ->
                    ToolOutput(mapOf("ok" to false, "error" to (err.message ?: "Failed to define subagent.")))
                },
            )
        }
    }

    private class InvokeSubagentTool(
        private val subagentStore: SubagentStore,
        private val readOnlyOnly: Boolean,
        private val modeLabel: String,
        private val onInvoke: suspend (SubagentDefinition, String) -> SubagentInvocationOutcome,
    ) : NanoTool {
        override val declaration = FunctionDeclaration(
            TOOL_INVOKE_SUBAGENT,
            if (readOnlyOnly) {
                "Delegate a focused read-only research or review subtask to a read-only subagent (e.g. 'explore', 'reviewer') in an isolated context."
            } else {
                "Delegate a focused subtask to a named subagent (e.g. 'explore', 'coder', 'reviewer', 'miniapp', or a custom handle) in an isolated context."
            },
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "handle" to FunctionSchema(
                        FunctionType.STRING,
                        if (readOnlyOnly) {
                            "Read-only subagent handle without '@' (e.g. 'explore', 'reviewer')."
                        } else {
                            "Subagent handle without '@' (e.g. 'explore', 'reviewer', 'miniapp')."
                        },
                    ),
                    "task" to FunctionSchema(FunctionType.STRING, "Clear, self-contained task description for the subagent."),
                ),
                listOf("handle", "task"),
            ),
        )

        override val guidanceLine = if (readOnlyOnly) {
            "Use $TOOL_INVOKE_SUBAGENT only with READ_ONLY subagents (such as @explore or @reviewer) for deep read-only investigation."
        } else {
            "Use $TOOL_INVOKE_SUBAGENT to delegate focused research (@explore), code review (@reviewer), coding (@coder), or HTML mini-app creation (@miniapp)."
        }

        override fun activityLabel(args: Map<String, FunctionArgValue>): String {
            val h = args.stringArg("handle")?.trim()?.removePrefix("@").orEmpty()
            return if (h.isNotEmpty()) "Running @$h" else "Running subagent"
        }

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val rawHandle = args.stringArg("handle")?.trim().orEmpty()
            val task = args.stringArg("task")?.trim().orEmpty()
            if (rawHandle.isEmpty() || task.isEmpty()) {
                return ToolOutput(mapOf("ok" to false, "error" to "Both 'handle' and 'task' are required."))
            }

            val def = subagentStore.findByHandle(rawHandle)
                ?: return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "Unknown subagent '@${rawHandle.removePrefix("@")}'. Available: ${
                            subagentStore.allSubagents.value.joinToString(", ") { "@${it.handle}" }
                        }.",
                    ),
                )

            if (readOnlyOnly && def.permissionTier != SubagentPermissionTier.READ_ONLY) {
                return ToolOutput(
                    mapOf(
                        "ok" to false,
                        "error" to "Subagent '@${def.handle}' has ${def.permissionTier.label} permissions and is blocked in $modeLabel mode. Switch to Code mode to run write or execution subagents.",
                    ),
                )
            }

            val outcome = onInvoke(def, task)
            val trace = outcome.trace
            return ToolOutput(
                result = buildMap {
                    put("ok", trace.status == SubagentRunStatus.COMPLETED)
                    put("handle", trace.subagentHandle)
                    put("status", trace.status.name)
                    put("report", PromptFormat.clamp(trace.report, 3_500).first)
                    put("tool_calls_count", trace.toolCalls.size)
                    if (trace.modifiedFiles.isNotEmpty()) {
                        put("modified_files", trace.modifiedFiles)
                    }
                },
                sources = outcome.sources,
                actionCards = outcome.actionCards,
                searchQuery = outcome.searchQuery,
            )
        }
    }
}
