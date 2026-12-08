package dev.nanochat.code.agent

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.NanoException
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.Role
import dev.nanochat.ai.ToolResponseRecord
import dev.nanochat.ai.ToolRoundExchange
import dev.nanochat.ai.Turn
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.agent.AgentLlmResponse
import dev.nanochat.ai.agent.AgentSchemas
import dev.nanochat.ai.agent.AgentToolCall
import dev.nanochat.ai.embeddings.EmbeddingIndexStore
import dev.nanochat.ai.embeddings.TextEmbedder
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.miniapp.MiniAppRag
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.miniapp.MiniAppValidationResult
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.sandbox.OutputScraper
import dev.nanochat.ai.search.WebSearch
import dev.nanochat.ai.tools.toFunctionArgValues
import dev.nanochat.code.subagents.BUILT_IN_SUBAGENTS
import dev.nanochat.code.subagents.SubagentDefinition
import dev.nanochat.code.subagents.SubagentModelChoice
import dev.nanochat.code.subagents.SubagentPermissionTier
import dev.nanochat.code.subagents.SubagentRunStatus
import dev.nanochat.code.subagents.SubagentRunTrace
import dev.nanochat.code.subagents.SubagentRunTraceJson
import dev.nanochat.code.subagents.ToolCallLogEntry
import dev.nanochat.code.workspace.CodePathPolicy
import dev.nanochat.code.workspace.CodeWorkspaceBackend
import dev.nanochat.code.workspace.FileChangeSnapshot
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** Result returned by a single-shot structured `@reviewer` verification pass. */
internal data class StructuredReviewResult(
    val passed: Boolean,
    val summary: String,
    val feedback: String,
    val trace: SubagentRunTrace,
    val card: ActionCard,
)

/**
 * Executes a single [SubagentDefinition] sequentially in an isolated context window,
 * logging all tool calls and returning a structured [SubagentRunTrace] plus artifacts.
 */
class CodeSubagentRunner(
    private val llm: CodeLlm,
    private val backend: CodeWorkspaceBackend,
    private val sandbox: CodeSandbox? = null,
    private val miniAppVerifier: MiniAppRuntimeVerifier? = null,
    private val embeddingClient: TextEmbedder? = null,
    private val embeddingIndex: EmbeddingIndexStore? = null,
    private val config: CodeRunnerConfig = CodeRunnerConfig(),
) {
    suspend fun run(
        definition: SubagentDefinition,
        task: String,
        parentMode: NanoMode,
        parentThinking: Boolean,
        mutationTracker: TurnMutationTracker,
        approvalController: TurnApprovalController,
        webSearch: WebSearch? = null,
        urlFetchEnabled: Boolean = false,
        onProgress: suspend (activity: String) -> Unit = {},
    ): SubagentInvocationOutcome {
        val runId = UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        val effectiveMode = resolveEffectiveMode(definition.modelChoice, parentMode)
        val cleanTask = task.trim().ifEmpty { "Inspect the workspace and report your findings." }

        return try {
            if (definition.handle == MINIAPP_HANDLE || definition.id == BUILTIN_MINIAPP_ID) {
                runMiniAppTask(
                    task = cleanTask,
                    parentMode = parentMode,
                    thinkingOnFirstAttempt = parentThinking,
                    mutationTracker = mutationTracker,
                    approvalController = approvalController,
                    onProgress = onProgress,
                    definition = definition,
                )
            } else {
                runToolLoopSubagent(
                    runId = runId,
                    startedAt = startedAt,
                    definition = definition,
                    task = cleanTask,
                    effectiveMode = effectiveMode,
                    thinking = parentThinking,
                    mutationTracker = mutationTracker,
                    approvalController = approvalController,
                    webSearch = webSearch,
                    urlFetchEnabled = urlFetchEnabled,
                    onProgress = onProgress,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            val errMsg = e.message?.takeIf { it.isNotBlank() } ?: "Subagent '@${definition.handle}' failed."
            val trace = SubagentRunTrace(
                runId = runId,
                subagentHandle = definition.handle,
                displayName = definition.displayName,
                permissionTier = definition.permissionTier,
                modelUsed = effectiveMode.label,
                task = cleanTask,
                status = SubagentRunStatus.FAILED,
                durationMs = elapsed,
                report = "Subagent @${definition.handle} failed: $errMsg",
            )
            SubagentInvocationOutcome(
                trace = trace,
                actionCards = listOf(buildSubagentCard(trace)),
            )
        }
    }

    private suspend fun resolveEffectiveMode(
        choice: SubagentModelChoice,
        parentMode: NanoMode,
    ): NanoMode = when (choice) {
        SubagentModelChoice.FAST -> if (llm.isModeReady(NanoMode.FAST)) NanoMode.FAST else NanoMode.FULL
        SubagentModelChoice.FULL -> NanoMode.FULL
        SubagentModelChoice.INHERIT -> parentMode
    }

    // -------------------------------------------------------------------------
    // Specialized MiniAppBuilder Subagent (RAG + WebView Verify + Auto-Repair)
    // -------------------------------------------------------------------------

    private data class ScoredMiniAppCandidate(
        val html: String,
        val title: String,
        val score: Int,
        val validation: MiniAppValidationResult,
        val runtime: MiniAppRuntimeCheckResult?,
    )

    internal suspend fun runMiniAppTask(
        task: String,
        designSpec: String = "",
        preferredTargetPath: String? = null,
        initialFeedback: String? = null,
        parentMode: NanoMode,
        thinkingOnFirstAttempt: Boolean = false,
        captureScreenshot: Boolean = false,
        maxAttempts: Int = MAX_MINIAPP_ATTEMPTS,
        mutationTracker: TurnMutationTracker,
        approvalController: TurnApprovalController,
        onProgress: suspend (activity: String) -> Unit = {},
        definition: SubagentDefinition = DEFAULT_MINIAPP_DEFINITION,
    ): SubagentInvocationOutcome {
        val runId = UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        val effectiveMode = resolveEffectiveMode(definition.modelChoice, parentMode)
        val cleanTask = task.trim().ifEmpty { "Build a responsive offline HTML mini-app." }

        return try {
            val normalizedPreferred = preferredTargetPath
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { CodePathPolicy.normalizeRelativePath(it, allowHidden = false) }
                ?.takeIf { !CodePathPolicy.hasIgnoredSegment(it) && CodeTools.isHtmlPath(it) }
            val targetPath = normalizedPreferred ?: resolveMiniAppTargetPath(cleanTask)
            val existingHtml = backend.readFile(targetPath)
            val existingValid = existingHtml?.let { MiniAppHtml.validate(it, fallbackTitle = targetPath) }
            val ragQuery = if (designSpec.isNotBlank()) "$cleanTask\n$designSpec" else cleanTask
            val rag = MiniAppRag.retrieveForGoal(
                goal = ragQuery,
                hasExistingHtml = !existingHtml.isNullOrBlank(),
                maxChars = 1_900,
            )

            val systemPrompt = buildString {
                append(AgentSchemas.EXECUTOR_MINI_APP_SYSTEM_PROMPT)
                if (definition.instructions.isNotBlank()) {
                    append("\n\n## Subagent Role\n").append(definition.instructions.trim())
                }
                if (rag.promptBlock.isNotBlank()) {
                    append("\n\n").append(rag.promptBlock)
                }
            }

            val effectiveMaxAttempts = maxAttempts.coerceAtLeast(1)
            val toolCalls = mutableListOf<ToolCallLogEntry>()
            val thoughtsLog = StringBuilder()
            val modifiedFiles = LinkedHashSet<String>()
            var lastFailedHtml: String? = null
            var lastFeedback: String? = initialFeedback?.trim()?.takeIf { it.isNotEmpty() }
            var lastError: String? = null
            var lastRuntimeCheck: MiniAppRuntimeCheckResult? = null
            var bestCandidate: ScoredMiniAppCandidate? = null

            for (attempt in 1..effectiveMaxAttempts) {
                onProgress(
                    if (attempt == 1) {
                        "Building mini-app ($targetPath)"
                    } else {
                        "Repairing mini-app (attempt $attempt/$effectiveMaxAttempts)"
                    },
                )

                val userPrompt = buildMiniAppAttemptPrompt(
                    task = cleanTask,
                    designSpec = designSpec,
                    targetPath = targetPath,
                    existingHtml = existingHtml,
                    attempt = attempt,
                    lastFailedHtml = lastFailedHtml,
                    lastFeedback = lastFeedback,
                )

                val useThinking = if (attempt == 1) thinkingOnFirstAttempt else true
                val resp = generateWithThinkingFallback(
                    llm = llm,
                    request = CodeLlmRequest(
                        mode = effectiveMode,
                        thinking = useThinking,
                        systemPrompt = systemPrompt,
                        history = listOf(Turn(Role.USER, userPrompt)),
                        temperature = if (attempt == 1) 0.25f else 0.15f,
                        maxOutputTokens = if (useThinking) null else 4096,
                    ),
                )
                if (resp.thoughts.isNotBlank()) {
                    if (thoughtsLog.isNotEmpty()) thoughtsLog.append("\n\n")
                    thoughtsLog.append(resp.thoughts.trim())
                }

                val verifyStarted = System.currentTimeMillis()
                val validation = MiniAppHtml.validate(resp.text, fallbackTitle = targetPath)
                if (!validation.ok) {
                    if (validation.html.isNotBlank()) lastFailedHtml = validation.html
                    lastError = validation.errors.joinToString("; ")
                    lastFeedback = "Mini-app validation failed:\n${validation.errors.joinToString("\n")}\n" +
                        "Fix every issue and output one complete <!DOCTYPE html> inside ```html ... ```."
                    toolCalls += ToolCallLogEntry(
                        toolName = CodeTools.TOOL_VERIFY_MINI_APP,
                        argsSummary = "attempt=$attempt path=$targetPath",
                        resultSummary = "Static check failed: ${lastError.take(180)}",
                        ok = false,
                        durationMs = (System.currentTimeMillis() - verifyStarted).coerceAtLeast(0L),
                    )
                    continue
                }

                if (!existingHtml.isNullOrBlank() &&
                    !MiniAppHtml.hasExecutableChange(existingHtml, validation.html)
                ) {
                    lastFailedHtml = validation.html
                    lastError = "No executable code changes vs existing $targetPath (identical or comments-only)."
                    lastFeedback = "Your output made NO executable code changes compared to the previous $targetPath. " +
                        "Actually modify the JavaScript logic, event handlers, or HTML markup to satisfy: $cleanTask — " +
                        "then output one complete <!DOCTYPE html> inside ```html ... ```."
                    toolCalls += ToolCallLogEntry(
                        toolName = CodeTools.TOOL_VERIFY_MINI_APP,
                        argsSummary = "attempt=$attempt path=$targetPath",
                        resultSummary = lastError,
                        ok = false,
                        durationMs = (System.currentTimeMillis() - verifyStarted).coerceAtLeast(0L),
                    )
                    continue
                }

                val runtime = if (miniAppVerifier != null) {
                    onProgress("Testing $targetPath in WebView")
                    if (captureScreenshot) {
                        miniAppVerifier.verifyWithScreenshot(validation.html)
                    } else {
                        miniAppVerifier.verify(validation.html)
                    }
                } else {
                    null
                }
                lastRuntimeCheck = runtime
                val verifyMs = (System.currentTimeMillis() - verifyStarted).coerceAtLeast(0L)

                if (runtime != null && (!runtime.ok || runtime.jsErrors.isNotEmpty())) {
                    lastFailedHtml = validation.html
                    lastError = if (runtime.jsErrors.isNotEmpty()) {
                        "Runtime JS error: ${runtime.jsErrors.first()}"
                    } else {
                        "Headless WebView runtime check failed."
                    }
                    lastFeedback = if (runtime.jsErrors.isNotEmpty()) {
                        "Headless WebView runtime test caught JavaScript error(s):\n" +
                            "${runtime.jsErrors.joinToString("\n")}\n" +
                            "Fix all JS errors and output one complete <!DOCTYPE html> inside ```html ... ```."
                    } else {
                        "Headless WebView runtime test failed. Fix any runtime issues and output one complete <!DOCTYPE html> inside ```html ... ```."
                    }
                    toolCalls += ToolCallLogEntry(
                        toolName = CodeTools.TOOL_VERIFY_MINI_APP,
                        argsSummary = "attempt=$attempt path=$targetPath",
                        resultSummary = lastError.take(180),
                        ok = false,
                        durationMs = verifyMs,
                    )
                    continue
                }

                val blankCanvas = runtime != null &&
                    !runtime.skipped &&
                    runtime.canvasCount > 0 &&
                    runtime.canvasUniqueColors in 0..1
                if (blankCanvas) {
                    lastFailedHtml = validation.html
                    lastError = "Canvas rendered blank/monochrome (${runtime.canvasUniqueColors} color)."
                    lastFeedback = "Headless WebView rendered a blank or single-solid-color canvas (${runtime.canvasUniqueColors} color). " +
                        "Draw distinct background, objects, and HUD using literal hex colors or NanoKit.canvas, then output one complete <!DOCTYPE html> inside ```html ... ```."
                    toolCalls += ToolCallLogEntry(
                        toolName = CodeTools.TOOL_VERIFY_MINI_APP,
                        argsSummary = "attempt=$attempt path=$targetPath",
                        resultSummary = lastError,
                        ok = false,
                        durationMs = verifyMs,
                    )
                    continue
                }

                // Candidate passed hard gates (static valid + executable change + no JS errors + non-blank canvas).
                val candidateScore = scoreMiniAppCandidate(validation, runtime)
                if (bestCandidate == null || candidateScore >= bestCandidate.score) {
                    bestCandidate = ScoredMiniAppCandidate(
                        html = validation.html,
                        title = validation.title,
                        score = candidateScore,
                        validation = validation,
                        runtime = runtime,
                    )
                }

                val softIssueFeedback = if (attempt < effectiveMaxAttempts && runtime != null && !runtime.skipped) {
                    buildSoftRepairFeedback(runtime)
                } else {
                    null
                }
                if (softIssueFeedback != null) {
                    lastFailedHtml = validation.html
                    lastError = softIssueFeedback.first
                    lastFeedback = softIssueFeedback.second
                    toolCalls += ToolCallLogEntry(
                        toolName = CodeTools.TOOL_VERIFY_MINI_APP,
                        argsSummary = "attempt=$attempt path=$targetPath",
                        resultSummary = lastError.take(180),
                        ok = false,
                        durationMs = verifyMs,
                    )
                    continue
                }

                toolCalls += ToolCallLogEntry(
                    toolName = CodeTools.TOOL_VERIFY_MINI_APP,
                    argsSummary = "attempt=$attempt path=$targetPath",
                    resultSummary = "Verified '${validation.title}' (${validation.html.length} chars)",
                    ok = true,
                    durationMs = verifyMs,
                )
                lastError = null
                break
            }

            if (bestCandidate == null) {
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                val preservedNote = if (existingValid?.ok == true) {
                    " Existing valid $targetPath was preserved."
                } else {
                    ""
                }
                val failReport = "Could not produce a verified mini-app for $targetPath after $effectiveMaxAttempts attempt(s). " +
                    "Last issue: ${lastError ?: "unknown error"}.$preservedNote"
                val trace = SubagentRunTrace(
                    runId = runId,
                    subagentHandle = definition.handle,
                    displayName = definition.displayName,
                    permissionTier = definition.permissionTier,
                    modelUsed = effectiveMode.label,
                    task = cleanTask,
                    status = SubagentRunStatus.FAILED,
                    durationMs = elapsed,
                    report = failReport,
                    thoughts = thoughtsLog.toString().trim(),
                    toolCalls = toolCalls,
                )
                return SubagentInvocationOutcome(
                    trace = trace,
                    actionCards = listOf(buildSubagentCard(trace)),
                    latestMiniAppPath = targetPath,
                    latestMiniAppCheck = lastRuntimeCheck,
                )
            }

            val chosen = bestCandidate
            // Persist verified HTML respecting EditApprovalGate and TurnMutationTracker
            val before = backend.readFile(targetPath)
            val op = if (before == null) FileChangeSnapshot.OP_CREATE else FileChangeSnapshot.OP_EDIT
            val writeStarted = System.currentTimeMillis()
            val approved = approvalController.requestApprovalIfNeeded(
                path = targetPath,
                operation = op,
                before = before,
                after = chosen.html,
                summary = if (before == null) "Create mini-app $targetPath" else "Update mini-app $targetPath",
            )
            if (!approved) {
                toolCalls += ToolCallLogEntry(
                    toolName = CodeTools.TOOL_WRITE_FILE,
                    argsSummary = "path=$targetPath",
                    resultSummary = "User rejected edit to $targetPath.",
                    ok = false,
                    durationMs = (System.currentTimeMillis() - writeStarted).coerceAtLeast(0L),
                )
                val trace = SubagentRunTrace(
                    runId = runId,
                    subagentHandle = definition.handle,
                    displayName = definition.displayName,
                    permissionTier = definition.permissionTier,
                    modelUsed = effectiveMode.label,
                    task = cleanTask,
                    status = SubagentRunStatus.COMPLETED,
                    durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L),
                    report = "Verified mini-app '${chosen.title}', but user rejected saving changes to $targetPath.",
                    thoughts = thoughtsLog.toString().trim(),
                    toolCalls = toolCalls,
                )
                return SubagentInvocationOutcome(
                    trace = trace,
                    actionCards = listOf(buildSubagentCard(trace)),
                    latestMiniAppPath = targetPath,
                    latestMiniAppCheck = chosen.runtime,
                )
            }

            backend.writeFile(targetPath, chosen.html)
            mutationTracker.recordChange(path = targetPath, beforeIfFirst = before, after = chosen.html)
            modifiedFiles += targetPath
            toolCalls += ToolCallLogEntry(
                toolName = CodeTools.TOOL_WRITE_FILE,
                argsSummary = "path=$targetPath (${chosen.html.length} chars)",
                resultSummary = "Saved $targetPath",
                ok = true,
                durationMs = (System.currentTimeMillis() - writeStarted).coerceAtLeast(0L),
            )

            val isRuntimeClean = chosen.runtime == null || isMiniAppRuntimeClean(chosen.runtime)
            val miniAppCard = ActionCard(
                kind = ActionCardKind.MINI_APP,
                title = chosen.title,
                subtitle = "Interactive mini-app · offline",
                params = mapOf(
                    "html" to PromptFormat.clamp(chosen.html, MiniAppHtml.MAX_HTML_CHARS).first,
                    "filename" to targetPath,
                    "title" to chosen.title,
                    "verified" to isRuntimeClean.toString(),
                ),
            )
            val report = buildString {
                append("Built and verified '${chosen.title}' in `$targetPath` (${chosen.html.length} chars).")
                if (existingHtml != null) {
                    append(' ')
                    append(MiniAppHtml.summarizeEditDiff(existingHtml, chosen.html, maxChars = 280))
                }
            }
            val trace = SubagentRunTrace(
                runId = runId,
                subagentHandle = definition.handle,
                displayName = definition.displayName,
                permissionTier = definition.permissionTier,
                modelUsed = effectiveMode.label,
                task = cleanTask,
                status = SubagentRunStatus.COMPLETED,
                durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L),
                report = report,
                thoughts = thoughtsLog.toString().trim(),
                toolCalls = toolCalls,
                modifiedFiles = modifiedFiles.toList(),
            )
            SubagentInvocationOutcome(
                trace = trace,
                actionCards = listOf(miniAppCard, buildSubagentCard(trace)),
                latestMiniAppPath = targetPath,
                latestMiniAppCheck = chosen.runtime,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            val errMsg = e.message?.takeIf { it.isNotBlank() } ?: "Subagent '@${definition.handle}' failed."
            val trace = SubagentRunTrace(
                runId = runId,
                subagentHandle = definition.handle,
                displayName = definition.displayName,
                permissionTier = definition.permissionTier,
                modelUsed = effectiveMode.label,
                task = cleanTask,
                status = SubagentRunStatus.FAILED,
                durationMs = elapsed,
                report = "Subagent @${definition.handle} failed: $errMsg",
            )
            SubagentInvocationOutcome(
                trace = trace,
                actionCards = listOf(buildSubagentCard(trace)),
            )
        }
    }

    private fun buildSoftRepairFeedback(runtime: MiniAppRuntimeCheckResult): Pair<String, String>? {
        val issues = mutableListOf<String>()
        val hints = mutableListOf<String>()

        val uiErrorWarning = runtime.warnings.firstOrNull { it.startsWith("UI displayed runtime error text") }
        if (uiErrorWarning != null) {
            issues += uiErrorWarning
            hints += "Guard division by zero, numeric input parsing, and missing DOM/state values so the UI never displays NaN, undefined, Infinity, or Error text."
        }
        val noReactivity = runtime.interactiveCount > 0 &&
            !runtime.domChanged &&
            !runtime.canvasChanged &&
            runtime.warnings.any { it.contains("no visible DOM or canvas change", ignoreCase = true) }
        if (noReactivity) {
            issues += "Exercising controls produced no visible DOM or canvas change."
            hints += "Ensure games start running immediately (not paused), call draw() inside NanoKit.loop, and wire click/input/pointer handlers so interactions visibly update DOM or canvas."
        }
        if (runtime.canvasOverflowPx > 12 || runtime.horizontalOverflowPx > 12) {
            issues += "Mobile viewport overflow detected (horizontal=${runtime.horizontalOverflowPx}px, canvas=${runtime.canvasOverflowPx}px)."
            hints += "Use NanoKit.canvas and fluid CSS (width: 100%; max-width: 100%; no fixed element widths > 340px) so neither canvas nor page overflows horizontally."
        }
        if (runtime.touchControlIssues.isNotEmpty()) {
            issues += runtime.touchControlIssues.joinToString("; ")
            hints += "Replace non-button or touchstart-only controls with real <button> elements / NanoKit.controls('pad', ...) or pointerdown/pointerup/pointercancel handlers."
        }
        if (runtime.restartOk == false) {
            issues += "Restart/Reset button failed or left the canvas blank."
            hints += "Wire Restart/Reset to cleanly reset all game/app state without JS errors, redraw immediately, and restart NanoKit.loop."
        }

        if (issues.isEmpty()) return null
        val summary = issues.first()
        val promptFeedback = buildString {
            append("Headless WebView QA found issue(s) to repair:\n")
            for (issue in issues) {
                append("- ").append(issue).append('\n')
            }
            append("\nHow to fix:\n")
            for (hint in hints) {
                append("- ").append(hint).append('\n')
            }
            append("Output one complete <!DOCTYPE html> inside ```html ... ```.")
        }
        return summary to promptFeedback
    }

    private fun isMiniAppRuntimeClean(runtime: MiniAppRuntimeCheckResult): Boolean {
        val blankCanvas = !runtime.skipped &&
            runtime.canvasCount > 0 &&
            runtime.canvasUniqueColors in 0..1
        val uiErrors = runtime.warnings.any { it.startsWith("UI displayed runtime error text") }
        val overflowBad = runtime.canvasOverflowPx > 12 || runtime.horizontalOverflowPx > 12
        val restartFailed = runtime.restartOk == false
        return runtime.ok &&
            runtime.jsErrors.isEmpty() &&
            !blankCanvas &&
            !uiErrors &&
            !overflowBad &&
            !restartFailed &&
            runtime.touchControlIssues.isEmpty()
    }

    private suspend fun resolveMiniAppTargetPath(task: String): String {
        val mentioned = HTML_FILE_MENTION_REGEX.find(task)?.groupValues?.get(1)
        if (!mentioned.isNullOrBlank()) {
            val normalized = CodePathPolicy.normalizeRelativePath(mentioned, allowHidden = false)
            if (normalized != null && !CodePathPolicy.hasIgnoredSegment(normalized)) {
                return normalized
            }
        }
        if (backend.exists(MiniAppHtml.DEFAULT_FILENAME)) {
            return MiniAppHtml.DEFAULT_FILENAME
        }
        val existingHtml = backend.findFiles("*.html", maxMatches = 5).firstOrNull()
        return existingHtml ?: MiniAppHtml.DEFAULT_FILENAME
    }

    private fun buildMiniAppAttemptPrompt(
        task: String,
        designSpec: String,
        targetPath: String,
        existingHtml: String?,
        attempt: Int,
        lastFailedHtml: String?,
        lastFeedback: String?,
    ): String = buildString {
        append("## Task\n").append(task).append("\n\n")
        if (designSpec.isNotBlank()) {
            append("## Design Specification\n")
            append(PromptFormat.clamp(designSpec.trim(), if (attempt == 1) 1_800 else 1_000).first)
            append("\n\n")
        }
        append("## Target File\n").append(targetPath)
        if (!existingHtml.isNullOrBlank() && attempt == 1) {
            append("\n\n## Existing HTML ($targetPath)\n```html\n")
            append(MiniAppHtml.compactForPrompt(existingHtml, 6_000))
            append("\n```")
        }
        if (attempt == 1 && !lastFeedback.isNullOrBlank()) {
            append("\n\n## Review / QA Feedback to Address\n").append(lastFeedback)
            val errRag = MiniAppRag.retrieveForError(lastFeedback, maxChars = 600)
            if (errRag.promptBlock.isNotBlank()) {
                append("\n\n").append(errRag.promptBlock)
            }
        }
        if (attempt > 1 && !lastFeedback.isNullOrBlank()) {
            append("\n\n## Verification Feedback (Attempt ${attempt - 1})\n").append(lastFeedback)
            val errRag = MiniAppRag.retrieveForError(lastFeedback, maxChars = 600)
            if (errRag.promptBlock.isNotBlank()) {
                append("\n\n").append(errRag.promptBlock)
            }
            if (!lastFailedHtml.isNullOrBlank()) {
                append("\n\n## Previous HTML to Repair\n```html\n")
                append(MiniAppHtml.compactForPrompt(lastFailedHtml, 5_000))
                append("\n```")
            }
        }
        append("\n\nOutput ONLY one complete <!DOCTYPE html> document inside a single ```html code block.")
    }

    // -------------------------------------------------------------------------
    // Direct Artifact Coder (Zero-Tool Greenfield Python + Sandbox Verify)
    // -------------------------------------------------------------------------

    internal suspend fun runDirectArtifactCoder(
        definition: SubagentDefinition,
        task: String,
        designSpec: String = "",
        expectedFiles: List<String> = emptyList(),
        verificationHint: String = "",
        parentMode: NanoMode,
        thinkingOnRetry: Boolean = true,
        mutationTracker: TurnMutationTracker,
        approvalController: TurnApprovalController,
        onProgress: suspend (activity: String) -> Unit = {},
    ): SubagentInvocationOutcome? {
        val runId = UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        val effectiveMode = resolveEffectiveMode(definition.modelChoice, parentMode)
        val cleanTask = task.trim().ifEmpty { "Write and verify the requested Python module(s)." }

        return try {
            val systemPrompt = buildString {
                append("You write clean, self-contained workspace files with ZERO tool calls.\n")
                if (definition.instructions.isNotBlank()) {
                    append(definition.instructions.trim()).append("\n\n")
                }
                append("Output each file in its own fenced code block tagged with its relative path, for example:\n")
                append("```python path=solver.py\n# code...\n```\n")
                append(
                    "Python Sandbox Rules: headless Python 3 standard library only (no os, sys, open, pygame, tkinter, unittest, pytest, or network). " +
                        "Workspace FILES dict and read_file/write_file helpers are preloaded. " +
                        "Use plain `assert` statements or `def test_*():` functions so the code self-verifies cleanly.",
                )
            }

            val existingSnippets = buildMap {
                for (rawPath in expectedFiles.take(4)) {
                    val norm = CodePathPolicy.normalizeRelativePath(rawPath, allowHidden = false) ?: continue
                    val content = backend.readFile(norm) ?: continue
                    put(norm, content)
                }
            }

            val toolCallsLog = mutableListOf<ToolCallLogEntry>()
            val modifiedFiles = LinkedHashSet<String>()
            val thoughtsLog = StringBuilder()
            val extraCards = mutableListOf<ActionCard>()
            var latestCodeCard: ActionCard? = null
            var lastError: String? = null
            var lastOutputSummary: String? = null
            var verifiedSuccess = false

            for (attempt in 1..2) {
                val useThinking = if (attempt == 1) false else thinkingOnRetry
                onProgress(
                    if (attempt == 1) {
                        "Drafting files via @${definition.handle}"
                    } else {
                        "Repairing files via @${definition.handle}"
                    },
                )

                val userPrompt = buildDirectArtifactPrompt(
                    task = cleanTask,
                    designSpec = designSpec,
                    expectedFiles = expectedFiles,
                    verificationHint = verificationHint,
                    existingSnippets = existingSnippets,
                    attempt = attempt,
                    lastError = lastError,
                )

                val resp = generateWithThinkingFallback(
                    llm = llm,
                    request = CodeLlmRequest(
                        mode = effectiveMode,
                        thinking = useThinking,
                        systemPrompt = systemPrompt,
                        history = listOf(Turn(Role.USER, userPrompt)),
                        temperature = if (attempt == 1) 0.2f else 0.15f,
                        maxOutputTokens = if (useThinking) null else 4096,
                        declarations = emptyList(),
                    ),
                )
                if (resp.thoughts.isNotBlank()) {
                    if (thoughtsLog.isNotEmpty()) thoughtsLog.append("\n\n")
                    thoughtsLog.append(resp.thoughts.trim())
                }

                val parsedFiles = parseFencedArtifactFiles(resp.text, expectedFiles)
                if (parsedFiles.isEmpty()) {
                    return null
                }

                for ((path, content) in parsedFiles) {
                    val before = backend.readFile(path)
                    if (before != content) {
                        val op = if (before == null) FileChangeSnapshot.OP_CREATE else FileChangeSnapshot.OP_EDIT
                        val writeStarted = System.currentTimeMillis()
                        val approved = approvalController.requestApprovalIfNeeded(
                            path = path,
                            operation = op,
                            before = before,
                            after = content,
                            summary = if (before == null) "Create $path" else "Update $path",
                        )
                        if (!approved) {
                            toolCallsLog += ToolCallLogEntry(
                                toolName = CodeTools.TOOL_WRITE_FILE,
                                argsSummary = "path=$path",
                                resultSummary = "User rejected edit to $path.",
                                ok = false,
                                durationMs = (System.currentTimeMillis() - writeStarted).coerceAtLeast(0L),
                            )
                            val trace = SubagentRunTrace(
                                runId = runId,
                                subagentHandle = definition.handle,
                                displayName = definition.displayName,
                                permissionTier = definition.permissionTier,
                                modelUsed = effectiveMode.label,
                                task = cleanTask,
                                status = SubagentRunStatus.COMPLETED,
                                durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L),
                                report = "User rejected saving changes to $path.",
                                thoughts = thoughtsLog.toString().trim(),
                                toolCalls = toolCallsLog,
                                modifiedFiles = modifiedFiles.toList(),
                            )
                            val cards = buildList {
                                add(buildSubagentCard(trace))
                                latestCodeCard?.let { add(it) }
                                addAll(extraCards)
                            }
                            return SubagentInvocationOutcome(trace = trace, actionCards = cards)
                        }
                        backend.writeFile(path, content)
                        mutationTracker.recordChange(path = path, beforeIfFirst = before, after = content)
                        toolCallsLog += ToolCallLogEntry(
                            toolName = CodeTools.TOOL_WRITE_FILE,
                            argsSummary = "path=$path (${content.length} chars)",
                            resultSummary = "Wrote $path",
                            ok = true,
                            durationMs = (System.currentTimeMillis() - writeStarted).coerceAtLeast(0L),
                        )
                    }
                    modifiedFiles += path
                    if (path.endsWith(".svg", ignoreCase = true)) {
                        CodeTools.buildSvgCardIfValid(path, content)?.let { extraCards += it }
                    } else if (CodeTools.isHtmlPath(path)) {
                        CodeTools.verifyHtmlMiniApp(path, content, miniAppVerifier).card?.let { extraCards += it }
                    }
                }

                val pyFiles = parsedFiles.keys.filter { it.endsWith(".py", ignoreCase = true) }
                if (sandbox != null && pyFiles.isNotEmpty()) {
                    onProgress("Verifying Python in sandbox")
                    val verifyCode = buildPythonVerificationScript(parsedFiles, verificationHint)
                    val execStarted = System.currentTimeMillis()
                    val execResult = sandbox.execute(
                        CodeExecutionRequest(
                            code = verifyCode,
                            timeoutMs = config.sandboxTimeoutMs,
                            files = backend.readAllTextFiles(),
                        ),
                    )
                    val execMs = (System.currentTimeMillis() - execStarted).coerceAtLeast(0L)

                    for ((rawPath, fileContent) in execResult.writtenFiles) {
                        val norm = CodePathPolicy.normalizeRelativePath(rawPath, allowHidden = false) ?: continue
                        if (CodePathPolicy.hasIgnoredSegment(norm)) continue
                        if (fileContent.toByteArray(Charsets.UTF_8).size > CodePathPolicy.MAX_TEXT_FILE_BYTES) continue
                        val before = backend.readFile(norm)
                        if (before != fileContent) {
                            val op = if (before == null) FileChangeSnapshot.OP_CREATE else FileChangeSnapshot.OP_EDIT
                            val approved = approvalController.requestApprovalIfNeeded(
                                path = norm,
                                operation = op,
                                before = before,
                                after = fileContent,
                                summary = "Write $norm from Python",
                            )
                            if (!approved) continue
                            backend.writeFile(norm, fileContent)
                            mutationTracker.recordChange(path = norm, beforeIfFirst = before, after = fileContent)
                        }
                        modifiedFiles += norm
                        if (norm.endsWith(".svg", ignoreCase = true)) {
                            CodeTools.buildSvgCardIfValid(norm, fileContent)?.let { extraCards += it }
                        } else if (CodeTools.isHtmlPath(norm)) {
                            CodeTools.verifyHtmlMiniApp(norm, fileContent, miniAppVerifier).card?.let { extraCards += it }
                        }
                    }

                    val scraped = OutputScraper().process(verifyCode, execResult)
                    latestCodeCard = CodeTools.buildCodeRunCard(verifyCode, execResult, scraped)

                    if (execResult.ok) {
                        lastOutputSummary = scraped.text.ifBlank {
                            execResult.stdout.trim().ifBlank { "Python verification passed (${execResult.durationMs} ms)." }
                        }
                        toolCallsLog += ToolCallLogEntry(
                            toolName = CodeTools.TOOL_RUN_PYTHON,
                            argsSummary = "files=${pyFiles.joinToString(",")}",
                            resultSummary = lastOutputSummary.lineSequence().firstOrNull().orEmpty().take(140),
                            ok = true,
                            durationMs = execMs,
                        )
                        verifiedSuccess = true
                        lastError = null
                        break
                    } else {
                        val errText = execResult.error?.takeIf { it.isNotBlank() }
                            ?: execResult.stderr.takeIf { it.isNotBlank() }
                            ?: "Python verification failed."
                        lastError = errText
                        toolCallsLog += ToolCallLogEntry(
                            toolName = CodeTools.TOOL_RUN_PYTHON,
                            argsSummary = "files=${pyFiles.joinToString(",")}",
                            resultSummary = "Error: ${errText.take(140)}",
                            ok = false,
                            durationMs = execMs,
                        )
                    }
                } else {
                    verifiedSuccess = true
                    break
                }
            }

            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            val status = if (verifiedSuccess) SubagentRunStatus.COMPLETED else SubagentRunStatus.FAILED
            val report = if (verifiedSuccess) {
                buildString {
                    append("Wrote ${modifiedFiles.joinToString(", ") { "`$it`" }}.")
                    if (!lastOutputSummary.isNullOrBlank()) {
                        append("\n\n").append(PromptFormat.clamp(lastOutputSummary, 1_200).first)
                    }
                }
            } else {
                "Direct Python execution failed for ${modifiedFiles.joinToString(", ")}: ${lastError ?: "unknown error"}"
            }
            val trace = SubagentRunTrace(
                runId = runId,
                subagentHandle = definition.handle,
                displayName = definition.displayName,
                permissionTier = definition.permissionTier,
                modelUsed = effectiveMode.label,
                task = cleanTask,
                status = status,
                durationMs = elapsed,
                report = report,
                thoughts = thoughtsLog.toString().trim(),
                toolCalls = toolCallsLog,
                modifiedFiles = modifiedFiles.toList(),
            )
            val cards = buildList {
                add(buildSubagentCard(trace))
                latestCodeCard?.let { add(it) }
                addAll(extraCards)
            }
            SubagentInvocationOutcome(trace = trace, actionCards = cards)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            val errMsg = e.message?.takeIf { it.isNotBlank() } ?: "Subagent '@${definition.handle}' failed."
            val trace = SubagentRunTrace(
                runId = runId,
                subagentHandle = definition.handle,
                displayName = definition.displayName,
                permissionTier = definition.permissionTier,
                modelUsed = effectiveMode.label,
                task = cleanTask,
                status = SubagentRunStatus.FAILED,
                durationMs = elapsed,
                report = "Subagent @${definition.handle} failed: $errMsg",
            )
            SubagentInvocationOutcome(
                trace = trace,
                actionCards = listOf(buildSubagentCard(trace)),
            )
        }
    }

    private fun buildDirectArtifactPrompt(
        task: String,
        designSpec: String,
        expectedFiles: List<String>,
        verificationHint: String,
        existingSnippets: Map<String, String>,
        attempt: Int,
        lastError: String?,
    ): String = buildString {
        append("## Task\n").append(task)
        if (designSpec.isNotBlank()) {
            append("\n\n## Design Specification\n").append(PromptFormat.clamp(designSpec.trim(), 1_600).first)
        }
        if (expectedFiles.isNotEmpty()) {
            append("\n\n## Target File(s)\n").append(expectedFiles.joinToString(", "))
        }
        if (verificationHint.isNotBlank()) {
            append("\n\n## Acceptance / Verification Check\n").append(verificationHint.trim())
        }
        if (existingSnippets.isNotEmpty()) {
            append("\n\n## Existing File Context")
            for ((path, content) in existingSnippets) {
                append("\n### ").append(path).append("\n```\n")
                append(PromptFormat.clamp(content, 2_000).first)
                append("\n```")
            }
        }
        if (attempt > 1 && !lastError.isNullOrBlank()) {
            append("\n\n## Previous Sandbox Error (Attempt ${attempt - 1})\n")
            append(PromptFormat.clamp(lastError, 1_500).first)
            append("\nFix the error and re-output the complete corrected file(s) with ```lang path=... fences.")
        } else {
            append("\n\nOutput every file inside a fenced code block with `path=...` (e.g. ```python path=main.py).")
        }
    }

    // -------------------------------------------------------------------------
    // Single-Shot Structured Reviewer (@reviewer + submitVerdict)
    // -------------------------------------------------------------------------

    internal suspend fun runStructuredReview(
        definition: SubagentDefinition,
        goal: String,
        designSpec: String,
        stepTitle: String,
        acceptanceCheck: String,
        deterministicOk: Boolean,
        deterministicSummary: String,
        targetFileContents: Map<String, String>,
        screenshotPath: String? = null,
        parentMode: NanoMode,
        thinking: Boolean = false,
        onProgress: suspend (activity: String) -> Unit = {},
    ): StructuredReviewResult {
        val runId = UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        val effectiveMode = resolveEffectiveMode(definition.modelChoice, parentMode)
        val cleanDeterministic = deterministicSummary.trim().ifEmpty {
            if (deterministicOk) "Deterministic checks passed." else "Deterministic verification failed."
        }
        val reviewPrompt = buildStructuredReviewPrompt(
            goal = goal,
            designSpec = designSpec,
            stepTitle = stepTitle,
            acceptanceCheck = acceptanceCheck,
            deterministicOk = deterministicOk,
            deterministicSummary = cleanDeterministic,
            targetFileContents = targetFileContents,
            hasScreenshot = !screenshotPath.isNullOrBlank(),
        )
        val hasHtmlTarget = targetFileContents.keys.any { CodeTools.isHtmlPath(it) }
        val systemPrompt = buildString {
            append(
                if (hasHtmlTarget) {
                    AgentSchemas.VERIFIER_MINI_APP_SYSTEM_PROMPT
                } else {
                    AgentSchemas.VERIFIER_SYSTEM_PROMPT
                },
            )
            if (!definition.builtIn && definition.instructions.isNotBlank()) {
                append("\n\n## Reviewer Instructions\n").append(definition.instructions.trim())
            }
        }
        val images = listOfNotNull(screenshotPath?.takeIf { it.isNotBlank() })

        return try {
            onProgress("Reviewing via @${definition.handle}")
            val resp = generateWithThinkingFallback(
                llm = llm,
                request = CodeLlmRequest(
                    mode = effectiveMode,
                    thinking = thinking,
                    systemPrompt = systemPrompt,
                    history = listOf(Turn(Role.USER, reviewPrompt, images = images)),
                    temperature = 0.1f,
                    maxOutputTokens = if (thinking) null else 1024,
                    declarations = listOf(AgentSchemas.SUBMIT_VERDICT_TOOL),
                    guidanceLines = listOf(AgentSchemas.VERIFIER_GUIDANCE),
                ),
            )
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            val parsed = AgentSchemas.parseVerdict(resp.toAgentLlmResponse(), execOk = deterministicOk)
            val finalPassed = deterministicOk && parsed.passed
            val finalSummary = when {
                !deterministicOk && !parsed.summary.contains("fail", ignoreCase = true) &&
                    !parsed.summary.contains("error", ignoreCase = true) -> {
                    "$cleanDeterministic (${parsed.summary})".take(360)
                }
                else -> parsed.summary
            }
            val finalFeedback = when {
                finalPassed -> ""
                !deterministicOk -> {
                    val llmFeedback = parsed.feedback.trim()
                    if (llmFeedback.isBlank() ||
                        (llmFeedback == parsed.summary &&
                            !llmFeedback.contains("fail", ignoreCase = true) &&
                            !llmFeedback.contains("error", ignoreCase = true))
                    ) {
                        cleanDeterministic
                    } else {
                        "$cleanDeterministic\n$llmFeedback".trim()
                    }
                }
                else -> parsed.feedback.ifBlank { finalSummary }
            }
            val trace = SubagentRunTrace(
                runId = runId,
                subagentHandle = definition.handle,
                displayName = definition.displayName,
                permissionTier = definition.permissionTier,
                modelUsed = effectiveMode.label,
                task = "Review step: $stepTitle",
                status = if (finalPassed) SubagentRunStatus.COMPLETED else SubagentRunStatus.FAILED,
                durationMs = elapsed,
                report = if (finalPassed) finalSummary else "$finalSummary\n$finalFeedback".trim(),
                thoughts = resp.thoughts.trim(),
                toolCalls = listOf(
                    ToolCallLogEntry(
                        toolName = AgentSchemas.TOOL_SUBMIT_VERDICT,
                        argsSummary = "passed=$finalPassed",
                        resultSummary = finalSummary.take(160),
                        ok = finalPassed,
                        durationMs = elapsed,
                    ),
                ),
            )
            StructuredReviewResult(
                passed = finalPassed,
                summary = finalSummary,
                feedback = finalFeedback,
                trace = trace,
                card = buildSubagentCard(trace),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            val errMsg = e.message?.takeIf { it.isNotBlank() } ?: "Structured review failed."
            val summary = if (deterministicOk) "Review error: $errMsg" else cleanDeterministic
            val feedback = if (deterministicOk) errMsg else "$cleanDeterministic\n$errMsg"
            val trace = SubagentRunTrace(
                runId = runId,
                subagentHandle = definition.handle,
                displayName = definition.displayName,
                permissionTier = definition.permissionTier,
                modelUsed = effectiveMode.label,
                task = "Review step: $stepTitle",
                status = SubagentRunStatus.FAILED,
                durationMs = elapsed,
                report = "$summary\n$feedback".trim(),
            )
            StructuredReviewResult(
                passed = false,
                summary = summary,
                feedback = feedback,
                trace = trace,
                card = buildSubagentCard(trace),
            )
        }
    }

    internal fun buildStructuredReviewPrompt(
        goal: String,
        designSpec: String,
        stepTitle: String,
        acceptanceCheck: String,
        deterministicOk: Boolean,
        deterministicSummary: String,
        targetFileContents: Map<String, String>,
        hasScreenshot: Boolean,
    ): String = buildString {
        append("## Goal\n").append(PromptFormat.clamp(goal.trim(), 700).first)
        if (designSpec.isNotBlank()) {
            append("\n\n## Design Specification\n").append(PromptFormat.clamp(designSpec.trim(), 1_100).first)
        }
        append("\n\n## Step\n").append(stepTitle.trim())
        if (acceptanceCheck.isNotBlank()) {
            append("\n\n## Acceptance Check\n").append(acceptanceCheck.trim())
        }
        append("\n\n## Deterministic Checks\n")
        append("Status: ").append(if (deterministicOk) "PASSED" else "FAILED").append('\n')
        append(PromptFormat.clamp(deterministicSummary, 900).first)
        if (hasScreenshot) {
            append("\n\nAn offscreen WebView screenshot of the rendered UI is attached; verify visual layout, contrast, readability, and absence of clipping/overlap.")
        }
        if (targetFileContents.isNotEmpty()) {
            val totalBudget = 10_500
            val perFileBudget = (totalBudget / targetFileContents.size.coerceAtLeast(1)).coerceIn(1_600, 9_500)
            append("\n\n## Target Files")
            for ((path, content) in targetFileContents) {
                append("\n### ").append(path).append("\n```\n")
                val compacted = if (CodeTools.isHtmlPath(path)) {
                    MiniAppHtml.compactForPrompt(content, perFileBudget)
                } else {
                    PromptFormat.clamp(content, perFileBudget).first
                }
                append(compacted)
                append("\n```")
            }
        }
        if (targetFileContents.keys.any { CodeTools.isHtmlPath(it) }) {
            append(
                "\n\nVerify in the code and screenshot: (1) touch and keyboard controls actually move/update state in update() " +
                    "(e.g. pad.left/pad.right/pad.jump are read directly, never an unwired state.keys object or a key-map 3rd argument in NanoKit.controls), " +
                    "(2) all Design Specification features (platforms, coins/score, hazard/enemy, win goal, <button> Restart) are implemented and drawn, " +
                    "and (3) there is no overlapping/clipped layout or blank canvas.",
            )
        }
        append("\n\nCall ${AgentSchemas.TOOL_SUBMIT_VERDICT} with passed, summary, and feedback (if failed).")
    }

    // -------------------------------------------------------------------------
    // General Open Tool-Loop Subagent (explore, coder, reviewer, custom)
    // -------------------------------------------------------------------------

    private suspend fun runToolLoopSubagent(
        runId: String,
        startedAt: Long,
        definition: SubagentDefinition,
        task: String,
        effectiveMode: NanoMode,
        thinking: Boolean,
        mutationTracker: TurnMutationTracker,
        approvalController: TurnApprovalController,
        webSearch: WebSearch?,
        urlFetchEnabled: Boolean,
        onProgress: suspend (activity: String) -> Unit,
    ): SubagentInvocationOutcome {
        val registry = CodeTools.buildToolsForSubagent(
            tier = definition.permissionTier,
            backend = backend,
            mutationTracker = mutationTracker,
            approvalController = approvalController,
            sandbox = sandbox,
            miniAppVerifier = miniAppVerifier,
            embeddingClient = embeddingClient,
            embeddingIndex = embeddingIndex,
            webSearch = webSearch,
            urlFetchEnabled = urlFetchEnabled,
            sandboxTimeoutMs = config.sandboxTimeoutMs,
            outputScraper = OutputScraper(),
        )

        val workspaceSummary = backend.workspaceSummary(maxEntries = 40, maxChars = 1_600)
        val systemPrompt = buildString {
            append("## Subagent\n")
            append("You are ").append(definition.displayName).append(" (@").append(definition.handle).append(").\n")
            append(definition.instructions.trim())
            append("\n\n## Permissions\n")
            append(
                when (definition.permissionTier) {
                    SubagentPermissionTier.READ_ONLY -> "Read-only access. Inspect workspace files and report concise, accurate findings with exact paths and line numbers."
                    SubagentPermissionTier.READ_WRITE -> "Read and file-edit access. Read files before modifying them and prefer minimal editFile changes."
                    SubagentPermissionTier.FULL -> "Full workspace edit and Python sandbox access. Verify edits with runPython or verifyMiniApp when appropriate."
                },
            )
            if (definition.permissionTier == SubagentPermissionTier.FULL) {
                append("\n\n## Runtime Environment\n")
                append(
                    "`runPython` runs headless Python 3 stdlib only (no pygame, tkinter, numpy, pip, or GUI windows). " +
                        "Interactive UIs and 2D games should be self-contained offline `.html` files (Canvas/DOM) verified with `verifyMiniApp`.",
                )
            }
            append("\n\n## Workspace\n")
            append("Name: ").append(backend.displayName)
                .append(if (backend.isExternalSaf) " (linked device folder)\n" else " (managed workspace)\n")
            append(workspaceSummary)
        }

        val maxRounds = definition.maxToolRounds.coerceIn(1, 10)
        val toolRounds = mutableListOf<ToolRoundExchange>()
        val toolCallsLog = mutableListOf<ToolCallLogEntry>()
        val collectedCards = mutableListOf<ActionCard>()
        val collectedSources = mutableListOf<WebSource>()
        var latestSearchQuery: String? = null
        val modifiedFiles = LinkedHashSet<String>()
        val thoughtsLog = StringBuilder()
        var finalReport = ""

        val history = listOf(Turn(Role.USER, task))
        val useThinking = thinking

        for (round in 0 until maxRounds) {
            onProgress("Running @${definition.handle}")
            val compactedRounds = compactToolRounds(toolRounds, config.maxToolHistoryChars)
            val response = generateWithThinkingFallback(
                llm = llm,
                request = CodeLlmRequest(
                    mode = effectiveMode,
                    thinking = useThinking,
                    systemPrompt = systemPrompt,
                    history = history,
                    temperature = 0.2f,
                    maxOutputTokens = if (useThinking) null else 2048,
                    declarations = registry.declarations,
                    guidanceLines = registry.guidanceLines,
                    toolRounds = compactedRounds,
                ),
            )
            if (response.thoughts.isNotBlank()) {
                if (thoughtsLog.isNotEmpty()) thoughtsLog.append("\n\n")
                thoughtsLog.append(response.thoughts.trim())
            }
            if (response.toolCalls.isEmpty()) {
                finalReport = response.text.trim()
                break
            }

            val roundResponses = mutableListOf<ToolResponseRecord>()
            for (call in response.toolCalls) {
                val tool = registry.find(call.name)
                val argValues = toFunctionArgValues(call.args)
                val argsSummary = summarizeToolArgs(call.args)
                val callStarted = System.currentTimeMillis()
                onProgress(tool?.activityLabel(argValues) ?: "Running ${call.name}")

                val output = if (tool == null) {
                    dev.nanochat.ai.tools.ToolOutput(
                        mapOf("ok" to false, "error" to "Tool '${call.name}' is not available to @${definition.handle}."),
                    )
                } else {
                    try {
                        tool.execute(argValues)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        dev.nanochat.ai.tools.ToolOutput(
                            mapOf("ok" to false, "error" to (e.message ?: "Tool '${call.name}' failed.")),
                        )
                    }
                }

                val callMs = (System.currentTimeMillis() - callStarted).coerceAtLeast(0L)
                val callOk = (output.result["ok"] as? Boolean) ?: ("error" !in output.result)
                toolCallsLog += ToolCallLogEntry(
                    toolName = tool?.declaration?.name ?: call.name,
                    argsSummary = argsSummary,
                    resultSummary = summarizeToolResult(output.result),
                    ok = callOk,
                    durationMs = callMs,
                )

                // Track modified files attributed to this subagent call
                if (callOk) {
                    val toolCanonical = tool?.declaration?.name ?: call.name
                    if (toolCanonical == CodeTools.TOOL_WRITE_FILE ||
                        toolCanonical == CodeTools.TOOL_EDIT_FILE ||
                        toolCanonical == CodeTools.TOOL_DELETE_FILE
                    ) {
                        (output.result["path"] as? String)?.takeIf { it.isNotBlank() }?.let { modifiedFiles += it }
                    }
                    if (toolCanonical == CodeTools.TOOL_RUN_PYTHON) {
                        @Suppress("UNCHECKED_CAST")
                        (output.result["written_files"] as? List<*>)?.forEach { item ->
                            (item as? String)?.takeIf { it.isNotBlank() }?.let { modifiedFiles += it }
                        }
                    }
                }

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
            }
            toolRounds += ToolRoundExchange(calls = response.toolCalls, responses = roundResponses)
        }

        // If subagent spent all rounds on tools without a final prose report, do one tool-less wrap-up
        if (finalReport.isBlank() && toolRounds.isNotEmpty()) {
            onProgress("Summarizing @${definition.handle}")
            val digest = formatToolRoundsDigest(toolRounds, maxChars = 2_800)
            val wrapPrompt = buildString {
                append("Tool call budget reached. Do not call any tools. Summarize your findings and any modified files based on these tool results:\n")
                append(digest)
            }
            val wrapResp = try {
                generateWithThinkingFallback(
                    llm = llm,
                    request = CodeLlmRequest(
                        mode = effectiveMode,
                        thinking = false,
                        systemPrompt = systemPrompt,
                        history = history + Turn(Role.USER, wrapPrompt),
                        temperature = 0.2f,
                        maxOutputTokens = 1024,
                        declarations = emptyList(),
                        toolRounds = emptyList(),
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            finalReport = wrapResp?.text?.trim().orEmpty()
        }

        if (finalReport.isBlank()) {
            finalReport = if (toolCallsLog.isEmpty()) {
                "@${definition.handle} finished with no output."
            } else {
                "@${definition.handle} completed ${toolCallsLog.size} tool call(s)."
            }
        }

        val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        val trace = SubagentRunTrace(
            runId = runId,
            subagentHandle = definition.handle,
            displayName = definition.displayName,
            permissionTier = definition.permissionTier,
            modelUsed = effectiveMode.label,
            task = task,
            status = SubagentRunStatus.COMPLETED,
            durationMs = elapsed,
            report = finalReport,
            thoughts = thoughtsLog.toString().trim(),
            toolCalls = toolCallsLog,
            modifiedFiles = modifiedFiles.toList(),
        )
        val finalCards = buildList {
            add(buildSubagentCard(trace))
            addAll(collectedCards)
        }
        return SubagentInvocationOutcome(
            trace = trace,
            actionCards = finalCards,
            sources = collectedSources.distinctBy { it.url },
            searchQuery = latestSearchQuery,
        )
    }

    internal companion object {
        private const val MINIAPP_HANDLE = "miniapp"
        private const val BUILTIN_MINIAPP_ID = "builtin_miniapp"
        private const val MAX_MINIAPP_ATTEMPTS = 3
        private val DEFAULT_MINIAPP_DEFINITION: SubagentDefinition =
            BUILT_IN_SUBAGENTS.first { it.handle == MINIAPP_HANDLE }
        private val HTML_FILE_MENTION_REGEX = Regex(
            """([a-zA-Z0-9_./-]+\.html?)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val FENCED_ARTIFACT_REGEX = Regex("```([^\\n`]*)\\r?\\n([\\s\\S]*?)```")
        private val FENCE_PATH_ATTR_REGEX = Regex("""(?:^|\s)(?:path|file)\s*=\s*(?:"([^"]+)"|'([^']+)'|(\S+))""")
        private val COMMENT_FILE_MARKER_REGEX = Regex("""^\s*(?:#|//|<!--)\s*(?:file|path)\s*:\s*([A-Za-z0-9_./-]+)""")
        private val PYTHON_TEST_DEF_REGEX = Regex("""^def\s+(test_[A-Za-z0-9_]+)\s*\(\s*\)\s*:""", RegexOption.MULTILINE)
        private val PYTHON_ALLOWED_STDLIB_NAMES = setOf(
            "math", "cmath", "decimal", "fractions", "statistics", "random", "itertools", "functools",
            "operator", "collections", "heapq", "bisect", "array", "re", "json", "csv", "io", "string",
            "textwrap", "difflib", "datetime", "calendar", "hashlib", "hmac", "base64", "binascii",
            "struct", "unicodedata", "uuid", "copy", "pprint", "dataclasses", "enum", "typing", "abc",
            "numbers", "zlib", "gzip", "html", "graphlib", "zoneinfo", "urllib",
        )
        private val PYTHON_BLOCKED_NAMES = setOf(
            "java", "android", "chaquopy", "open", "eval", "exec", "compile", "input", "breakpoint",
            "globals", "locals", "vars", "getattr", "setattr", "delattr", "memoryview", "help", "exit", "quit",
        )
        private val PYTHON_IDENT_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*$")
        private val PRESERVED_CALL_ARG_KEYS = setOf(
            "path", "stepId", "step_id", "status", "handle", "pattern",
            "query", "prefix", "startLine", "endLine", "start_line", "end_line",
            "replaceAll", "replace_all",
        )

        private fun CodeLlmResponse.toAgentLlmResponse(): AgentLlmResponse =
            AgentLlmResponse(
                text = text,
                thoughts = thoughts,
                toolCalls = toolCalls.map { AgentToolCall(name = it.name, args = it.args) },
            )

        internal fun scoreMiniAppCandidate(
            validation: MiniAppValidationResult,
            runtime: MiniAppRuntimeCheckResult?,
        ): Int {
            var score = 0
            if (validation.ok) score += 100
            if (runtime == null || (runtime.ok && runtime.jsErrors.isEmpty())) {
                score += 50
            }
            val blankCanvas = runtime != null &&
                !runtime.skipped &&
                runtime.canvasCount > 0 &&
                runtime.canvasUniqueColors in 0..1
            if (blankCanvas) score -= 40
            if (runtime?.controlResponsive == true || runtime?.canvasChanged == true || runtime?.domChanged == true) {
                score += 20
            }
            if ((runtime?.canvasOverflowPx ?: 0) <= 12 && (runtime?.horizontalOverflowPx ?: 0) <= 12) {
                score += 15
            }
            when (runtime?.restartOk) {
                true -> score += 10
                false -> score -= 15
                null -> Unit
            }
            score -= 5 * (runtime?.touchControlIssues?.size ?: 0)
            val uiErrorsCount = runtime?.warnings?.count { it.startsWith("UI displayed runtime error text") } ?: 0
            score -= 20 * uiErrorsCount

            var richness = 0
            if (runtime != null && runtime.interactiveCount > 0) richness++
            if (runtime != null && runtime.controlsTested > 0) richness++
            if (runtime != null && runtime.bodyTextLength > 20) richness++
            if (validation.declaredIds.isNotEmpty()) richness++
            if ("NanoKit." in validation.html) richness++
            score += richness.coerceAtMost(5)
            return score
        }

        internal fun parseFencedArtifactFiles(
            rawText: String,
            fallbackFiles: List<String> = emptyList(),
        ): Map<String, String> {
            val normalizedFallbacks = fallbackFiles.mapNotNull(::sanitizeArtifactPath)
            val matches = FENCED_ARTIFACT_REGEX.findAll(rawText).toList()
            if (matches.isEmpty()) return emptyMap()

            val out = LinkedHashMap<String, String>()
            for (match in matches) {
                val header = match.groupValues[1].trim()
                val body = match.groupValues[2]
                if (body.isBlank()) continue
                if (body.toByteArray(Charsets.UTF_8).size > CodePathPolicy.MAX_TEXT_FILE_BYTES) continue

                val headerAttrPath = FENCE_PATH_ATTR_REGEX.find(header)?.let { attr ->
                    attr.groupValues[1].ifEmpty { attr.groupValues[2].ifEmpty { attr.groupValues[3] } }
                }
                val headerTokenPath = if (headerAttrPath == null) {
                    header.split(Regex("\\s+")).firstOrNull { token ->
                        '.' in token && !token.startsWith("-") && '=' !in token
                    }
                } else {
                    null
                }
                val precedingText = rawText.substring((match.range.first - 180).coerceAtLeast(0), match.range.first)
                val precedingLinePath = precedingText.lines()
                    .lastOrNull { it.isNotBlank() }
                    ?.let { COMMENT_FILE_MARKER_REGEX.find(it)?.groupValues?.get(1) }
                val firstBodyLinePath = body.lineSequence()
                    .firstOrNull { it.isNotBlank() }
                    ?.let { COMMENT_FILE_MARKER_REGEX.find(it)?.groupValues?.get(1) }

                val rawCandidatePath = headerAttrPath
                    ?: headerTokenPath
                    ?: precedingLinePath
                    ?: firstBodyLinePath
                    ?: if (matches.size == 1 && normalizedFallbacks.size == 1) normalizedFallbacks.single() else null

                val safePath = rawCandidatePath?.let(::sanitizeArtifactPath) ?: continue
                out[safePath] = body
            }
            return out
        }

        private fun sanitizeArtifactPath(rawPath: String): String? {
            val clean = rawPath.trim().trim('`', '"', '\'', ',', ';')
            val normalized = CodePathPolicy.normalizeRelativePath(clean, allowHidden = false) ?: return null
            if (CodePathPolicy.hasIgnoredSegment(normalized)) return null
            if (CodePathPolicy.isLikelyBinary(normalized)) return null
            return normalized
        }

        private fun toPythonModuleName(path: String): String? {
            if (!path.endsWith(".py", ignoreCase = true)) return null
            val parts = path.dropLast(3).split('/')
            val modParts = if (parts.size > 1 && parts.last() == "__init__") parts.dropLast(1) else parts
            if (modParts.isEmpty()) return null
            val valid = modParts.all { p ->
                PYTHON_IDENT_REGEX.matches(p) &&
                    p !in PYTHON_ALLOWED_STDLIB_NAMES &&
                    p !in PYTHON_BLOCKED_NAMES
            }
            return if (valid) modParts.joinToString(".") else null
        }

        private fun isPythonTestPath(path: String): Boolean {
            val name = path.substringAfterLast('/')
            return name.startsWith("test_") || name.endsWith("_test.py") || path.startsWith("tests/")
        }

        internal fun buildPythonVerificationScript(
            parsedFiles: Map<String, String>,
            verificationHint: String = "",
        ): String {
            val pyEntries = parsedFiles.entries.filter { it.key.endsWith(".py", ignoreCase = true) }
            if (pyEntries.isEmpty()) return "print('NO_PYTHON_FILES')"

            val testEntries = pyEntries.filter { isPythonTestPath(it.key) }
            val nonTestEntries = pyEntries.filterNot { isPythonTestPath(it.key) }

            // Single standalone script with __main__ / top-level assertions / write_file: execute directly so __main__ runs
            if (pyEntries.size == 1) {
                val (onlyPath, onlyCode) = pyEntries.single()
                val modName = toPythonModuleName(onlyPath)
                val testFns = PYTHON_TEST_DEF_REGEX.findAll(onlyCode).map { it.groupValues[1] }.toList()
                val hasMainOrDirectChecks = "__main__" in onlyCode ||
                    "assert " in onlyCode ||
                    "write_file(" in onlyCode ||
                    modName == null
                if (hasMainOrDirectChecks && testFns.isEmpty()) {
                    return onlyCode
                }
                if (hasMainOrDirectChecks && testFns.isNotEmpty()) {
                    return buildString {
                        append(onlyCode.trimEnd()).append('\n')
                        for (fn in testFns) {
                            append(fn).append("()\n")
                        }
                        append("print('VERIFIED_OK')\n")
                    }
                }
            }

            // If there is a single test file that uses __main__ / top-level asserts alongside module files
            if (testEntries.size == 1) {
                val (testPath, testCode) = testEntries.single()
                val testMod = toPythonModuleName(testPath)
                val testFns = PYTHON_TEST_DEF_REGEX.findAll(testCode).map { it.groupValues[1] }.toList()
                return buildString {
                    if (verificationHint.isNotBlank()) {
                        append("# Check: ").append(verificationHint.replace('\n', ' ').take(160)).append('\n')
                    }
                    for ((path, _) in nonTestEntries) {
                        toPythonModuleName(path)?.let { mod ->
                            append("import ").append(mod).append('\n')
                        }
                    }
                    if ("__main__" in testCode || testMod == null) {
                        append(testCode.trimEnd()).append('\n')
                        for (fn in testFns) {
                            append(fn).append("()\n")
                        }
                    } else {
                        append("import ").append(testMod).append('\n')
                        for (fn in testFns) {
                            append(testMod).append('.').append(fn).append("()\n")
                        }
                    }
                    append("print('ALL_TESTS_PASSED')\n")
                }
            }

            return buildString {
                if (verificationHint.isNotBlank()) {
                    append("# Check: ").append(verificationHint.replace('\n', ' ').take(160)).append('\n')
                }
                val verifiedMods = mutableListOf<String>()
                var mainFallbackCode: String? = null
                for ((path, code) in nonTestEntries + testEntries) {
                    val mod = toPythonModuleName(path)
                    if (mod != null) {
                        append("import ").append(mod).append('\n')
                        verifiedMods += mod
                        val testFns = PYTHON_TEST_DEF_REGEX.findAll(code).map { it.groupValues[1] }.toList()
                        for (fn in testFns) {
                            append(mod).append('.').append(fn).append("()\n")
                        }
                        if ("__main__" in code && mainFallbackCode == null) {
                            mainFallbackCode = code
                        }
                    } else if (mainFallbackCode == null) {
                        mainFallbackCode = code
                    }
                }
                if (mainFallbackCode != null && testEntries.isEmpty() && "__main__" in mainFallbackCode) {
                    append(mainFallbackCode.trimEnd()).append('\n')
                }
                append("print('PYTHON_CHECK_OK', ").append(verifiedMods.joinToString(", ") { "'$it'" }).append(")\n")
            }
        }

        internal fun buildSubagentCard(trace: SubagentRunTrace): ActionCard {
            val seconds = String.format(Locale.US, "%.1fs", trace.durationMs / 1000f)
            val subtitle = buildString {
                append("@").append(trace.subagentHandle)
                append(" · ").append(trace.toolCalls.size).append(if (trace.toolCalls.size == 1) " tool" else " tools")
                append(" · ").append(seconds)
            }
            return ActionCard(
                kind = ActionCardKind.SUBAGENT_RUN,
                title = "${trace.displayName} · ${trace.status.name.lowercase(Locale.ROOT).replaceFirstChar { it.uppercaseChar() }}",
                subtitle = subtitle,
                params = SubagentRunTraceJson.encodeToCardParams(trace),
            )
        }

        /**
         * Invokes [llm.generate] while guaranteeing `maxOutputTokens == null` whenever `thinking == true`,
         * retrying once without thinking if AICore returns [NanoException.Kind.OTHER] when combining
         * thinking with tool declarations on round 0, and retrying once with turn images stripped when
         * AICore returns [NanoException.Kind.OTHER] or [NanoException.Kind.TOO_LARGE] on image requests.
         */
        internal suspend fun generateWithThinkingFallback(
            llm: CodeLlm,
            request: CodeLlmRequest,
            onChunk: suspend (text: String, thoughts: String) -> Unit = { _, _ -> },
        ): CodeLlmResponse {
            val safeRequest = if (request.thinking && request.maxOutputTokens != null) {
                request.copy(maxOutputTokens = null)
            } else {
                request
            }
            val hasImages = safeRequest.history.any { it.images.isNotEmpty() }
            return try {
                llm.generate(safeRequest, onChunk)
            } catch (e: NanoException) {
                val canRetryWithoutThinking = e.kind == NanoException.Kind.OTHER &&
                    safeRequest.thinking &&
                    safeRequest.declarations.isNotEmpty() &&
                    safeRequest.toolRounds.isEmpty()
                if (canRetryWithoutThinking) {
                    val noThinkingReq = safeRequest.copy(thinking = false)
                    try {
                        llm.generate(noThinkingReq, onChunk)
                    } catch (e2: NanoException) {
                        val canStripAfterNoThink = hasImages &&
                            (e2.kind == NanoException.Kind.OTHER || e2.kind == NanoException.Kind.TOO_LARGE)
                        if (canStripAfterNoThink) {
                            llm.generate(
                                noThinkingReq.copy(history = stripTurnImages(noThinkingReq.history)),
                                onChunk,
                            )
                        } else {
                            throw e2
                        }
                    }
                } else {
                    val canStripImages = hasImages &&
                        (e.kind == NanoException.Kind.OTHER || e.kind == NanoException.Kind.TOO_LARGE)
                    if (canStripImages) {
                        llm.generate(
                            safeRequest.copy(
                                thinking = false,
                                history = stripTurnImages(safeRequest.history),
                            ),
                            onChunk,
                        )
                    } else {
                        throw e
                    }
                }
            }
        }

        private fun stripTurnImages(history: List<Turn>): List<Turn> =
            history.map { turn ->
                if (turn.images.isEmpty()) {
                    turn
                } else {
                    turn.copy(
                        text = turn.text + "\n[Screenshot omitted due to model/token limit]",
                        images = emptyList(),
                    )
                }
            }

        /**
         * Compacts older [ToolRoundExchange] payloads when accumulated chars exceed [maxTotalChars],
         * keeping the latest 2 rounds verbatim and trimming earlier tool call arguments and response values.
         */
        internal fun compactToolRounds(
            rounds: List<ToolRoundExchange>,
            maxTotalChars: Int,
        ): List<ToolRoundExchange> {
            if (rounds.size <= 2 || maxTotalChars <= 0) return rounds
            val totalChars = rounds.sumOf(::estimateRoundChars)
            if (totalChars <= maxTotalChars) return rounds

            val keepVerbatimFrom = (rounds.size - 2).coerceAtLeast(0)
            val olderCount = keepVerbatimFrom
            val recentChars = rounds.drop(keepVerbatimFrom).sumOf(::estimateRoundChars)
            val budgetForOlder = (maxTotalChars - recentChars).coerceAtLeast(olderCount * 200)
            val perRoundBudget = (budgetForOlder / olderCount.coerceAtLeast(1)).coerceAtLeast(180)

            return rounds.mapIndexed { idx, exchange ->
                if (idx >= keepVerbatimFrom) {
                    exchange
                } else {
                    val itemCount = (exchange.calls.size + exchange.responses.size).coerceAtLeast(1)
                    val perCallBudget = (perRoundBudget / itemCount).coerceAtLeast(120)
                    val perRespBudget = (perRoundBudget / itemCount).coerceAtLeast(120)
                    exchange.copy(
                        calls = exchange.calls.map { call ->
                            call.copy(args = compactCallArgs(call.args, perCallBudget))
                        },
                        responses = exchange.responses.map { resp ->
                            resp.copy(response = compactResponseMap(resp.response, perRespBudget))
                        },
                    )
                }
            }
        }

        private fun compactCallArgs(args: Map<String, Any?>, maxValueChars: Int): Map<String, Any?> {
            if (args.isEmpty()) return args
            val out = LinkedHashMap<String, Any?>(args.size)
            for ((k, v) in args) {
                if (v is String) {
                    if (k in PRESERVED_CALL_ARG_KEYS) {
                        out[k] = if (v.length > 240) {
                            v.take(240).trimEnd() + " ...[compacted: ${v.length} chars]"
                        } else {
                            v
                        }
                    } else if (v.length > maxValueChars) {
                        out[k] = v.take(maxValueChars.coerceAtMost(80)).trimEnd() + " ...[compacted: ${v.length} chars]"
                    } else {
                        out[k] = v
                    }
                } else {
                    out[k] = v
                }
            }
            return out
        }

        private fun estimateRoundChars(round: ToolRoundExchange): Int {
            var total = 0
            for (c in round.calls) {
                total += c.name.length + c.args.toString().length
            }
            for (r in round.responses) {
                total += r.name.length + r.response.toString().length
            }
            return total
        }

        private fun compactResponseMap(map: Map<String, Any>, maxFieldChars: Int): Map<String, Any> {
            val out = LinkedHashMap<String, Any>(map.size + 1)
            var trimmedAny = false
            for ((k, v) in map) {
                when (v) {
                    is String -> {
                        if (v.length > maxFieldChars) {
                            out[k] = v.take(maxFieldChars).trimEnd() + " ...[trimmed]"
                            trimmedAny = true
                        } else {
                            out[k] = v
                        }
                    }
                    is List<*> -> {
                        if (v.size > 8) {
                            out[k] = v.take(8)
                            trimmedAny = true
                        } else {
                            out[k] = v
                        }
                    }
                    else -> out[k] = v
                }
            }
            if (trimmedAny) {
                out["_compacted"] = true
            }
            return out
        }

        internal fun formatToolRoundsDigest(
            rounds: List<ToolRoundExchange>,
            maxChars: Int = 3_200,
        ): String {
            if (rounds.isEmpty() || maxChars <= 0) return ""
            val lines = buildList {
                for (round in rounds) {
                    round.calls.forEachIndexed { idx, call ->
                        val resp = call.id.takeIf { it.isNotBlank() }?.let { cid ->
                            round.responses.firstOrNull { it.id == cid }
                        } ?: round.responses.getOrNull(idx)
                        val argsSummary = summarizeToolArgs(call.args)
                        val resultSummary = if (resp != null) summarizeToolResult(resp.response) else "no response"
                        add("- ${call.name}($argsSummary) -> $resultSummary")
                    }
                }
            }
            if (lines.isEmpty()) return ""
            val joined = lines.joinToString("\n")
            if (joined.length <= maxChars) return joined

            val omittedPrefix = "... earlier tool calls omitted ...\n"
            val tailBudget = (maxChars - omittedPrefix.length).coerceAtLeast(120)
            val keptReversed = mutableListOf<String>()
            var used = 0
            for (line in lines.asReversed()) {
                val sep = if (keptReversed.isEmpty()) 0 else 1
                if (used + sep + line.length > tailBudget) break
                keptReversed += line
                used += sep + line.length
            }
            if (keptReversed.isEmpty()) {
                return PromptFormat.clamp(lines.last(), maxChars).first
            }
            return PromptFormat.clamp(omittedPrefix + keptReversed.asReversed().joinToString("\n"), maxChars).first
        }

        internal fun summarizeToolArgs(args: Map<String, Any?>): String {
            if (args.isEmpty()) return ""
            return args.entries.joinToString(", ") { (k, v) ->
                val raw = v?.toString().orEmpty().replace('\n', ' ')
                "$k=${raw.take(40)}"
            }.take(140)
        }

        internal fun summarizeToolResult(result: Map<String, Any>): String {
            val err = result["error"]?.toString()?.takeIf { it.isNotBlank() }
            if (err != null) return "Error: ${err.take(140)}"
            val path = result["path"]?.toString()
            val count = result["count"]?.toString()
            val stdout = result["stdout"]?.toString()?.trim()?.takeIf { it.isNotBlank() }
            val report = result["report"]?.toString()?.trim()?.takeIf { it.isNotBlank() }
            return when {
                report != null -> report.take(140)
                stdout != null -> stdout.lineSequence().firstOrNull().orEmpty().take(140)
                path != null && result["operation"] != null -> "${result["operation"]} $path"
                path != null && result["total_lines"] != null -> "Read $path (${result["total_lines"]} lines)"
                path != null -> path
                count != null -> "$count item(s)"
                else -> "ok=${result["ok"] ?: true}"
            }
        }
    }
}
