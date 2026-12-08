package dev.nanochat.ai.agent

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.NanoException
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.miniapp.MiniAppRag
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.miniapp.MiniAppValidationResult
import dev.nanochat.ai.miniapp.SvgSanitizer
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.sandbox.OutputScraper
import dev.nanochat.ai.sandbox.ScrapedOutput
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Deterministic Kotlin state machine running strictly sequential single-inference Gemini Nano turns
 * (Planner -> Executor -> Sandbox -> conditional OutputScraper -> Verifier -> conditional State Compactor -> Synthesizer)
 * with bounded step splitting and checkpointing.
 */
class AgentOrchestrator(
    private val llm: AgentLlm,
    private val sandbox: CodeSandbox?,
    private val config: OrchestratorConfig = OrchestratorConfig(),
    private val miniAppVerifier: MiniAppRuntimeVerifier? = null,
) {
    suspend fun run(
        userGoal: String,
        conversationId: Long = 0L,
        backgroundContext: String? = null,
        initialFiles: Map<String, String> = emptyMap(),
        userImages: List<String> = emptyList(),
        resumeFrom: AgentCheckpoint? = null,
        userStylePrompt: String? = null,
        onSaveCheckpoint: (suspend (AgentCheckpoint) -> Unit)? = null,
        onUpdate: (AgentLiveUpdate) -> Unit = {},
    ): AgentRunOutcome {
        val startedAt = System.currentTimeMillis()
        val effectiveGoal = resumeFrom?.userGoal ?: userGoal
        val effectiveBg = resumeFrom?.backgroundContext ?: backgroundContext
        val effectiveMode = resumeFrom?.mode ?: config.mode
        val effectiveImages = (resumeFrom?.userImages ?: userImages)
            .filter { it.isNotBlank() }
            .take(MAX_AGENT_IMAGES)

        var callsUsed = 0
        val thoughtsLog = StringBuilder()
        var workspace = AgentWorkspace(resumeFrom?.workspaceFiles ?: initialFiles)
        val steps = (resumeFrom?.steps ?: emptyList()).toMutableList()
        var stepIdx = resumeFrom?.nextStepIndex ?: 0
        val traces = (resumeFrom?.traces ?: emptyList()).toMutableList()
        val verifiedNotes = (resumeFrom?.verifiedNotes ?: emptyList()).toMutableList()
        var compactedMemory = resumeFrom?.compactedMemory
        var splitsUsed = resumeFrom?.splitsUsed ?: 0
        val codeRunCards = ArrayDeque<ActionCard>()
        val stepStates = LinkedHashMap<String, AgentStepState>()
        for (s in steps) stepStates[s.id] = AgentStepState.PENDING
        for (t in traces) stepStates[t.id] = t.state

        fun emitProgress(phase: String, streamedText: String = "") {
            val statuses = steps.map { AgentStepStatus(it.id, it.title, stepStates[it.id] ?: AgentStepState.PENDING) }
            onUpdate(
                AgentLiveUpdate(
                    progress = AgentRunProgress(phase, callsUsed, config.maxInferenceCalls, statuses),
                    streamedText = streamedText,
                    thoughts = thoughtsLog.toString().trim(),
                    actionCards = buildOutcomeCards(steps, traces, workspace, callsUsed, splitsUsed, startedAt, completed = false, codeRunCards),
                ),
            )
        }

        fun buildCheckpoint(): AgentCheckpoint = AgentCheckpoint(
            conversationId = conversationId,
            userGoal = effectiveGoal,
            backgroundContext = effectiveBg,
            mode = effectiveMode,
            steps = steps.toList(),
            nextStepIndex = stepIdx.coerceIn(0, steps.size),
            traces = traces.toList(),
            verifiedNotes = verifiedNotes.toList(),
            compactedMemory = compactedMemory,
            workspaceFiles = workspace.files,
            splitsUsed = splitsUsed,
            callsUsedSoFar = (resumeFrom?.callsUsedSoFar ?: 0) + callsUsed,
            userImages = effectiveImages,
        )

        suspend fun persistIncrementalCheckpoint() {
            if (steps.isNotEmpty() && stepIdx < steps.size && onSaveCheckpoint != null) {
                val cp = buildCheckpoint()
                runCatching { onSaveCheckpoint.invoke(cp) }
            }
        }

        suspend fun callLlm(
            request: AgentLlmRequest,
            stepId: String? = null,
            onChunk: suspend (text: String, thoughts: String) -> Unit = { _, _ -> },
        ): AgentLlmResponse {
            var currentReq = request
            var fallbacks = 0
            val callStarted = System.currentTimeMillis()
            var resp: AgentLlmResponse
            while (true) {
                callsUsed++
                try {
                    resp = llm.generate(currentReq, onChunk)
                    break
                } catch (e: NanoException) {
                    val hasImages = currentReq.history.any { it.images.isNotEmpty() }
                    val canRetryBudget = fallbacks < 2 && callsUsed < config.maxInferenceCalls
                    if (canRetryBudget &&
                        currentReq.thinking &&
                        currentReq.declarations.isNotEmpty() &&
                        e.kind == NanoException.Kind.OTHER
                    ) {
                        fallbacks++
                        currentReq = currentReq.copy(thinking = false, maxOutputTokens = null)
                    } else if (canRetryBudget &&
                        hasImages &&
                        (e.kind == NanoException.Kind.OTHER || e.kind == NanoException.Kind.TOO_LARGE)
                    ) {
                        fallbacks++
                        currentReq = currentReq.copy(
                            history = currentReq.history.map { turn ->
                                if (turn.images.isNotEmpty()) {
                                    turn.copy(
                                        text = "${turn.text}\n[Attached image(s) omitted due to model/token limit]",
                                        images = emptyList(),
                                    )
                                } else {
                                    turn
                                }
                            },
                        )
                    } else {
                        throw e
                    }
                }
            }
            val elapsedMs = (System.currentTimeMillis() - callStarted).coerceAtLeast(0L)
            logDebug(
                "call=$callsUsed role=${currentReq.role} step=${stepId ?: "-"} " +
                    "thinking=${currentReq.thinking} ms=$elapsedMs text=${resp.text.length} tools=${resp.toolCalls.size}",
            )
            if (resp.thoughts.isNotBlank()) {
                if (thoughtsLog.isNotEmpty()) thoughtsLog.append("\n\n")
                val stepTag = stepId?.let { " · Step $it" }.orEmpty()
                val secStr = "%.1fs".format(Locale.US, elapsedMs / 1000f)
                thoughtsLog.append("[Call $callsUsed · ${request.role.name}$stepTag · $secStr]\n").append(resp.thoughts)
            }
            return resp
        }

        try {
            // Phase 1: Plan (when starting fresh)
            if (steps.isEmpty()) {
                emitProgress("Planning steps")
                val rawPlanned = if (callsUsed < config.maxInferenceCalls - 1) {
                    val planPrompt = buildPlannerPrompt(effectiveGoal, effectiveBg, workspace, effectiveImages.size)
                    val planResp = callLlm(
                        AgentLlmRequest(
                            role = AgentRole.PLANNER,
                            mode = effectiveMode,
                            thinking = false,
                            systemPrompt = AgentSchemas.PLANNER_SYSTEM_PROMPT,
                            history = listOf(Turn(Role.USER, planPrompt, images = effectiveImages)),
                            temperature = 0.2f,
                            maxOutputTokens = 1024,
                            declarations = listOf(AgentSchemas.SUBMIT_PLAN_TOOL),
                            guidanceLines = listOf(AgentSchemas.PLANNER_GUIDANCE),
                        ),
                    )
                    AgentSchemas.parsePlan(planResp, config.maxPlanSteps, effectiveGoal)
                } else {
                    AgentSchemas.parsePlan(AgentLlmResponse(), config.maxPlanSteps, effectiveGoal)
                }
                val planned = collapseDuplicateMiniAppSteps(rawPlanned)
                for (step in planned) {
                    val adjusted = if (sandbox == null) step.copy(needsCode = false) else step
                    steps += adjusted
                    stepStates[adjusted.id] = AgentStepState.PENDING
                }
                emitProgress("Plan ready (${steps.size} steps)")
            } else {
                emitProgress("Resuming plan (${stepIdx + 1}/${steps.size})")
            }

            // Phase 2: Sequential Execution + Verification Loop
            while (stepIdx < steps.size) {
                if (callsUsed >= config.maxInferenceCalls - 1) {
                    emitProgress("Call budget reached — finalizing")
                    break
                }
                val step = steps[stepIdx]
                val stepStarted = System.currentTimeMillis()
                stepStates[step.id] = AgentStepState.RUNNING
                emitProgress("Step ${step.id}: ${step.title}")

                var stepPassed = false
                var attemptsUsed = 0
                var lastFeedback = ""
                var lastFailedHtml: String? = null
                var lastSummary = ""
                var lastError: String? = null

                val existingAppBeforeStep = workspace.files[MiniAppHtml.DEFAULT_FILENAME]
                val baselineHtmlForNoOpCheck = if (step.depth == 0) {
                    existingAppBeforeStep
                } else {
                    initialFiles[MiniAppHtml.DEFAULT_FILENAME]
                }
                val isRewriteFromScratch = step.createsApp && !existingAppBeforeStep.isNullOrBlank() &&
                    REWRITE_SCRATCH_REGEX.containsMatchIn(effectiveGoal)
                val isIterativeBugFix = step.createsApp && !existingAppBeforeStep.isNullOrBlank() &&
                    (BUG_FIX_INTENT_REGEX.containsMatchIn(effectiveGoal) || isRewriteFromScratch || effectiveImages.isNotEmpty())

                val maxAttempts = 1 + config.maxRetriesPerStep
                for (attempt in 1..maxAttempts) {
                    if (callsUsed >= config.maxInferenceCalls - 1) break
                    attemptsUsed = attempt
                    val attemptLabel = if (attempt == 1) "Executing ${step.id}" else "Retrying ${step.id} ($attempt/$maxAttempts)"
                    emitProgress(attemptLabel)

                    val execPrompt = buildExecutorPrompt(
                        goal = effectiveGoal,
                        backgroundContext = effectiveBg,
                        compactedMemory = compactedMemory,
                        recentNotes = verifiedNotes,
                        workspace = workspace,
                        step = step,
                        lastFeedback = lastFeedback,
                        lastFailedHtml = lastFailedHtml,
                        isRewriteFromScratch = isRewriteFromScratch,
                        imageCount = effectiveImages.size,
                    )
                    val isMiniAppStep = step.createsApp
                    val useCodeTool = !isMiniAppStep && step.needsCode && sandbox != null
                    val execResp = callLlm(
                        request = AgentLlmRequest(
                            role = AgentRole.EXECUTOR,
                            mode = effectiveMode,
                            thinking = attempt > 1 || isIterativeBugFix,
                            systemPrompt = when {
                                isMiniAppStep -> AgentSchemas.EXECUTOR_MINI_APP_SYSTEM_PROMPT
                                useCodeTool -> AgentSchemas.EXECUTOR_CODE_SYSTEM_PROMPT
                                else -> AgentSchemas.EXECUTOR_TEXT_SYSTEM_PROMPT
                            },
                            history = listOf(Turn(Role.USER, execPrompt, images = effectiveImages)),
                            temperature = 0.2f,
                            maxOutputTokens = if (attempt > 1 || isMiniAppStep) null else 1536,
                            declarations = if (useCodeTool) listOf(AgentSchemas.RUN_STEP_CODE_TOOL) else emptyList(),
                            guidanceLines = if (useCodeTool) listOf(AgentSchemas.EXECUTOR_CODE_GUIDANCE) else emptyList(),
                        ),
                        stepId = step.id,
                    )

                    if (useCodeTool) {
                        val action = AgentSchemas.parseExecutorCode(execResp)
                        if (action == null) {
                            lastError = "No executable Python code provided."
                            lastFeedback = "No executable Python code was provided. Call ${AgentSchemas.TOOL_RUN_STEP_CODE} with valid Python 3 code."
                            continue
                        }

                        emitProgress("Running sandbox (${step.id})")
                        var workingWorkspace = workspace
                        if (!action.saveFile.isNullOrBlank()) {
                            workingWorkspace = workingWorkspace.withFile(action.saveFile, action.code)
                        }
                        val codeToRun = action.testCode?.takeIf { it.isNotBlank() } ?: action.code
                        val execResult = sandbox.execute(
                            CodeExecutionRequest(
                                code = codeToRun,
                                timeoutMs = config.sandboxTimeoutMs,
                                files = workingWorkspace.files,
                            ),
                        )
                        if (execResult.writtenFiles.isNotEmpty()) {
                            workingWorkspace = workingWorkspace.withFiles(execResult.writtenFiles)
                        }

                        val scraper = OutputScraper(
                            runNano = if (config.enableOutputScraper && callsUsed < config.maxInferenceCalls - 2) {
                                { scraperSys, scraperUser ->
                                    emitProgress("Scraping output (${step.id})")
                                    callLlm(
                                        request = AgentLlmRequest(
                                            role = AgentRole.SCRAPER,
                                            mode = effectiveMode,
                                            thinking = false,
                                            systemPrompt = scraperSys,
                                            history = listOf(Turn(Role.USER, scraperUser)),
                                            temperature = 0.1f,
                                            maxOutputTokens = 320,
                                        ),
                                        stepId = step.id,
                                    ).text
                                }
                            } else {
                                null
                            },
                        )
                        val scraped = scraper.process(codeToRun, execResult)
                        appendCodeRunCard(codeRunCards, buildStepCodeCard(step, action, codeToRun, execResult, scraped))

                        if (!execResult.ok) {
                            lastError = execResult.error ?: scraped.text.ifBlank { "Sandbox execution failed." }
                            lastFeedback = "Python execution failed:\n$lastError\nFix the code and assertions, then call ${AgentSchemas.TOOL_RUN_STEP_CODE} again."
                            emitProgress("Step ${step.id} sandbox error")
                            continue
                        }

                        // Sandbox succeeded: commit workspace edits before verifying
                        workspace = workingWorkspace

                        val verdict = if (callsUsed < config.maxInferenceCalls - 1) {
                            emitProgress("Verifying ${step.id}")
                            val verifyPrompt = buildCodeVerifierPrompt(
                                goal = effectiveGoal,
                                step = step,
                                action = action,
                                codeRun = codeToRun,
                                scrapedOutput = scraped.text,
                                execResult = execResult,
                            )
                            val verifyResp = callLlm(
                                request = AgentLlmRequest(
                                    role = AgentRole.VERIFIER,
                                    mode = effectiveMode,
                                    thinking = false,
                                    systemPrompt = AgentSchemas.VERIFIER_SYSTEM_PROMPT,
                                    history = listOf(Turn(Role.USER, verifyPrompt, images = effectiveImages)),
                                    temperature = 0.1f,
                                    maxOutputTokens = 1024,
                                    declarations = listOf(AgentSchemas.SUBMIT_VERDICT_TOOL),
                                    guidanceLines = listOf(AgentSchemas.VERIFIER_GUIDANCE),
                                ),
                                stepId = step.id,
                            )
                            AgentSchemas.parseVerdict(verifyResp, execOk = true)
                        } else {
                            // Reserve the final call for Synthesizer while accepting clean passing sandbox execution
                            ParsedVerdict(
                                passed = true,
                                summary = scraped.text.ifBlank { "Python step passed in ${execResult.durationMs} ms." }.take(300),
                            )
                        }

                        if (verdict.passed) {
                            stepPassed = true
                            lastSummary = verdict.summary
                            lastError = null
                            break
                        } else {
                            lastSummary = verdict.summary
                            lastError = verdict.feedback.ifBlank { verdict.summary }
                            lastFeedback = "Verifier rejected attempt $attempt:\n$lastError"
                        }
                    } else if (isMiniAppStep) {
                        val validation = MiniAppHtml.validate(execResp.text, fallbackTitle = step.title)
                        if (!validation.ok) {
                            if (validation.html.isNotBlank()) {
                                lastFailedHtml = validation.html
                            }
                            lastError = validation.errors.joinToString("; ")
                            lastFeedback = "Mini-app validation failed:\n${validation.errors.joinToString("\n")}\nFix all issues and output one complete <!DOCTYPE html> inside ```html ... ```."
                            logDebug("fastfail step=${step.id} attempt=$attempt kind=static err=$lastError")
                            emitProgress("Step ${step.id} HTML check failed")
                            continue
                        }
                        if (!baselineHtmlForNoOpCheck.isNullOrBlank() &&
                            !MiniAppHtml.hasExecutableChange(baselineHtmlForNoOpCheck, validation.html)
                        ) {
                            lastFailedHtml = validation.html
                            lastError = "No executable code changes vs existing app.html (identical or comments-only)."
                            lastFeedback = "Your output made NO executable code changes compared to the previous app.html (adding comments alone does not fix bugs). " +
                                "Actually modify the JavaScript logic, event handlers, or HTML markup to satisfy: ${effectiveGoal.trim()} — then output one complete <!DOCTYPE html> inside ```html ... ```."
                            logDebug("fastfail step=${step.id} attempt=$attempt kind=noop_edit err=$lastError")
                            emitProgress("Step ${step.id} unchanged code retry")
                            continue
                        }

                        val runtimeCheck: MiniAppRuntimeCheckResult? = if (miniAppVerifier != null) {
                            emitProgress("Testing app runtime (${step.id})")
                            miniAppVerifier.verify(validation.html)
                        } else {
                            null
                        }
                        if (runtimeCheck != null && !runtimeCheck.ok && runtimeCheck.jsErrors.isNotEmpty()) {
                            lastFailedHtml = validation.html
                            lastError = "Runtime JS error: ${runtimeCheck.jsErrors.first()}"
                            lastFeedback = "Headless WebView runtime test caught JavaScript error(s):\n${runtimeCheck.jsErrors.joinToString("\n")}\nFix the JS error(s) and output one complete <!DOCTYPE html> inside ```html ... ```."
                            logDebug("fastfail step=${step.id} attempt=$attempt kind=runtime_js err=$lastError")
                            emitProgress("Step ${step.id} runtime JS error")
                            continue
                        }
                        if (runtimeCheck != null &&
                            !runtimeCheck.skipped &&
                            runtimeCheck.canvasCount > 0 &&
                            runtimeCheck.canvasUniqueColors in 0..1
                        ) {
                            lastFailedHtml = validation.html
                            lastError = "Canvas rendered blank/monochrome (${runtimeCheck.canvasUniqueColors} color)."
                            lastFeedback = "Headless WebView rendered a blank or single-solid-color canvas (${runtimeCheck.canvasUniqueColors} color). " +
                                "Draw distinct background, objects, and HUD using literal hex colors or NanoKit.canvas, then output one complete <!DOCTYPE html> inside ```html ... ```."
                            logDebug("fastfail step=${step.id} attempt=$attempt kind=blank_canvas err=$lastError")
                            emitProgress("Step ${step.id} blank canvas")
                            continue
                        }
                        val uiErrorWarning = if (attempt == 1 && runtimeCheck != null && !runtimeCheck.skipped) {
                            runtimeCheck.warnings.firstOrNull { it.startsWith("UI displayed runtime error text") }
                        } else {
                            null
                        }
                        if (uiErrorWarning != null) {
                            lastFailedHtml = validation.html
                            lastError = uiErrorWarning
                            lastFeedback = "Headless WebView runtime test detected an error/invalid value in the UI:\n" +
                                "$uiErrorWarning\n" +
                                "Guard division by zero, numeric input parsing, and missing DOM/state values so the UI never displays NaN, undefined, Infinity, or Error text, then output one complete <!DOCTYPE html> inside ```html ... ```."
                            logDebug("fastfail step=${step.id} attempt=$attempt kind=ui_error err=$lastError")
                            emitProgress("Step ${step.id} UI error retry")
                            continue
                        }
                        if (attempt == 1 &&
                            runtimeCheck != null &&
                            !runtimeCheck.skipped &&
                            runtimeCheck.interactiveCount > 0 &&
                            !runtimeCheck.domChanged &&
                            !runtimeCheck.canvasChanged &&
                            runtimeCheck.warnings.any { it.contains("no visible DOM or canvas change", ignoreCase = true) }
                        ) {
                            lastFailedHtml = validation.html
                            lastError = "Exercising controls produced no visible DOM or canvas change."
                            lastFeedback = "Headless WebView exercised inputs, buttons, and canvas pointer but saw no visible DOM or canvas change. " +
                                "Ensure games start running immediately (not paused), call draw() inside NanoKit.loop, and wire button click and g.pointer(p => ...) handlers so interactions visibly update DOM or canvas. " +
                                "Output one complete <!DOCTYPE html> inside ```html ... ```."
                            logDebug("fastfail step=${step.id} attempt=$attempt kind=no_reactivity err=$lastError")
                            emitProgress("Step ${step.id} static UI retry")
                            continue
                        }

                        lastFailedHtml = null
                        workspace = workspace.withFile(MiniAppHtml.DEFAULT_FILENAME, validation.html)

                        val verdict = if (callsUsed < config.maxInferenceCalls - 1) {
                            emitProgress("Verifying ${step.id}")
                            val verifyPrompt = buildMiniAppVerifierPrompt(
                                goal = effectiveGoal,
                                step = step,
                                validation = validation,
                                verifiedNotes = verifiedNotes,
                                runtimeCheck = runtimeCheck,
                                previousHtml = existingAppBeforeStep,
                                imageCount = effectiveImages.size,
                            )
                            val verifyResp = callLlm(
                                request = AgentLlmRequest(
                                    role = AgentRole.VERIFIER,
                                    mode = effectiveMode,
                                    thinking = isIterativeBugFix,
                                    systemPrompt = AgentSchemas.VERIFIER_MINI_APP_SYSTEM_PROMPT,
                                    history = listOf(Turn(Role.USER, verifyPrompt, images = effectiveImages)),
                                    temperature = 0.1f,
                                    maxOutputTokens = if (isIterativeBugFix) null else 1024,
                                    declarations = listOf(AgentSchemas.SUBMIT_VERDICT_TOOL),
                                    guidanceLines = listOf(AgentSchemas.VERIFIER_GUIDANCE),
                                ),
                                stepId = step.id,
                            )
                            AgentSchemas.parseVerdict(verifyResp, execOk = true)
                        } else {
                            ParsedVerdict(
                                passed = true,
                                summary = "Mini-app '${validation.title}' validated (${validation.html.length} chars, ids: ${validation.declaredIds.joinToString(", ")}).",
                            )
                        }

                        if (verdict.passed) {
                            stepPassed = true
                            lastSummary = verdict.summary
                            lastError = null
                            break
                        } else {
                            lastSummary = verdict.summary
                            lastError = verdict.feedback.ifBlank { verdict.summary }
                            logDebug("verifier_reject step=${step.id} attempt=$attempt err=$lastError")
                            lastFeedback = "Verifier rejected mini-app attempt $attempt:\n$lastError"
                        }
                    } else {
                        val candidateAnswer = execResp.text.trim()
                        if (candidateAnswer.isEmpty()) {
                            lastError = "Empty answer from executor."
                            lastFeedback = "Provide a clear answer for step '${step.title}'."
                            continue
                        }
                        val verdict = if (callsUsed < config.maxInferenceCalls - 1) {
                            emitProgress("Verifying ${step.id}")
                            val verifyResp = callLlm(
                                request = AgentLlmRequest(
                                    role = AgentRole.VERIFIER,
                                    mode = effectiveMode,
                                    thinking = false,
                                    systemPrompt = AgentSchemas.VERIFIER_SYSTEM_PROMPT,
                                    history = listOf(Turn(Role.USER, buildTextVerifierPrompt(effectiveGoal, step, candidateAnswer), images = effectiveImages)),
                                    temperature = 0.1f,
                                    maxOutputTokens = 1024,
                                    declarations = listOf(AgentSchemas.SUBMIT_VERDICT_TOOL),
                                    guidanceLines = listOf(AgentSchemas.VERIFIER_GUIDANCE),
                                ),
                                stepId = step.id,
                            )
                            AgentSchemas.parseVerdict(verifyResp, execOk = true)
                        } else {
                            ParsedVerdict(passed = true, summary = candidateAnswer.take(300))
                        }
                        if (verdict.passed) {
                            stepPassed = true
                            lastSummary = verdict.summary
                            lastError = null
                            break
                        } else {
                            lastSummary = verdict.summary
                            lastError = verdict.feedback.ifBlank { verdict.summary }
                            lastFeedback = "Verifier rejected attempt $attempt:\n$lastError"
                        }
                    }
                }

                if (stepPassed) {
                    stepStates[step.id] = AgentStepState.PASSED
                    traces += AgentStepTrace(
                        id = step.id,
                        title = step.title,
                        state = AgentStepState.PASSED,
                        attempts = attemptsUsed,
                        summary = lastSummary,
                        durationMs = System.currentTimeMillis() - stepStarted,
                    )
                    verifiedNotes += "[${step.id}] ${step.title}: $lastSummary"
                    stepIdx++
                } else {
                    val canSplit = config.enableSubStepsOnRepeatedFailure &&
                        step.depth == 0 &&
                        splitsUsed < config.maxStepSplits &&
                        (config.maxInferenceCalls - callsUsed) >= 4
                    if (canSplit) {
                        emitProgress("Splitting step ${step.id}")
                        val splitPrompt = buildSubOrchestratorPrompt(effectiveGoal, step, lastFeedback, workspace)
                        val splitResp = callLlm(
                            request = AgentLlmRequest(
                                role = AgentRole.SUB_ORCHESTRATOR,
                                mode = effectiveMode,
                                thinking = true,
                                systemPrompt = AgentSchemas.SUB_ORCHESTRATOR_SYSTEM_PROMPT,
                                history = listOf(Turn(Role.USER, splitPrompt)),
                                temperature = 0.2f,
                                maxOutputTokens = null,
                                declarations = listOf(AgentSchemas.SUBMIT_PLAN_TOOL),
                                guidanceLines = listOf(AgentSchemas.SUB_ORCHESTRATOR_GUIDANCE),
                            ),
                            stepId = step.id,
                        )
                        val rawSubSteps = AgentSchemas.parsePlan(
                            response = splitResp,
                            maxSteps = 2,
                            fallbackGoal = step.instructions,
                            idPrefix = "${step.id}.",
                            depth = 1,
                        ).let { subs ->
                            if (step.createsApp && subs.isNotEmpty()) {
                                val adjusted = subs.map { sub ->
                                    if (mentionsPythonTool(sub)) sub else sub.copy(createsApp = true, needsCode = false)
                                }
                                if (adjusted.none { it.createsApp }) {
                                    adjusted.dropLast(1) + adjusted.last().copy(createsApp = true, needsCode = false)
                                } else {
                                    adjusted
                                }
                            } else {
                                subs
                            }
                        }.map { sub -> if (sandbox == null) sub.copy(needsCode = false) else sub }

                        stepStates[step.id] = AgentStepState.SPLIT
                        traces += AgentStepTrace(
                            id = step.id,
                            title = step.title,
                            state = AgentStepState.SPLIT,
                            attempts = attemptsUsed,
                            summary = "Split into ${rawSubSteps.size} sub-steps.",
                            error = lastError,
                            durationMs = System.currentTimeMillis() - stepStarted,
                        )
                        for ((offset, sub) in rawSubSteps.withIndex()) {
                            steps.add(stepIdx + 1 + offset, sub)
                            stepStates[sub.id] = AgentStepState.PENDING
                        }
                        splitsUsed++
                        stepIdx++
                        persistIncrementalCheckpoint()
                        continue
                    } else {
                        stepStates[step.id] = AgentStepState.FAILED
                        traces += AgentStepTrace(
                            id = step.id,
                            title = step.title,
                            state = AgentStepState.FAILED,
                            attempts = attemptsUsed,
                            summary = lastSummary.ifBlank { "Step did not pass verification." },
                            error = lastError,
                            durationMs = System.currentTimeMillis() - stepStarted,
                        )
                        stepIdx++
                    }
                }

                // Conditional State Compactor if remaining steps need a slimmer prompt
                if (stepIdx < steps.size) {
                    val combinedNotes = buildNotesText(compactedMemory, verifiedNotes)
                    if (combinedNotes.length > config.stateCompactThresholdChars) {
                        if ((config.maxInferenceCalls - callsUsed) >= 3 && verifiedNotes.size > 1) {
                            emitProgress("Compacting verified state")
                            val older = verifiedNotes.dropLast(1)
                            val latest = verifiedNotes.last()
                            val compactInput = buildString {
                                if (!compactedMemory.isNullOrBlank()) {
                                    append("## Prior Compacted State\n").append(compactedMemory).append("\n\n")
                                }
                                append("## Completed Steps\n").append(older.joinToString("\n"))
                            }
                            val compacted = runCatching {
                                callLlm(
                                    AgentLlmRequest(
                                        role = AgentRole.COMPACTOR,
                                        mode = effectiveMode,
                                        thinking = false,
                                        systemPrompt = AgentSchemas.STATE_COMPACTOR_SYSTEM_PROMPT,
                                        history = listOf(Turn(Role.USER, compactInput)),
                                        temperature = 0.1f,
                                        maxOutputTokens = 320,
                                    ),
                                ).text.trim()
                            }.getOrElse { e ->
                                if (e is CancellationException) throw e
                                ""
                            }
                            compactedMemory = if (compacted.isNotEmpty()) {
                                PromptFormat.clamp(compacted, config.stateCompactThresholdChars / 2).first
                            } else {
                                PromptFormat.clamp(compactInput, config.stateCompactThresholdChars / 2).first
                            }
                            verifiedNotes.clear()
                            verifiedNotes += latest
                        } else {
                            val clamped = PromptFormat.clamp(combinedNotes, config.stateCompactThresholdChars).first
                            compactedMemory = clamped
                            verifiedNotes.clear()
                        }
                    }
                }
                persistIncrementalCheckpoint()
            }

            // Phase 3: Final Synthesizer
            emitProgress("Synthesizing final answer")
            val hasMiniApp = workspace.files.keys.any {
                it.endsWith(".html", ignoreCase = true) || it.endsWith(".htm", ignoreCase = true)
            }
            val baseSynthSystem = if (hasMiniApp) {
                AgentSchemas.SYNTHESIZER_MINI_APP_SYSTEM_PROMPT
            } else {
                AgentSchemas.SYNTHESIZER_SYSTEM_PROMPT
            }
            val synthSystem = if (!userStylePrompt.isNullOrBlank()) {
                "$baseSynthSystem\n\n## User Style Preferences\n${PromptFormat.clamp(userStylePrompt.trim(), 400).first}"
            } else {
                baseSynthSystem
            }
            val synthPrompt = buildSynthesizerPrompt(
                goal = effectiveGoal,
                traces = traces,
                compactedMemory = compactedMemory,
                verifiedNotes = verifiedNotes,
                workspace = workspace,
            )
            var streamedFinal = ""
            val rawSynthText = try {
                if (callsUsed < config.maxInferenceCalls) {
                    callLlm(
                        AgentLlmRequest(
                            role = AgentRole.SYNTHESIZER,
                            mode = effectiveMode,
                            thinking = false,
                            systemPrompt = synthSystem,
                            history = listOf(Turn(Role.USER, synthPrompt)),
                            temperature = 0.3f,
                            maxOutputTokens = if (hasMiniApp) 448 else 1536,
                        ),
                        onChunk = { chunkText, _ ->
                            if (chunkText.isNotEmpty()) {
                                val visibleChunk = if (hasMiniApp) MiniAppHtml.stripLeakedHtmlBlocks(chunkText) else chunkText
                                if (visibleChunk.isNotEmpty()) {
                                    streamedFinal = visibleChunk
                                    emitProgress("Synthesizing final answer", visibleChunk)
                                }
                            }
                        },
                    ).text.trim().ifEmpty { streamedFinal.trim() }
                } else {
                    ""
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                streamedFinal.trim()
            }
            val synthText = if (hasMiniApp) MiniAppHtml.stripLeakedHtmlBlocks(rawSynthText) else rawSynthText

            val finalText = synthText.ifEmpty {
                buildDeterministicFallbackSummary(effectiveGoal, traces, verifiedNotes, workspace)
            }
            val cards = buildOutcomeCards(steps, traces, workspace, callsUsed, splitsUsed, startedAt, completed = true, codeRunCards)
            val leafTraces = traces.filter { it.state != AgentStepState.SPLIT }
            return AgentRunOutcome(
                finalText = finalText,
                thoughts = thoughtsLog.toString().trim(),
                actionCards = cards,
                completed = true,
                callsUsed = callsUsed,
                stepsPassed = leafTraces.count { it.state == AgentStepState.PASSED },
                totalLeafSteps = leafTraces.size,
            )
        } catch (e: CancellationException) {
            if (steps.isNotEmpty() && stepIdx < steps.size && onSaveCheckpoint != null) {
                val cp = buildCheckpoint()
                withContext(NonCancellable) {
                    runCatching { onSaveCheckpoint.invoke(cp) }
                }
            }
            throw e
        } catch (e: NanoException) {
            val resumableKind = e.kind == NanoException.Kind.BACKGROUND ||
                e.kind == NanoException.Kind.BUSY ||
                e.kind == NanoException.Kind.QUOTA
            if (resumableKind && steps.isNotEmpty() && stepIdx < steps.size) {
                val cp = buildCheckpoint()
                val cards = buildOutcomeCards(steps, traces, workspace, callsUsed, splitsUsed, startedAt, completed = false, codeRunCards)
                val leafTraces = traces.filter { it.state != AgentStepState.SPLIT }
                val partialText = buildDeterministicFallbackSummary(
                    goal = effectiveGoal,
                    traces = traces,
                    verifiedNotes = verifiedNotes,
                    workspace = workspace,
                    interruptedReason = e.message,
                )
                return AgentRunOutcome(
                    finalText = partialText,
                    thoughts = thoughtsLog.toString().trim(),
                    actionCards = cards,
                    completed = false,
                    interruptedReason = e.message,
                    checkpoint = cp,
                    callsUsed = callsUsed,
                    stepsPassed = leafTraces.count { it.state == AgentStepState.PASSED },
                    totalLeafSteps = leafTraces.size,
                )
            }
            throw e
        }
    }

    private fun buildPlannerPrompt(
        goal: String,
        background: String?,
        workspace: AgentWorkspace,
        imageCount: Int = 0,
    ): String = buildString {
        append("## Goal\n").append(goal.trim())
        if (imageCount > 0) {
            append("\n\n## Attached Images\nUser attached $imageCount screenshot/image(s) directly to this request. Inspect them carefully when planning.")
        }
        if (!background.isNullOrBlank()) {
            append("\n\n## Recent Context\n")
            append(PromptFormat.clamp(background.trim(), 2_500).first)
        }
        val hasHtmlFile = workspace.files.keys.any { it.endsWith(".html", ignoreCase = true) || it.endsWith(".htm", ignoreCase = true) }
        if (workspace.files.isNotEmpty()) {
            append("\n\n## Workspace\n")
            append(workspace.manifestSummary(1_000))
            if (hasHtmlFile) {
                append("\nNote: Workspace already contains an existing HTML mini-app for iterative editing.")
            }
        }
        val hint = MiniAppRag.plannerHint(if (hasHtmlFile) "app.html $goal" else goal)
        if (hint.isNotEmpty()) {
            append("\n\n## Planning Guidance\n").append(hint)
        }
    }

    private fun buildSubOrchestratorPrompt(
        goal: String,
        stuckStep: AgentPlanStep,
        lastFeedback: String,
        workspace: AgentWorkspace,
    ): String = buildString {
        append("## Goal\n").append(goal.trim()).append("\n\n")
        append("## Instructions\n")
        append("Stuck Step [${stuckStep.id}]: ${stuckStep.title}\n")
        append("Instructions: ${stuckStep.instructions}\n")
        append("Acceptance Check: ${stuckStep.check}\n\n")
        if (lastFeedback.isNotBlank()) {
            append("## Previous Output\n").append(PromptFormat.clamp(lastFeedback, 1_200).first).append("\n\n")
        }
        append("## Workspace\n").append(workspace.manifestSummary(800))
    }

    private fun buildExecutorPrompt(
        goal: String,
        backgroundContext: String?,
        compactedMemory: String?,
        recentNotes: List<String>,
        workspace: AgentWorkspace,
        step: AgentPlanStep,
        lastFeedback: String,
        lastFailedHtml: String? = null,
        isRewriteFromScratch: Boolean = false,
        imageCount: Int = 0,
    ): String = buildString {
        append("## Goal\n").append(goal.trim()).append("\n\n")
        if (imageCount > 0) {
            append("## Attached Images\nUser Attached Screenshot(s): $imageCount image(s) attached — inspect them visually to diagnose and fix every UI/logic issue shown.\n\n")
        }
        if (!backgroundContext.isNullOrBlank() && compactedMemory.isNullOrBlank() && recentNotes.isEmpty()) {
            append("## Recent Context\n").append(PromptFormat.clamp(backgroundContext.trim(), 1_400).first).append("\n\n")
        }
        val stateNotes = buildNotesText(compactedMemory, recentNotes)
        if (stateNotes.isNotBlank()) {
            append("## Verified Progress\n").append(PromptFormat.clamp(stateNotes, 1_800).first).append("\n\n")
        }
        if (workspace.files.isNotEmpty()) {
            append("## Workspace\n").append(workspace.manifestSummary(1_000)).append("\n\n")
        }
        if (step.createsApp) {
            val existingHtml = workspace.files[MiniAppHtml.DEFAULT_FILENAME]
            val ragBudget = if (config.mode == NanoMode.FULL) 1_650 else 1_000
            val rag = MiniAppRag.retrieveForGoal(
                goal = "$goal ${step.title} ${step.instructions}",
                hasExistingHtml = !existingHtml.isNullOrBlank() && !isRewriteFromScratch,
                maxChars = ragBudget,
            )
            if (rag.promptBlock.isNotBlank()) {
                append("## Mini-App Reference\n").append(rag.promptBlock).append("\n\n")
            }
            val pyFiles = workspace.files.entries.filter { it.key.endsWith(".py") }
            if (pyFiles.isNotEmpty()) {
                val combinedPy = pyFiles.joinToString("\n\n") { (name, content) -> "# $name\n$content" }
                append("## Verified Reference Code\nVerified Reference Code (port exact formulas into JavaScript):\n```python\n")
                append(PromptFormat.clamp(combinedPy, 1_800).first)
                append("\n```\n\n")
            }
            if (!lastFailedHtml.isNullOrBlank() && lastFailedHtml != existingHtml) {
                val draftBudget = if (existingHtml.isNullOrBlank()) 5_000 else if (config.mode == NanoMode.FULL) 12_000 else 8_000
                append("## Previous Output\nPrevious Failed Draft (fix errors directly):\n```html\n")
                append(MiniAppHtml.compactForPrompt(lastFailedHtml, draftBudget))
                append("\n```\n\n")
            } else if (!existingHtml.isNullOrBlank()) {
                val htmlBudget = if (config.mode == NanoMode.FULL) 16_000 else 10_000
                if (isRewriteFromScratch) {
                    append("## Previous Output\nPrevious ${MiniAppHtml.DEFAULT_FILENAME} (user asked to REMAKE/REWRITE from scratch — keep the app's concept and features, but replace broken movement/game logic cleanly instead of copying old handlers verbatim):\n```html\n")
                } else {
                    append("## Previous Output\nCurrent ${MiniAppHtml.DEFAULT_FILENAME} (preserve working parts and apply requested updates/fixes cleanly):\n```html\n")
                }
                append(MiniAppHtml.compactForPrompt(existingHtml, htmlBudget))
                append("\n```\n\n")
            }
        }
        append("## Instructions\n")
        append("Current Step [${step.id}]: ${step.title}\n")
        append("Instructions: ${step.instructions}\n")
        append("Acceptance Check: ${step.check}\n")
        if (lastFeedback.isNotBlank()) {
            append("\n## Previous Attempt Feedback\n")
            append(PromptFormat.clamp(lastFeedback, 1_400).first)
            if (step.createsApp) {
                val errRag = MiniAppRag.retrieveForError(lastFeedback, maxChars = 550)
                if (errRag.promptBlock.isNotBlank()) {
                    append("\n\n").append(errRag.promptBlock)
                }
            }
        }
    }

    private fun buildCodeVerifierPrompt(
        goal: String,
        step: AgentPlanStep,
        action: ParsedCodeAction,
        codeRun: String,
        scrapedOutput: String,
        execResult: CodeExecutionResult,
    ): String = buildString {
        append("## Goal\n").append(goal.trim()).append("\n\n")
        append("## Instructions\n")
        append("Step [${step.id}]: ${step.title}\n")
        append("Instructions: ${step.instructions}\n")
        append("Acceptance Check: ${step.check}\n\n")
        if (!action.saveFile.isNullOrBlank()) {
            append("## Workspace\nSaved File (${action.saveFile}):\n```python\n")
            append(PromptFormat.clamp(action.code, 2_000).first)
            append("\n```\n\n")
        }
        append("## Executed Code\n```python\n")
        append(PromptFormat.clamp(codeRun, 2_000).first)
        append("\n```\n\n")
        append("## Previous Output\n")
        append("Sandbox Status: OK (${execResult.durationMs} ms)\n")
        append("Execution Output:\n")
        append(scrapedOutput.ifBlank { "(no output)" })
    }

    private fun buildMiniAppVerifierPrompt(
        goal: String,
        step: AgentPlanStep,
        validation: MiniAppValidationResult,
        verifiedNotes: List<String>,
        runtimeCheck: MiniAppRuntimeCheckResult? = null,
        previousHtml: String? = null,
        imageCount: Int = 0,
    ): String = buildString {
        append("## Goal\n").append(goal.trim()).append("\n\n")
        append("## Instructions\n")
        append("Step [${step.id}]: ${step.title}\n")
        append("Instructions: ${step.instructions}\n")
        append("Acceptance Check: ${step.check}\n\n")
        if (imageCount > 0) {
            append("## Attached Images\nUser Screenshots Attached: $imageCount image(s) — verify visually that every issue shown is resolved.\n\n")
        }
        if (verifiedNotes.isNotEmpty()) {
            append("## Recent Context\nPrior Verified Formulas / Notes:\n")
            append(PromptFormat.clamp(verifiedNotes.joinToString("\n"), 900).first)
            append("\n\n")
        }
        append("## Runtime Checks\n")
        append("Static HTML/JS Validation: PASSED\n")
        if (runtimeCheck != null && !runtimeCheck.skipped && runtimeCheck.ok) {
            append("Runtime WebView Smoke Test: PASSED (0 JS errors, ${runtimeCheck.interactiveCount} controls)\n")
            val telemetry = buildList {
                if (runtimeCheck.canvasCount > 0) add("canvasColors=${runtimeCheck.canvasUniqueColors}")
                add("canvasChanged=${runtimeCheck.canvasChanged}")
                add("domChanged=${runtimeCheck.domChanged}")
                add("overflowPx=${runtimeCheck.horizontalOverflowPx}")
            }.joinToString(", ")
            append("Runtime Telemetry: $telemetry\n")
            if (runtimeCheck.warnings.isNotEmpty()) {
                append("Runtime Warnings: ${runtimeCheck.warnings.joinToString("; ")}\n")
            }
        }
        append("Title: ${validation.title}\n")
        append("Size: ${validation.html.length} chars\n")
        append("Declared DOM IDs: ${validation.declaredIds.sorted().joinToString(", ").ifEmpty { "(none)" }}\n\n")
        if (!previousHtml.isNullOrBlank()) {
            append("## Edit Diff\nEdit Diff vs Previous ${MiniAppHtml.DEFAULT_FILENAME}:\n")
            append(MiniAppHtml.summarizeEditDiff(previousHtml, validation.html, maxChars = 900))
            append("\n\n")
        }
        val htmlBudget = if (config.mode == NanoMode.FULL) 14_000 else 9_000
        append("## Previous Output\nGenerated Mini-App HTML:\n```html\n")
        append(MiniAppHtml.compactForPrompt(validation.html, htmlBudget))
        append("\n```")
    }

    private fun buildTextVerifierPrompt(goal: String, step: AgentPlanStep, candidateAnswer: String): String = buildString {
        append("## Goal\n").append(goal.trim()).append("\n\n")
        append("## Instructions\n")
        append("Step [${step.id}]: ${step.title}\n")
        append("Instructions: ${step.instructions}\n")
        append("Acceptance Check: ${step.check}\n\n")
        append("## Previous Output\n")
        append(PromptFormat.clamp(candidateAnswer, 2_400).first)
    }

    private fun buildSynthesizerPrompt(
        goal: String,
        traces: List<AgentStepTrace>,
        compactedMemory: String?,
        verifiedNotes: List<String>,
        workspace: AgentWorkspace,
    ): String = buildString {
        append("## Goal\n").append(goal.trim()).append("\n\n")
        val stateNotes = buildNotesText(compactedMemory, verifiedNotes)
        if (stateNotes.isNotBlank()) {
            append("## Verified Results\n").append(PromptFormat.clamp(stateNotes, 3_000).first).append("\n\n")
        }
        if (traces.isNotEmpty()) {
            append("## Step Outcomes\n")
            for (t in traces) {
                append("- [${t.id}] ${t.title}: ${t.state.name}")
                if (t.summary.isNotBlank()) append(" — ${t.summary}")
                append('\n')
            }
            append('\n')
        }
        if (workspace.files.isNotEmpty()) {
            append("## Workspace\n")
            for ((name, content) in workspace.files.entries.take(4)) {
                when {
                    name.endsWith(".html", ignoreCase = true) || name.endsWith(".htm", ignoreCase = true) -> {
                        val title = MiniAppHtml.extractTitle(content)
                        append("- $name (interactive HTML mini-app: '$title', ${content.length} chars — already embedded below your reply)\n\n")
                    }
                    name.endsWith(".svg", ignoreCase = true) -> {
                        append("- $name (offline SVG chart: '${SvgSanitizer.titleFromFilename(name)}', ${content.length} chars — already rendered visually below your reply)\n\n")
                    }
                    else -> {
                        append("--- $name ---\n")
                        append(PromptFormat.clamp(content, 1_800).first).append("\n\n")
                    }
                }
            }
        }
    }

    private fun buildDeterministicFallbackSummary(
        goal: String,
        traces: List<AgentStepTrace>,
        verifiedNotes: List<String>,
        workspace: AgentWorkspace,
        interruptedReason: String? = null,
    ): String = buildString {
        if (!interruptedReason.isNullOrBlank()) {
            append("Agent run paused: ").append(interruptedReason).append("\n\n")
        }
        if (verifiedNotes.isNotEmpty()) {
            append("**Verified Results**\n")
            for (note in verifiedNotes) {
                append("- ").append(note).append('\n')
            }
            append('\n')
        } else if (traces.isNotEmpty()) {
            append("**Step Summary**\n")
            for (t in traces) {
                append("- [${t.id}] ${t.title}: ${t.state.name}")
                if (t.summary.isNotBlank()) append(" — ${t.summary}")
                append('\n')
            }
            append('\n')
        } else {
            append("Completed orchestration for: ").append(goal.take(140)).append("\n\n")
        }
        val primaryPy = workspace.files.entries.firstOrNull { it.key.endsWith(".py") }
        if (primaryPy != null) {
            append("**${primaryPy.key}**\n```python\n")
            append(PromptFormat.clamp(primaryPy.value, 2_000).first)
            append("\n```")
        } else {
            val primaryHtml = workspace.files[MiniAppHtml.DEFAULT_FILENAME]
            if (!primaryHtml.isNullOrBlank()) {
                val appTitle = MiniAppHtml.extractTitle(primaryHtml)
                append("Built offline mini-app **$appTitle** (embedded below).")
            }
        }
    }.trim()

    private fun buildNotesText(compactedMemory: String?, verifiedNotes: List<String>): String = buildString {
        if (!compactedMemory.isNullOrBlank()) {
            append(compactedMemory.trim())
        }
        if (verifiedNotes.isNotEmpty()) {
            if (isNotEmpty()) append('\n')
            append(verifiedNotes.joinToString("\n"))
        }
    }

    private fun appendCodeRunCard(queue: ArrayDeque<ActionCard>, card: ActionCard) {
        if (queue.size >= MAX_CODE_CARDS) {
            queue.removeFirst()
        }
        queue.addLast(card)
    }

    private fun buildStepCodeCard(
        step: AgentPlanStep,
        action: ParsedCodeAction,
        codeRun: String,
        execResult: CodeExecutionResult,
        scraped: ScrapedOutput,
    ): ActionCard {
        val statusText = when {
            execResult.timedOut -> "timed out"
            execResult.ok -> "${execResult.durationMs} ms"
            else -> "error · ${execResult.durationMs} ms"
        }
        val title = "Step ${step.id} · Python · $statusText"
        val preview = when {
            !execResult.error.isNullOrBlank() -> execResult.error
            scraped.text.isNotBlank() -> scraped.text
            else -> codeRun
        }
        val subtitle = preview.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(120)
        val displayCode = if (!action.saveFile.isNullOrBlank() && codeRun != action.code) {
            "# ${action.saveFile}\n${action.code}\n\n# check\n$codeRun"
        } else {
            codeRun
        }
        val params = buildMap {
            put("code", PromptFormat.clamp(displayCode, MAX_CARD_PARAM_CHARS).first)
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

    private fun buildOutcomeCards(
        steps: List<AgentPlanStep>,
        traces: List<AgentStepTrace>,
        workspace: AgentWorkspace,
        callsUsed: Int,
        splitsUsed: Int,
        startedAt: Long,
        completed: Boolean,
        codeCards: Collection<ActionCard>,
    ): List<ActionCard> {
        if (steps.isEmpty()) return codeCards.toList()
        val traceById = traces.associateBy { it.id }
        val stepsJson = JSONArray().apply {
            for (s in steps) {
                val tr = traceById[s.id]
                put(
                    JSONObject()
                        .put("id", s.id)
                        .put("title", s.title)
                        .put("state", (tr?.state ?: AgentStepState.PENDING).name)
                        .put("attempts", tr?.attempts ?: 0)
                        .put("duration_ms", tr?.durationMs ?: 0L)
                        .put("summary", (tr?.summary.orEmpty()).take(240))
                        .apply {
                            tr?.error?.takeIf { it.isNotBlank() }?.let { put("error", it.take(240)) }
                        },
                )
            }
        }.toString()

        val htmlEntry = workspace.files[MiniAppHtml.DEFAULT_FILENAME]?.let {
            MiniAppHtml.DEFAULT_FILENAME to it
        } ?: workspace.files.entries.lastOrNull {
            it.key.endsWith(".html", ignoreCase = true) || it.key.endsWith(".htm", ignoreCase = true)
        }?.let { it.key to it.value }

        val miniAppCard = htmlEntry?.let { (filename, content) ->
            val validation = MiniAppHtml.validate(content)
            if (validation.html.isNotBlank()) {
                val stepVerified = steps.any { it.createsApp && traceById[it.id]?.state == AgentStepState.PASSED }
                ActionCard(
                    kind = ActionCardKind.MINI_APP,
                    title = validation.title,
                    subtitle = "Interactive mini-app · offline",
                    params = mapOf(
                        "html" to PromptFormat.clamp(validation.html, MiniAppHtml.MAX_HTML_CHARS).first,
                        "filename" to filename,
                        "title" to validation.title,
                        "verified" to (stepVerified || validation.ok).toString(),
                    ),
                )
            } else {
                null
            }
        }

        val svgCards = workspace.files.entries
            .filter { it.key.endsWith(".svg", ignoreCase = true) }
            .take(3)
            .mapNotNull { (name, content) ->
                val res = SvgSanitizer.sanitize(content, SvgSanitizer.titleFromFilename(name))
                if (res.ok) {
                    ActionCard(
                        kind = ActionCardKind.SVG_CHART,
                        title = res.title,
                        subtitle = "$name · offline SVG",
                        params = mapOf(
                            "svg" to res.svg,
                            "filename" to name,
                            "title" to res.title,
                        ),
                    )
                } else {
                    null
                }
            }

        val renderedSvgFilenames = svgCards.mapNotNull { it.params["filename"] }.toSet()
        val miniAppFilename = miniAppCard?.params?.get("filename")
        val traceFiles = workspace.files.entries
            .filter { (name, _) -> name != miniAppFilename && name !in renderedSvgFilenames }
            .take(4)
        val filesJson = JSONObject().apply {
            for ((name, content) in traceFiles) {
                put(name, PromptFormat.clamp(content, 2_500).first)
            }
        }.toString()

        val leafTraces = traces.filter { it.state != AgentStepState.SPLIT }
        val passedCount = leafTraces.count { it.state == AgentStepState.PASSED }
        val totalLeafCount = steps.count { traceById[it.id]?.state != AgentStepState.SPLIT }.coerceAtLeast(leafTraces.size)
        val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        val statusLabel = if (completed) "Agent · $passedCount/$totalLeafCount verified" else "Agent paused · $passedCount/$totalLeafCount verified"
        val subtitle = "$callsUsed/${config.maxInferenceCalls} calls · %.1fs".format(Locale.US, elapsed / 1000f)

        val traceCard = ActionCard(
            kind = ActionCardKind.AGENT_TRACE,
            title = statusLabel,
            subtitle = subtitle,
            params = buildMap {
                put("steps_json", stepsJson)
                if (traceFiles.isNotEmpty()) put("files_json", filesJson)
                put("calls_used", callsUsed.toString())
                put("max_calls", config.maxInferenceCalls.toString())
                put("splits_used", splitsUsed.toString())
                put("duration_ms", elapsed.toString())
                put("completed", completed.toString())
            },
        )
        return buildList {
            miniAppCard?.let(::add)
            addAll(svgCards)
            add(traceCard)
            addAll(codeCards)
        }
    }

    private fun collapseDuplicateMiniAppSteps(planned: List<AgentPlanStep>): List<AgentPlanStep> {
        val appIndices = planned.mapIndexedNotNull { idx, step -> if (step.createsApp) idx else null }
        if (appIndices.size <= 1) return planned
        val appSteps = appIndices.map { planned[it] }
        val lastAppIdx = appIndices.last()
        val combinedTitle = appSteps
            .map { it.title.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" + ")
            .let { joined -> if (joined.length <= 64) joined else appSteps.last().title.take(64) }
        val mergedAppStep = AgentPlanStep(
            id = "",
            title = combinedTitle.ifBlank { "Build interactive mini-app" },
            instructions = appSteps.joinToString("\n") { "- ${it.title}: ${it.instructions}".trim() },
            check = appSteps.map { it.check.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("; "),
            needsCode = false,
            depth = appSteps.first().depth,
            createsApp = true,
        )
        val merged = buildList {
            planned.forEachIndexed { idx, step ->
                when {
                    idx == lastAppIdx -> add(mergedAppStep)
                    !step.createsApp -> add(step)
                }
            }
        }
        return merged.mapIndexed { idx, step -> step.copy(id = "${idx + 1}") }
    }

    private fun mentionsPythonTool(step: AgentPlanStep): Boolean {
        val text = "${step.title} ${step.instructions} ${step.check}".lowercase(Locale.ROOT)
        return text.contains("python") ||
            text.contains(".py") ||
            text.contains("runstepcode") ||
            text.contains("run_step_code") ||
            text.contains("write_file")
    }

    private fun logDebug(msg: String) {
        runCatching { android.util.Log.d(TAG, msg) }
    }

    companion object {
        private const val TAG = "AgentOrchestrator"
        private const val MAX_CODE_CARDS = 4
        private const val MAX_CARD_PARAM_CHARS = 4_000
        private const val MAX_AGENT_IMAGES = 3
        private val REWRITE_SCRATCH_REGEX = Regex(
            "\\b(?:from\\s+scratch|start\\s+over|rewrite\\s+(?:from|the|all)|remake\\s+(?:from|the|all)|rebuild\\s+(?:from|the|all))\\b",
            RegexOption.IGNORE_CASE,
        )
        private val BUG_FIX_INTENT_REGEX = Regex(
            "\\b(?:fix(?:es|ed|ing)?|broken|breaks?|bug(?:s|gy)?|not\\s+working|does\\s+not\\s+work|do\\s+not\\s+work|doesn['’]?t\\s+work|don['’]?t\\s+work|won['’]?t\\s+work|can['’]?t|cannot|stuck|fail(?:s|ed|ing)?|crash(?:es|ed|ing)?|error(?:s)?|problem(?:s)?|issue(?:s)?|wrong|incorrect|invalid|still\\b|instead\\b|remake|rewrite|reset(?:ting)?)\\b",
            RegexOption.IGNORE_CASE,
        )
    }
}
