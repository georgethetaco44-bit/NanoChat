package dev.nanochat.code.agent

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.ai.NanoException
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.Role
import dev.nanochat.ai.ToolResponseRecord
import dev.nanochat.ai.ToolRoundExchange
import dev.nanochat.ai.Turn
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.embeddings.EmbeddingIndexStore
import dev.nanochat.ai.embeddings.TextEmbedder
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.miniapp.MiniAppRag
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.sandbox.OutputScraper
import dev.nanochat.ai.search.BraveSearch
import dev.nanochat.ai.search.WebSearch
import dev.nanochat.ai.tools.ToolOutput
import dev.nanochat.ai.tools.toFunctionArgValues
import dev.nanochat.code.subagents.SubagentPermissionTier
import dev.nanochat.code.subagents.SubagentRunTrace
import dev.nanochat.code.subagents.SubagentStore
import dev.nanochat.code.workspace.CodePathPolicy
import dev.nanochat.code.workspace.CodeWorkspaceBackend
import dev.nanochat.code.workspace.FileChangeSnapshot
import dev.nanochat.code.workspace.FileChangesJson
import dev.nanochat.code.workspace.TurnChangeSnapshot
import dev.nanochat.code.workspace.TurnSnapshotStore
import java.util.UUID
import kotlinx.coroutines.CancellationException

/**
 * Open, single-turn agentic coding runner for NanoChat's dedicated Code Mode.
 *
 * Supports Ask (read-only), Plan (read-only + structured plan), and Code (full edit + Python +
 * Mini-App verification + subagents) modes without ever forcing unnecessary tool calls.
 */
class CodeAgentRunner(
    private val llm: CodeLlm,
    private val backend: CodeWorkspaceBackend,
    private val subagentStore: SubagentStore,
    private val sandbox: CodeSandbox? = null,
    private val miniAppVerifier: MiniAppRuntimeVerifier? = null,
    private val embeddingClient: TextEmbedder? = null,
    private val embeddingIndex: EmbeddingIndexStore? = null,
    private val turnSnapshotStore: TurnSnapshotStore? = null,
    private val editApprovalHandler: EditApprovalHandler? = null,
    private val config: CodeRunnerConfig = CodeRunnerConfig(),
    private val webSearchFactory: (String) -> WebSearch = { apiKey -> BraveSearch(apiKey) },
) {
    suspend fun runTurn(
        request: CodeTurnRequest,
        onUpdate: suspend (CodeLiveUpdate) -> Unit = {},
    ): CodeTurnOutcome {
        val mutationTracker = TurnMutationTracker()
        var currentText = ""
        var currentThoughts = ""
        var currentActivity: String? = null
        var activeSubagent: String? = null
        val collectedCards = mutableListOf<ActionCard>()
        val collectedSources = mutableListOf<WebSource>()
        var latestSearchQuery: String? = null
        val subagentTraces = mutableListOf<SubagentRunTrace>()
        var toolCallsCount = 0
        var subagentCallsCount = 0

        lateinit var planHolder: MutablePlanHolder

        suspend fun emitLive(pendingApproval: PendingEditApproval? = null) {
            onUpdate(
                CodeLiveUpdate(
                    text = currentText,
                    thoughts = currentThoughts,
                    activity = currentActivity,
                    activeSubagent = activeSubagent,
                    currentPlan = planHolder.currentPlan,
                    pendingApproval = pendingApproval,
                    actionCards = assembleFinalCards(
                        rawCards = collectedCards,
                        planHolder = planHolder,
                        snapshot = null,
                    ),
                    sources = collectedSources.distinctBy { it.url },
                    searchQuery = latestSearchQuery,
                ),
            )
        }

        planHolder = MutablePlanHolder(
            initialPlan = request.approvedPlan,
            onPlanChanged = { emitLive() },
        )

        val approvalController = TurnApprovalController(
            reviewEdits = request.reviewEdits,
            approvalHandler = editApprovalHandler,
            onPendingApproval = { pending ->
                currentActivity = if (pending != null) "Waiting for approval: ${pending.path}" else currentActivity
                emitLive(pendingApproval = pending)
            },
        )

        val subagentRunner = CodeSubagentRunner(
            llm = llm,
            backend = backend,
            sandbox = sandbox,
            miniAppVerifier = miniAppVerifier,
            embeddingClient = embeddingClient,
            embeddingIndex = embeddingIndex,
            config = config,
        )

        val webSearch: WebSearch? = if (request.webSearchEnabled && request.braveApiKey.isNotBlank()) {
            webSearchFactory(request.braveApiKey)
        } else {
            null
        }

        // 1. Direct leading @mention routing
        val parsedMention = MentionParser.parseLeadingMention(request.userMessage)
        if (parsedMention != null) {
            val targetDef = subagentStore.findByHandle(parsedMention.handle)
            if (targetDef != null) {
                val readOnlyMode = request.interactionMode == CodeInteractionMode.ASK ||
                    request.interactionMode == CodeInteractionMode.PLAN
                if (readOnlyMode && targetDef.permissionTier != SubagentPermissionTier.READ_ONLY) {
                    val refusal = "Cannot run `@${targetDef.handle}` (${targetDef.permissionTier.label}) in " +
                        "${request.interactionMode.label} mode because ${request.interactionMode.label} mode is read-only. " +
                        "Switch to **Code** mode to allow edits or code execution."
                    currentText = refusal
                    emitLive()
                    return CodeTurnOutcome(
                        text = refusal,
                        thoughts = "",
                        actionCards = emptyList(),
                        plan = planHolder.currentPlan,
                    )
                }

                activeSubagent = targetDef.handle
                currentActivity = "Running @${targetDef.handle}"
                emitLive()

                val taskPrompt = parsedMention.remainingPrompt.ifBlank {
                    "Inspect the active workspace and report your findings."
                }
                val outcome = subagentRunner.run(
                    definition = targetDef,
                    task = taskPrompt,
                    parentMode = request.modelMode,
                    parentThinking = request.thinking,
                    mutationTracker = mutationTracker,
                    approvalController = approvalController,
                    webSearch = webSearch,
                    urlFetchEnabled = request.urlFetchEnabled,
                    onProgress = { act ->
                        currentActivity = act
                        emitLive()
                    },
                )

                activeSubagent = null
                currentActivity = null
                subagentTraces += outcome.trace
                subagentCallsCount = 1
                toolCallsCount = outcome.trace.toolCalls.size
                collectedCards += outcome.actionCards
                collectedSources += outcome.sources
                if (!outcome.searchQuery.isNullOrBlank()) {
                    latestSearchQuery = outcome.searchQuery
                }
                currentText = outcome.trace.report
                currentThoughts = outcome.trace.thoughts

                val snapshot = finalizeAndPersistChanges(
                    conversationId = request.conversationId,
                    mutationTracker = mutationTracker,
                )
                val reconciledMiniApps = reconcileFinalHtmlCards(
                    rawCards = collectedCards,
                    snapshot = snapshot,
                )
                val finalCards = assembleFinalCards(
                    rawCards = collectedCards,
                    planHolder = planHolder,
                    snapshot = snapshot,
                    reconciledMiniAppCards = reconciledMiniApps,
                )
                onUpdate(
                    CodeLiveUpdate(
                        text = currentText,
                        thoughts = currentThoughts,
                        activity = null,
                        activeSubagent = null,
                        currentPlan = planHolder.currentPlan,
                        actionCards = finalCards,
                        sources = collectedSources.distinctBy { it.url },
                        searchQuery = latestSearchQuery,
                    ),
                )
                return CodeTurnOutcome(
                    text = currentText,
                    thoughts = currentThoughts,
                    actionCards = finalCards,
                    sources = collectedSources.distinctBy { it.url },
                    searchQuery = latestSearchQuery,
                    subagentTraces = subagentTraces.toList(),
                    plan = planHolder.currentPlan,
                    snapshot = snapshot,
                    toolCallsCount = toolCallsCount,
                    subagentCallsCount = subagentCallsCount,
                )
            }
        }

        // 1b. Deterministic plan orchestration when executing an approved plan
        if (request.interactionMode == CodeInteractionMode.CODE &&
            request.approvedPlan != null &&
            request.orchestrateApprovedPlan
        ) {
            return CodePlanOrchestrator(
                llm = llm,
                backend = backend,
                subagentStore = subagentStore,
                subagentRunner = subagentRunner,
                sandbox = sandbox,
                miniAppVerifier = miniAppVerifier,
                turnSnapshotStore = turnSnapshotStore,
                editApprovalHandler = editApprovalHandler,
                webSearch = webSearch,
                urlFetchEnabled = request.urlFetchEnabled,
                config = config,
            ).executeApprovedPlan(
                request = request,
                approvedPlan = request.approvedPlan,
                onUpdate = onUpdate,
            )
        }

        // 2. Build mode-scoped toolset and concise system prompt
        val registry = CodeTools.buildToolsForMode(
            mode = request.interactionMode,
            backend = backend,
            mutationTracker = mutationTracker,
            approvalController = approvalController,
            subagentStore = subagentStore,
            planHolder = planHolder,
            sandbox = sandbox,
            miniAppVerifier = miniAppVerifier,
            embeddingClient = embeddingClient,
            embeddingIndex = embeddingIndex,
            webSearch = webSearch,
            urlFetchEnabled = request.urlFetchEnabled,
            sandboxTimeoutMs = config.sandboxTimeoutMs,
            outputScraper = OutputScraper(),
            onInvokeSubagent = { def, task ->
                activeSubagent = def.handle
                currentActivity = "Running @${def.handle}"
                emitLive()
                try {
                    val outcome = subagentRunner.run(
                        definition = def,
                        task = task,
                        parentMode = request.modelMode,
                        parentThinking = request.thinking,
                        mutationTracker = mutationTracker,
                        approvalController = approvalController,
                        webSearch = webSearch,
                        urlFetchEnabled = request.urlFetchEnabled,
                        onProgress = { act ->
                            currentActivity = act
                            emitLive()
                        },
                    )
                    subagentTraces += outcome.trace
                    subagentCallsCount++
                    outcome
                } finally {
                    activeSubagent = null
                }
            },
        )

        val systemPrompt = buildSystemPrompt(request)
        val effectiveHistory = ensureTrailingUserTurn(request.history, request.userMessage)
        val toolRounds = mutableListOf<ToolRoundExchange>()
        val thoughtsLog = StringBuilder()
        var finalText = ""
        var useThinking = request.thinking

        val maxWorkRounds = config.maxToolRounds.coerceAtLeast(1)
        val maxTotalRounds = maxWorkRounds + config.maxPlanBookkeepingRounds.coerceAtLeast(0)
        var workRoundsUsed = 0
        var totalRoundsUsed = 0
        var planTerminatedTurn = false
        var stoppedWithoutTools = false

        // 3. Open multi-round agentic loop (never forces tool calls)
        while (workRoundsUsed < maxWorkRounds && totalRoundsUsed < maxTotalRounds) {
            val compactedRounds = CodeSubagentRunner.compactToolRounds(toolRounds, config.maxToolHistoryChars)
            val effectiveMaxOutputTokens = if (useThinking) null else request.maxOutputTokens
            var streamedVisible = ""
            var streamedThoughts = ""

            val llmRequest = CodeLlmRequest(
                mode = request.modelMode,
                thinking = useThinking,
                systemPrompt = systemPrompt,
                history = effectiveHistory,
                temperature = request.temperature ?: 0.2f,
                maxOutputTokens = effectiveMaxOutputTokens,
                declarations = registry.declarations,
                guidanceLines = registry.guidanceLines,
                toolRounds = compactedRounds,
            )

            val response = try {
                llm.generate(llmRequest) { chunkText, chunkThoughts ->
                    val visible = PromptFormat.visibleText(chunkText, isFinal = false)
                    if (visible.isNotEmpty()) {
                        streamedVisible = visible
                        currentText = visible
                    }
                    if (chunkThoughts.isNotEmpty()) {
                        streamedThoughts = chunkThoughts
                        currentThoughts = if (thoughtsLog.isEmpty()) {
                            chunkThoughts
                        } else {
                            "$thoughtsLog\n\n$chunkThoughts"
                        }
                    }
                    if (visible.isNotEmpty() || chunkThoughts.isNotEmpty()) {
                        emitLive()
                    }
                }
            } catch (e: NanoException) {
                val shouldRetryNoThinking = e.kind == NanoException.Kind.OTHER &&
                    totalRoundsUsed == 0 &&
                    useThinking &&
                    registry.declarations.isNotEmpty()
                if (shouldRetryNoThinking) {
                    useThinking = false
                    streamedVisible = ""
                    streamedThoughts = ""
                    llm.generate(
                        llmRequest.copy(
                            thinking = false,
                            maxOutputTokens = request.maxOutputTokens,
                        ),
                    ) { chunkText, chunkThoughts ->
                        val visible = PromptFormat.visibleText(chunkText, isFinal = false)
                        if (visible.isNotEmpty()) {
                            streamedVisible = visible
                            currentText = visible
                            emitLive()
                        }
                    }
                } else {
                    throw e
                }
            }

            val roundThoughts = response.thoughts.ifBlank { streamedThoughts }.trim()
            if (roundThoughts.isNotEmpty()) {
                if (thoughtsLog.isNotEmpty()) thoughtsLog.append("\n\n")
                thoughtsLog.append(roundThoughts)
                currentThoughts = thoughtsLog.toString()
            }

            if (response.toolCalls.isEmpty()) {
                val cleaned = PromptFormat.visibleText(response.text, isFinal = true).trim()
                finalText = cleaned.ifEmpty { streamedVisible.trim() }
                currentText = finalText
                currentActivity = null
                stoppedWithoutTools = true
                break
            }

            val planCreatedBeforeRound = planHolder.wasCreated
            var roundOnlyPlanUpdates = true

            // Execute each requested tool call sequentially
            val roundResponses = mutableListOf<ToolResponseRecord>()
            for (call in response.toolCalls) {
                val tool = registry.find(call.name)
                if (tool?.declaration?.name != CodeTools.TOOL_UPDATE_PLAN_STEP) {
                    roundOnlyPlanUpdates = false
                }
                val argValues = toFunctionArgValues(call.args)
                currentActivity = tool?.activityLabel(argValues) ?: "Running ${call.name}"
                emitLive()

                val output = if (tool == null) {
                    ToolOutput(
                        mapOf(
                            "ok" to false,
                            "error" to "Tool '${call.name}' is not available in ${request.interactionMode.label} mode.",
                        ),
                    )
                } else {
                    try {
                        tool.execute(argValues)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ToolOutput(
                            mapOf("ok" to false, "error" to (e.message ?: "Tool '${call.name}' failed.")),
                        )
                    }
                }

                toolCallsCount++
                collectedCards += output.actionCards
                collectedSources += output.sources
                if (!output.searchQuery.isNullOrBlank()) {
                    latestSearchQuery = output.searchQuery
                }
                roundResponses += ToolResponseRecord(
                    id = call.id,
                    name = call.name,
                    response = output.result,
                )
                emitLive()
            }

            toolRounds += ToolRoundExchange(calls = response.toolCalls, responses = roundResponses)
            totalRoundsUsed++
            if (!roundOnlyPlanUpdates) {
                workRoundsUsed++
            }

            // Stop immediately after submitPlan succeeds in Plan mode so the user can approve it.
            if (request.interactionMode == CodeInteractionMode.PLAN &&
                !planCreatedBeforeRound &&
                planHolder.wasCreated
            ) {
                val visibleRoundText = PromptFormat.visibleText(response.text, isFinal = true).trim()
                finalText = visibleRoundText.ifEmpty { buildCreatedPlanSummary(planHolder.currentPlan!!) }
                planTerminatedTurn = true
                currentText = finalText
                currentActivity = null
                break
            }
        }

        val hitRoundLimit = !planTerminatedTurn && !stoppedWithoutTools && finalText.isBlank() && toolRounds.isNotEmpty()

        // 4. If all tool rounds were used without a final text reply, run one concise plain-text wrap-up
        if (finalText.isBlank() && toolRounds.isNotEmpty() && !planTerminatedTurn) {
            currentActivity = "Summarizing results"
            emitLive()
            val wrapPrompt = buildWrapUpPrompt(
                toolRounds = toolRounds,
                touchedPaths = mutationTracker.touchedPaths(),
                plan = planHolder.currentPlan,
            )
            var wrapStreamed = ""
            val wrapResp = try {
                llm.generate(
                    CodeLlmRequest(
                        mode = request.modelMode,
                        thinking = false,
                        systemPrompt = systemPrompt,
                        history = effectiveHistory + Turn(Role.USER, wrapPrompt),
                        temperature = request.temperature ?: 0.2f,
                        maxOutputTokens = request.maxOutputTokens ?: 1536,
                        declarations = emptyList(),
                        toolRounds = emptyList(),
                    ),
                ) { chunkText, _ ->
                    val visible = PromptFormat.visibleText(chunkText, isFinal = false)
                    if (visible.isNotEmpty()) {
                        wrapStreamed = visible
                        currentText = visible
                        emitLive()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (wrapResp != null) {
                finalText = PromptFormat.visibleText(wrapResp.text, isFinal = true).trim()
                    .ifEmpty { wrapStreamed.trim() }
            }
            if (finalText.isBlank()) {
                currentText = ""
            }
        }

        val pendingSnapshots = if (finalText.isBlank()) mutationTracker.buildSnapshots() else emptyList()
        if (finalText.isBlank() && planHolder.wasCreated && planHolder.currentPlan != null) {
            finalText = buildCreatedPlanSummary(planHolder.currentPlan!!)
        } else if (finalText.isBlank()) {
            finalText = buildDeterministicTurnFallback(
                plan = planHolder.currentPlan,
                changes = pendingSnapshots,
                toolCallsCount = toolCallsCount,
                hitRoundLimit = hitRoundLimit,
                maxWorkRounds = maxWorkRounds,
            )
        }

        currentText = finalText
        currentActivity = null
        activeSubagent = null

        // 5. Persist file change snapshot if workspace was mutated
        val snapshot = finalizeAndPersistChanges(
            conversationId = request.conversationId,
            mutationTracker = mutationTracker,
        )
        val reconciledMiniApps = reconcileFinalHtmlCards(
            rawCards = collectedCards,
            snapshot = snapshot,
        )
        val finalCards = assembleFinalCards(
            rawCards = collectedCards,
            planHolder = planHolder,
            snapshot = snapshot,
            reconciledMiniAppCards = reconciledMiniApps,
        )
        val finalSources = collectedSources.distinctBy { it.url }

        onUpdate(
            CodeLiveUpdate(
                text = currentText,
                thoughts = currentThoughts,
                activity = null,
                activeSubagent = null,
                currentPlan = planHolder.currentPlan,
                pendingApproval = null,
                actionCards = finalCards,
                sources = finalSources,
                searchQuery = latestSearchQuery,
            ),
        )

        return CodeTurnOutcome(
            text = currentText,
            thoughts = currentThoughts,
            actionCards = finalCards,
            sources = finalSources,
            searchQuery = latestSearchQuery,
            subagentTraces = subagentTraces.toList(),
            plan = planHolder.currentPlan,
            snapshot = snapshot,
            toolCallsCount = toolCallsCount,
            subagentCallsCount = subagentCallsCount,
        )
    }

    private suspend fun buildSystemPrompt(request: CodeTurnRequest): String {
        val workspaceType = if (backend.isExternalSaf) "Linked device folder (SAF)" else "Managed workspace"
        val summary = backend.workspaceSummary(maxEntries = 60, maxChars = 2_400)
        val readOnlyMode = request.interactionMode == CodeInteractionMode.ASK ||
            request.interactionMode == CodeInteractionMode.PLAN
        val availableSubagents = subagentStore.allSubagents.value.let { list ->
            if (readOnlyMode) {
                list.filter { it.permissionTier == SubagentPermissionTier.READ_ONLY }
            } else {
                list
            }
        }

        return buildString {
            append("## Workspace\n")
            append("Name: ").append(backend.displayName).append(" (").append(workspaceType).append(")\n")
            append(summary)
            if (request.attachedDocNames.isNotEmpty()) {
                append("\nAttached files in prompt: ").append(request.attachedDocNames.joinToString(", "))
            }

            append("\n\n## Runtime Environment\n")
            append(
                "This session runs offline inside NanoChat on Android (no desktop display/window, no pip, no third-party Python packages). " +
                    "Unless the user explicitly requests a specific framework or is editing an existing external project: " +
                    "build interactive 2D games, UIs, and visual apps as self-contained offline HTML5/CSS/JS `.html` files " +
                    "(Canvas or DOM with touch + keyboard controls, zero external URLs) that run live in NanoChat's offline WebView. ",
            )
            if (request.interactionMode == CodeInteractionMode.CODE) {
                append("Use `@miniapp` (recommended for complete offline apps/games) or `writeFile` + `verifyMiniApp`. ")
            }
            append(
                "`runPython` executes headless Python 3 stdlib only (no pygame, tkinter, numpy, or GUI) — use Python for scripts, algorithms, tests, data processing, or `.svg` charts.",
            )

            append("\n\n## Mode: ").append(request.interactionMode.label).append('\n')
            when (request.interactionMode) {
                CodeInteractionMode.ASK -> {
                    append(
                        "You are in read-only Ask mode. Answer questions, explain architecture, and review code using read-only tools when helpful. " +
                            "If the question can be answered directly without reading files, reply immediately with zero tool calls. " +
                            "Never claim to have edited files or executed code.",
                    )
                }
                CodeInteractionMode.PLAN -> {
                    val customHandles = subagentStore.customSubagents.value.map { it.handle }
                    append(
                        "You are in read-only Plan mode. Explore relevant workspace files only if the workspace has files, then call `submitPlan` once. " +
                            "Make `designSpec` rich and concrete, never a minimal skeleton: for 2D games specify 4+ varied platforms, collectible coins/gems with score, at least 1 patrolling enemy or hazard, a win goal flag, a HUD with score/lives and a `<button>` Restart, `NanoKit.canvas('c', 360, 240)`, and `NanoKit.controls('pad', 'platformer')` reading `pad.left`/`pad.right`/`pad.jump` directly; for Python/code tasks specify module interfaces, functions, and test assertions. " +
                            "For interactive HTML5 games/apps ALWAYS output AT MOST 2 steps: step 1 (`assignee: miniapp`, `files: [app.html]`) builds the COMPLETE playable app in one pass, and step 2 (`assignee: reviewer`, `files: [app.html]`) verifies controls, visuals, and gameplay. NEVER split one `.html` file across multiple `miniapp` build steps; otherwise keep `steps` to 1 to 3 coarse deliverable steps. " +
                            "On every step set `assignee` (plain handle without `@`: `miniapp`, `coder`, `reviewer`, `explore`",
                    )
                    if (customHandles.isNotEmpty()) {
                        append(", or custom: ").append(customHandles.joinToString(", "))
                    }
                    append(
                        ") and an objective `acceptanceCheck`. " +
                            "Do not attempt to edit files or run code — once `submitPlan` succeeds, your turn ends and the user can approve the plan to implement it in Code mode.",
                    )
                    val plannerHint = MiniAppRag.plannerHint(request.userMessage)
                    if (plannerHint.isNotBlank()) {
                        append("\n\n").append(plannerHint)
                    }
                }
                CodeInteractionMode.CODE -> {
                    append(
                        "You are an autonomous on-device coding assistant. Answer conversational or conceptual questions directly without calling unnecessary tools. " +
                            "When making code changes: inspect existing files with `readFile` first, prefer surgical `editFile` for small changes and `writeFile` for new files, " +
                            "verify `.py` code with `runPython` (checking imports & logic), and verify `.html` apps with `verifyMiniApp` or `@miniapp`. " +
                            "Report exact modified files and verification outputs.",
                    )
                }
            }

            val approvedPlan = request.approvedPlan
            if (approvedPlan != null) {
                append("\n\n## Approved Plan\n")
                append("Title: ").append(approvedPlan.title).append('\n')
                if (approvedPlan.summary.isNotBlank()) {
                    append("Summary: ").append(approvedPlan.summary).append('\n')
                }
                if (approvedPlan.designSpec.isNotBlank()) {
                    append("Design Spec: ").append(PromptFormat.clamp(approvedPlan.designSpec.trim(), 500).first).append('\n')
                }
                for (step in approvedPlan.steps) {
                    append("- [").append(step.status).append("] (").append(step.id).append(") ").append(step.title)
                    if (step.files.isNotEmpty()) {
                        append(" [").append(step.files.joinToString(", ")).append(']')
                    }
                    val incomplete = step.status != CodePlanStep.STATUS_DONE &&
                        step.status != CodePlanStep.STATUS_SKIPPED
                    if (incomplete && step.details.isNotBlank()) {
                        append(" — ").append(PromptFormat.clamp(step.details.trim(), 160).first)
                    }
                    append('\n')
                }
                if (request.interactionMode == CodeInteractionMode.CODE) {
                    append(
                        "If the user's message continues this plan, execute the remaining incomplete steps in order. " +
                            "Batch `updatePlanStep` with file/verify calls or call `updatePlanStep` only when marking a step done or failed — " +
                            "do not waste separate turns solely to mark a step `in_progress`. Verify your code before finishing. " +
                            "Ignore this plan if the user asks an unrelated question.",
                    )
                }
            }

            if (availableSubagents.isNotEmpty()) {
                append("\n\n## Subagents\n")
                append("Available specialist subagents (callable via `invokeSubagent` or direct `@handle` mention):\n")
                for (sub in availableSubagents) {
                    append("- `@").append(sub.handle).append("` (").append(sub.permissionTier.label).append("): ")
                    append(sub.description.take(120)).append('\n')
                }
            }

            val extra = request.systemPrompt?.trim()
            if (!extra.isNullOrEmpty()) {
                append("\n\n## Additional Instructions\n")
                append(PromptFormat.clamp(extra, 1_000).first)
            }
        }
    }

    private fun buildWrapUpPrompt(
        toolRounds: List<ToolRoundExchange>,
        touchedPaths: List<String>,
        plan: CodePlan?,
    ): String = buildString {
        append("Tool call budget reached for this turn. Do not call any tools. ")
        append("Summarize cleanly what you completed, which files were modified or verified, and what remains (if anything).\n")
        if (touchedPaths.isNotEmpty()) {
            append("Modified files this turn: ").append(touchedPaths.joinToString(", ")).append('\n')
        }
        if (plan != null && plan.steps.isNotEmpty()) {
            val done = plan.steps.count { it.status == CodePlanStep.STATUS_DONE }
            val remaining = plan.steps.filter {
                it.status != CodePlanStep.STATUS_DONE && it.status != CodePlanStep.STATUS_SKIPPED
            }
            append("Plan progress: ").append(done).append('/').append(plan.steps.size).append(" steps done.")
            if (remaining.isNotEmpty()) {
                append(" Remaining: ").append(remaining.joinToString("; ") { "(${it.id}) ${it.title}" })
            }
            append('\n')
        }
        val digest = CodeSubagentRunner.formatToolRoundsDigest(toolRounds, maxChars = 3_200)
        if (digest.isNotBlank()) {
            append("\nTool execution log:\n").append(digest)
        }
    }

    private fun buildCreatedPlanSummary(plan: CodePlan): String = buildString {
        append("Created plan **").append(plan.title).append("** (").append(plan.steps.size)
        append(if (plan.steps.size == 1) " step" else " steps").append(").")
        if (plan.summary.isNotBlank()) {
            append("\n\n").append(plan.summary)
        }
        append("\n\nTap **Approve & Implement** on the plan card to switch to Code mode and start building.")
    }

    private fun buildDeterministicTurnFallback(
        plan: CodePlan?,
        changes: List<FileChangeSnapshot>,
        toolCallsCount: Int,
        hitRoundLimit: Boolean,
        maxWorkRounds: Int,
    ): String = buildString {
        if (changes.isNotEmpty()) {
            append("Updated files:\n")
            for (c in changes) {
                append("- `").append(c.path).append("` (").append(c.operation.lowercase())
                append(", +").append(c.addedLines).append("/-").append(c.removedLines).append(")\n")
            }
        } else if (toolCallsCount > 0) {
            append("Completed ").append(toolCallsCount)
            append(if (toolCallsCount == 1) " tool call" else " tool calls").append(" with no file changes.\n")
        }

        if (plan != null && plan.steps.isNotEmpty()) {
            val done = plan.steps.count { it.status == CodePlanStep.STATUS_DONE }
            append("\nPlan progress: ").append(done).append('/').append(plan.steps.size).append(" steps done.")
            val remaining = plan.steps.filter {
                it.status != CodePlanStep.STATUS_DONE && it.status != CodePlanStep.STATUS_SKIPPED
            }
            if (remaining.isNotEmpty()) {
                append("\nRemaining steps:\n")
                for (s in remaining) {
                    append("- (").append(s.id).append(") ").append(s.title).append('\n')
                }
            }
        }

        if (hitRoundLimit) {
            if (isNotEmpty() && !endsWith('\n')) append('\n')
            if (isNotEmpty()) append('\n')
            append("Reached the tool-round limit ($maxWorkRounds rounds) for this turn. Send \"continue\" to finish any remaining steps.")
        }
    }.trim()

    private fun ensureTrailingUserTurn(history: List<Turn>, userMessage: String): List<Turn> {
        val clean = userMessage.trim()
        val last = history.lastOrNull()
        if (last != null && last.role == Role.USER && last.text.trim() == clean) {
            return history
        }
        return history + Turn(Role.USER, userMessage)
    }

    private suspend fun finalizeAndPersistChanges(
        conversationId: Long,
        mutationTracker: TurnMutationTracker,
    ): TurnChangeSnapshot? {
        val changes = mutationTracker.buildSnapshots()
        if (changes.isEmpty()) return null
        val snapshot = TurnChangeSnapshot(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            workspaceId = backend.workspaceId,
            timestamp = System.currentTimeMillis(),
            summary = buildChangesSummary(changes),
            changes = changes,
            reverted = false,
        )
        if (turnSnapshotStore != null) {
            try {
                turnSnapshotStore.save(snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep turn outcome intact even if snapshot persistence fails
            }
        }
        return snapshot
    }

    private suspend fun reconcileFinalHtmlCards(
        rawCards: List<ActionCard>,
        snapshot: TurnChangeSnapshot?,
    ): Map<String, ActionCard?> {
        val candidatePaths = LinkedHashSet<String>()
        if (snapshot != null) {
            for (change in snapshot.changes) {
                if (CodeTools.isHtmlPath(change.path)) {
                    candidatePaths += CodePathPolicy.normalizeRelativePath(change.path, allowHidden = false)
                        ?: change.path
                }
            }
        }
        val latestRawMiniAppByPath = LinkedHashMap<String, ActionCard>()
        for (card in rawCards) {
            if (card.kind == ActionCardKind.MINI_APP) {
                val rawKey = card.params["filename"] ?: card.title
                val key = CodePathPolicy.normalizeRelativePath(rawKey, allowHidden = false) ?: rawKey
                latestRawMiniAppByPath[key] = card
                if (CodeTools.isHtmlPath(key)) {
                    candidatePaths += key
                }
            }
        }
        if (candidatePaths.isEmpty()) return emptyMap()

        val result = LinkedHashMap<String, ActionCard?>(candidatePaths.size)
        for (path in candidatePaths) {
            val onDisk = backend.readFile(path)
            if (onDisk == null) {
                result[path] = null
                continue
            }
            val validation = MiniAppHtml.validate(onDisk, fallbackTitle = path)
            if (!validation.ok || validation.html.isBlank()) {
                result[path] = null
                continue
            }
            val existingCard = latestRawMiniAppByPath[path]
            val clampedHtml = PromptFormat.clamp(validation.html, MiniAppHtml.MAX_HTML_CHARS).first
            val verified = if (existingCard != null && existingCard.params["html"] == clampedHtml) {
                existingCard.params["verified"] ?: "false"
            } else {
                "false"
            }
            result[path] = ActionCard(
                kind = ActionCardKind.MINI_APP,
                title = validation.title,
                subtitle = "Interactive mini-app · offline",
                params = mapOf(
                    "html" to clampedHtml,
                    "filename" to path,
                    "title" to validation.title,
                    "verified" to verified,
                ),
            )
        }
        return result
    }

    private fun assembleFinalCards(
        rawCards: List<ActionCard>,
        planHolder: MutablePlanHolder,
        snapshot: TurnChangeSnapshot?,
        reconciledMiniAppCards: Map<String, ActionCard?>? = null,
    ): List<ActionCard> {
        val out = mutableListOf<ActionCard>()

        // Keep latest MINI_APP card per filename so iterative edits show one runnable card
        val latestMiniAppByFile = LinkedHashMap<String, ActionCard>()
        val latestSvgByFile = LinkedHashMap<String, ActionCard>()
        val otherCards = mutableListOf<ActionCard>()

        for (card in rawCards) {
            when (card.kind) {
                ActionCardKind.CODE_PLAN -> Unit // Re-emitted once from planHolder below
                ActionCardKind.FILE_CHANGES -> Unit // Re-emitted once from snapshot below
                ActionCardKind.MINI_APP -> {
                    val rawKey = card.params["filename"] ?: card.title
                    val key = CodePathPolicy.normalizeRelativePath(rawKey, allowHidden = false) ?: rawKey
                    latestMiniAppByFile[key] = card
                }
                ActionCardKind.SVG_CHART -> {
                    val key = card.params["filename"] ?: card.title
                    latestSvgByFile[key] = card
                }
                else -> otherCards += card
            }
        }

        if (reconciledMiniAppCards != null) {
            for ((path, cardOrNull) in reconciledMiniAppCards) {
                if (cardOrNull == null) {
                    latestMiniAppByFile.remove(path)
                } else {
                    latestMiniAppByFile[path] = cardOrNull
                }
            }
        }

        out += latestMiniAppByFile.values
        out += latestSvgByFile.values
        if (planHolder.wasUpdated && planHolder.currentPlan != null) {
            out += CodeTools.buildPlanCard(planHolder.currentPlan!!)
        }
        out += otherCards
        if (snapshot != null) {
            out += buildFileChangesCard(snapshot)
        }
        return out
    }

    private fun buildFileChangesCard(snapshot: TurnChangeSnapshot): ActionCard {
        val count = snapshot.changes.size
        val totalAdded = snapshot.changes.sumOf { it.addedLines }
        val totalRemoved = snapshot.changes.sumOf { it.removedLines }
        val title = if (count == 1) "1 file changed" else "$count files changed"
        val subtitle = "+$totalAdded / -$totalRemoved · ${snapshot.changes.take(3).joinToString(", ") { it.path }}"
        return ActionCard(
            kind = ActionCardKind.FILE_CHANGES,
            title = title,
            subtitle = subtitle.take(120),
            params = FileChangesJson.encodeSummaryParams(snapshot),
        )
    }

    private fun buildChangesSummary(changes: List<FileChangeSnapshot>): String {
        val totalAdded = changes.sumOf { it.addedLines }
        val totalRemoved = changes.sumOf { it.removedLines }
        val paths = changes.joinToString(", ") { it.path }
        return "${changes.size} file(s) (+$totalAdded/-$totalRemoved): $paths".take(240)
    }
}
