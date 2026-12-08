package dev.nanochat.code.agent

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.agent.AgentSchemas
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.miniapp.MiniAppValidationResult
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.sandbox.OutputScraper
import dev.nanochat.ai.search.WebSearch
import dev.nanochat.code.subagents.BUILT_IN_SUBAGENTS
import dev.nanochat.code.subagents.SubagentDefinition
import dev.nanochat.code.subagents.SubagentHandleValidator
import dev.nanochat.code.subagents.SubagentRunStatus
import dev.nanochat.code.subagents.SubagentRunTrace
import dev.nanochat.code.subagents.SubagentStore
import dev.nanochat.code.workspace.CodePathPolicy
import dev.nanochat.code.workspace.CodeWorkspaceBackend
import dev.nanochat.code.workspace.FileChangeSnapshot
import dev.nanochat.code.workspace.FileChangesJson
import dev.nanochat.code.workspace.TurnChangeSnapshot
import dev.nanochat.code.workspace.TurnSnapshotStore
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Deterministic Kotlin state machine that executes an approved [CodePlan] sequentially across
 * specialized subagents (`miniapp`, `coder`, `reviewer`, `explore`, or custom handles) with zero
 * LLM plan-bookkeeping calls, visual screenshot QA, monotonic keep-best protection, and a fast
 * final summary pass.
 */
internal class CodePlanOrchestrator(
    private val llm: CodeLlm,
    private val backend: CodeWorkspaceBackend,
    private val subagentStore: SubagentStore,
    private val subagentRunner: CodeSubagentRunner,
    private val sandbox: CodeSandbox? = null,
    private val miniAppVerifier: MiniAppRuntimeVerifier? = null,
    private val turnSnapshotStore: TurnSnapshotStore? = null,
    private val editApprovalHandler: EditApprovalHandler? = null,
    private val webSearch: WebSearch? = null,
    private val urlFetchEnabled: Boolean = false,
    private val config: CodeRunnerConfig = CodeRunnerConfig(),
) {
    private data class CachedMiniAppCheck(
        val html: String,
        val result: MiniAppRuntimeCheckResult,
        val withScreenshot: Boolean,
    )

    private data class PythonCheckResult(
        val ok: Boolean,
        val summary: String,
        val errorText: String,
        val card: ActionCard,
    )

    private inner class SessionState(
        val request: CodeTurnRequest,
        val planHolder: MutablePlanHolder,
        val approvalController: TurnApprovalController,
        val onUpdate: suspend (CodeLiveUpdate) -> Unit,
    ) {
        val mutationTracker = TurnMutationTracker()
        val startedAtMs: Long = System.currentTimeMillis()
        val collectedCards = mutableListOf<ActionCard>()
        val collectedSources = mutableListOf<WebSource>()
        val subagentTraces = mutableListOf<SubagentRunTrace>()
        val verifiedNotes = mutableListOf<String>()
        val verifiedHtmlCache = HashMap<String, CachedMiniAppCheck>()

        var currentText: String = ""
        var currentThoughts: String = ""
        var currentActivity: String? = null
        var activeSubagent: String? = null
        var latestSearchQuery: String? = null
        var latestMiniAppPath: String? = null
        var latestMiniAppCheck: MiniAppRuntimeCheckResult? = null
        var qaScreenshotPath: String? = null
        var ranReviewerQa: Boolean = false
        var toolCallsCount: Int = 0
        var subagentCallsCount: Int = 0

        suspend fun emitLive(pendingApproval: PendingEditApproval? = null) {
            onUpdate(
                CodeLiveUpdate(
                    text = currentText,
                    thoughts = currentThoughts,
                    activity = currentActivity,
                    activeSubagent = activeSubagent,
                    currentPlan = planHolder.currentPlan,
                    pendingApproval = pendingApproval,
                    actionCards = assembleLiveCards(),
                    sources = collectedSources.distinctBy { it.url },
                    searchQuery = latestSearchQuery,
                ),
            )
        }

        fun recordOutcome(outcome: SubagentInvocationOutcome) {
            subagentTraces += outcome.trace
            collectedCards += outcome.actionCards
            collectedSources += outcome.sources
            outcome.searchQuery?.takeIf { it.isNotBlank() }?.let { latestSearchQuery = it }
            subagentCallsCount++
            toolCallsCount += outcome.trace.toolCalls.size
            if (outcome.trace.thoughts.isNotBlank()) {
                currentThoughts = if (currentThoughts.isBlank()) {
                    outcome.trace.thoughts.trim()
                } else {
                    "$currentThoughts\n\n${outcome.trace.thoughts.trim()}"
                }
            }
        }

        fun assembleLiveCards(): List<ActionCard> {
            val out = mutableListOf<ActionCard>()
            val latestMiniApp = LinkedHashMap<String, ActionCard>()
            val latestSvg = LinkedHashMap<String, ActionCard>()
            val others = mutableListOf<ActionCard>()
            for (card in collectedCards) {
                when (card.kind) {
                    ActionCardKind.CODE_PLAN, ActionCardKind.FILE_CHANGES -> Unit
                    ActionCardKind.MINI_APP -> {
                        val key = normalizeCardPath(card.params["filename"] ?: card.title)
                        latestMiniApp[key] = card
                    }
                    ActionCardKind.SVG_CHART -> {
                        val key = normalizeCardPath(card.params["filename"] ?: card.title)
                        latestSvg[key] = card
                    }
                    else -> others += card
                }
            }
            out += latestMiniApp.values
            out += latestSvg.values
            planHolder.currentPlan?.let { out += CodeTools.buildPlanCard(it) }
            out += others
            return out
        }
    }

    suspend fun executeApprovedPlan(
        request: CodeTurnRequest,
        approvedPlan: CodePlan,
        onUpdate: suspend (CodeLiveUpdate) -> Unit = {},
    ): CodeTurnOutcome {
        lateinit var session: SessionState
        val planHolder = MutablePlanHolder(
            initialPlan = approvedPlan.copy(approved = true),
            onPlanChanged = { session.emitLive() },
        )
        val approvalController = TurnApprovalController(
            reviewEdits = request.reviewEdits,
            approvalHandler = editApprovalHandler,
            onPendingApproval = { pending ->
                if (pending != null) {
                    session.currentActivity = "Waiting for approval: ${pending.path}"
                }
                session.emitLive(pendingApproval = pending)
            },
        )
        session = SessionState(
            request = request,
            planHolder = planHolder,
            approvalController = approvalController,
            onUpdate = onUpdate,
        )

        return try {
            session.currentActivity = "Executing plan: ${approvedPlan.title}"
            session.emitLive()

            val initialStepCount = planHolder.currentPlan?.steps?.size ?: 0
            var stepIndex = 0
            while (stepIndex < initialStepCount) {
                val activePlan = planHolder.currentPlan ?: break
                val step = activePlan.steps.getOrNull(stepIndex) ?: break
                if (step.status == CodePlanStep.STATUS_DONE || step.status == CodePlanStep.STATUS_SKIPPED) {
                    stepIndex++
                    continue
                }

                val handle = resolveAssigneeHandle(activePlan, step)
                val subDef = resolveSubagentDefinition(handle)

                // Coalesce consecutive @miniapp steps that target the same HTML file into ONE build pass.
                if (subDef.handle == HANDLE_MINIAPP) {
                    val group = collectMiniAppGroup(activePlan, stepIndex)
                    if (group.size > 1) {
                        for (g in group) {
                            planHolder.updateStep(g.id, CodePlanStep.STATUS_IN_PROGRESS, note = null)
                        }
                        val mergedBrief = buildMergedMiniAppBrief(
                            userMessage = request.userMessage,
                            plan = planHolder.currentPlan ?: activePlan,
                            group = group,
                            verifiedNotes = session.verifiedNotes,
                        )
                        executeMiniAppGroupStep(
                            session = session,
                            subDef = subDef,
                            plan = planHolder.currentPlan ?: activePlan,
                            group = group,
                            mergedBrief = mergedBrief,
                        )
                        retryFailedMiniAppGroup(session, planHolder, group, request)
                        stepIndex += group.size
                        continue
                    }
                }

                planHolder.updateStep(step.id, CodePlanStep.STATUS_IN_PROGRESS, note = null)
                val stepBrief = buildStepBrief(
                    userMessage = request.userMessage,
                    plan = planHolder.currentPlan ?: activePlan,
                    step = step,
                    verifiedNotes = session.verifiedNotes,
                )

                when (subDef.handle) {
                    HANDLE_MINIAPP -> {
                        executeMiniAppStep(session, subDef, planHolder.currentPlan ?: activePlan, step, stepBrief)
                        retryFailedMiniAppStep(session, planHolder, step, request)
                    }
                    HANDLE_REVIEWER -> {
                        session.ranReviewerQa = true
                        runReviewerGateAndOptionalPolish(
                            session = session,
                            reviewerDef = subDef,
                            plan = planHolder.currentPlan ?: activePlan,
                            step = step,
                        )
                    }
                    HANDLE_CODER -> {
                        executeCoderStep(session, subDef, planHolder.currentPlan ?: activePlan, step, stepBrief)
                        retryFailedCoderStep(session, planHolder, step, request)
                    }
                    else -> {
                        executeGenericSubagentStep(session, subDef, step, stepBrief)
                        retryFailedGenericStep(session, subDef, planHolder, step, request)
                    }
                }
                stepIndex++
            }

            // Automatic final QA gate for mini-apps when no explicit reviewer step ran
            val miniAppPath = session.latestMiniAppPath
            if (miniAppPath != null && !session.ranReviewerQa && backend.exists(miniAppPath)) {
                session.ranReviewerQa = true
                val reviewerDef = resolveSubagentDefinition(HANDLE_REVIEWER)
                runReviewerGateAndOptionalPolish(
                    session = session,
                    reviewerDef = reviewerDef,
                    plan = planHolder.currentPlan ?: approvedPlan,
                    step = null,
                )
            }

            // Persist snapshot and reconcile cards strictly from files currently on disk
            val snapshot = finalizeAndPersistChanges(
                conversationId = request.conversationId,
                mutationTracker = session.mutationTracker,
            )
            val reconciledMiniAppCards = buildReconciledMiniAppCards(session, snapshot)
            val finalCards = assembleFinalCards(session, snapshot, reconciledMiniAppCards)
            val hasHtmlArtifact = reconciledMiniAppCards.isNotEmpty() ||
                session.latestMiniAppPath != null ||
                (snapshot?.changes?.any { CodeTools.isHtmlPath(it.path) } == true)

            // Fast final summary offloaded to NanoMode.FAST with thinking=false
            session.activeSubagent = null
            session.currentActivity = "Summarizing results"
            session.emitLive()

            val finalText = generateFastFinalSummary(
                session = session,
                finalPlan = planHolder.currentPlan ?: approvedPlan,
                snapshot = snapshot,
                reconciledMiniAppCards = reconciledMiniAppCards,
                hasHtmlArtifact = hasHtmlArtifact,
            )
            session.currentText = finalText
            session.currentActivity = null
            session.activeSubagent = null

            val finalSources = session.collectedSources.distinctBy { it.url }
            onUpdate(
                CodeLiveUpdate(
                    text = finalText,
                    thoughts = session.currentThoughts,
                    activity = null,
                    activeSubagent = null,
                    currentPlan = planHolder.currentPlan,
                    pendingApproval = null,
                    actionCards = finalCards,
                    sources = finalSources,
                    searchQuery = session.latestSearchQuery,
                ),
            )

            CodeTurnOutcome(
                text = finalText,
                thoughts = session.currentThoughts,
                actionCards = finalCards,
                sources = finalSources,
                searchQuery = session.latestSearchQuery,
                subagentTraces = session.subagentTraces.toList(),
                plan = planHolder.currentPlan,
                snapshot = snapshot,
                toolCallsCount = session.toolCallsCount,
                subagentCallsCount = session.subagentCallsCount,
                qaScreenshotPath = session.qaScreenshotPath,
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                finalizeAndPersistChanges(
                    conversationId = request.conversationId,
                    mutationTracker = session.mutationTracker,
                )
            }
            throw ce
        }
    }

    /**
     * Re-runs a failed step up to [CodeRunnerConfig.maxStepRetries] times, feeding the failure note
     * back into the brief so the retry knows exactly what broke.
     */
    private suspend fun retryFailedStep(
        session: SessionState,
        stepId: String,
        rerun: suspend (String) -> Unit,
    ) {
        var attempt = 0
        while (attempt < config.maxStepRetries) {
            val plan = session.planHolder.currentPlan ?: return
            val step = plan.steps.firstOrNull { it.id == stepId } ?: return
            if (step.status != CodePlanStep.STATUS_FAILED) return
            attempt++
            session.currentActivity = "Retrying step $stepId (attempt ${attempt + 1}/${config.maxStepRetries + 1})"
            session.emitLive()
            val failureNote = step.note.takeIf { it.isNotBlank() }
                ?: "Previous attempt failed with no reported error."
            val retryBrief = buildString {
                append("RETRY of failed step. Prior failure:\n")
                append(PromptFormat.clamp(failureNote, 500).first)
                append("\n\nFix the reported problem and satisfy the step fully.\n\n")
                append(
                    buildStepBrief(
                        userMessage = session.request.userMessage,
                        plan = plan,
                        step = step,
                        verifiedNotes = session.verifiedNotes,
                    ),
                )
            }
            rerun(retryBrief)
        }
    }

    private suspend fun retryFailedMiniAppStep(
        session: SessionState,
        planHolder: MutablePlanHolder,
        step: CodePlanStep,
        request: CodeTurnRequest,
    ) {
        retryFailedStep(session, step.id) { brief ->
            val plan = session.planHolder.currentPlan
            if (plan != null) {
                executeMiniAppStep(
                    session = session,
                    subDef = resolveSubagentDefinition(HANDLE_MINIAPP),
                    plan = plan,
                    step = step,
                    stepBrief = brief,
                )
            }
        }
    }

    private suspend fun retryFailedMiniAppGroup(
        session: SessionState,
        planHolder: MutablePlanHolder,
        group: List<CodePlanStep>,
        request: CodeTurnRequest,
    ) {
        // Retry the whole merged group if any step failed.
        if (group.none { planHolder.currentPlan?.steps?.firstOrNull { s -> s.id == it.id }?.status == CodePlanStep.STATUS_FAILED }) {
            return
        }
        retryFailedStep(session, group.first().id) { brief ->
            val plan = session.planHolder.currentPlan
            if (plan != null) {
                val merged = buildMergedMiniAppBrief(
                    userMessage = request.userMessage,
                    plan = plan,
                    group = group,
                    verifiedNotes = session.verifiedNotes,
                )
                executeMiniAppGroupStep(
                    session = session,
                    subDef = resolveSubagentDefinition(HANDLE_MINIAPP),
                    plan = plan,
                    group = group,
                    mergedBrief = merged,
                )
            }
        }
    }

    private suspend fun retryFailedCoderStep(
        session: SessionState,
        planHolder: MutablePlanHolder,
        step: CodePlanStep,
        request: CodeTurnRequest,
    ) {
        retryFailedStep(session, step.id) { brief ->
            val plan = session.planHolder.currentPlan
            if (plan != null) {
                executeCoderStep(
                    session = session,
                    subDef = resolveSubagentDefinition(HANDLE_CODER),
                    plan = plan,
                    step = step,
                    stepBrief = brief,
                )
            }
        }
    }

    private suspend fun retryFailedGenericStep(
        session: SessionState,
        subDef: SubagentDefinition,
        planHolder: MutablePlanHolder,
        step: CodePlanStep,
        request: CodeTurnRequest,
    ) {
        retryFailedStep(session, step.id) { brief ->
            executeGenericSubagentStep(session, subDef, step, brief)
        }
    }

    private suspend fun executeMiniAppStep(
        session: SessionState,
        subDef: SubagentDefinition,
        plan: CodePlan,
        step: CodePlanStep,
        stepBrief: String,
    ) {
        val preferredHtmlPath = step.files.firstOrNull { CodeTools.isHtmlPath(it) }
        session.activeSubagent = subDef.handle
        session.currentActivity = "Building ${preferredHtmlPath ?: MiniAppHtml.DEFAULT_FILENAME}"
        session.emitLive()

        val outcome = subagentRunner.runMiniAppTask(
            task = stepBrief,
            designSpec = plan.designSpec,
            preferredTargetPath = preferredHtmlPath,
            parentMode = session.request.modelMode,
            thinkingOnFirstAttempt = false,
            captureScreenshot = config.enableVisualMiniAppQa,
            maxAttempts = config.maxStepAttempts,
            mutationTracker = session.mutationTracker,
            approvalController = session.approvalController,
            onProgress = { act ->
                session.currentActivity = act
                session.emitLive()
            },
            definition = subDef,
        )

        session.activeSubagent = null
        session.recordOutcome(outcome)

        val outPath = outcome.latestMiniAppPath
        if (outcome.trace.status == SubagentRunStatus.COMPLETED && outPath != null) {
            session.latestMiniAppPath = outPath
            outcome.latestMiniAppCheck?.let { check ->
                session.latestMiniAppCheck = check
                check.screenshotPath?.takeIf { it.isNotBlank() }?.let { session.qaScreenshotPath = it }
                backend.readFile(outPath)?.let { htmlOnDisk ->
                    session.verifiedHtmlCache[outPath] = CachedMiniAppCheck(
                        html = htmlOnDisk,
                        result = check,
                        withScreenshot = config.enableVisualMiniAppQa,
                    )
                }
            }
        } else if (outPath != null && session.latestMiniAppPath == null && backend.exists(outPath)) {
            session.latestMiniAppPath = outPath
        }

        if (outcome.trace.status == SubagentRunStatus.COMPLETED) {
            val note = outcome.trace.report.lineSequence().firstOrNull().orEmpty().take(180)
            session.planHolder.updateStep(step.id, CodePlanStep.STATUS_DONE, note = note)
            session.verifiedNotes += "Step ${step.id} (${step.title}): ${PromptFormat.clamp(outcome.trace.report, 260).first}"
        } else {
            val note = PromptFormat.clamp(outcome.trace.report, 180).first
            session.planHolder.updateStep(step.id, CodePlanStep.STATUS_FAILED, note = note)
        }
    }

    private fun resolveGroupHtmlTarget(step: CodePlanStep): String? =
        step.files.firstOrNull { CodeTools.isHtmlPath(it) }
            ?.let { CodePathPolicy.normalizeRelativePath(it, allowHidden = false) ?: it.trim() }

    /** Collects the run of consecutive incomplete miniapp steps (starting at [startIndex]) sharing one HTML target. */
    private fun collectMiniAppGroup(plan: CodePlan, startIndex: Int): List<CodePlanStep> {
        val first = plan.steps[startIndex]
        var target = resolveGroupHtmlTarget(first)
        val group = mutableListOf(first)
        var idx = startIndex + 1
        while (idx < plan.steps.size) {
            val next = plan.steps[idx]
            if (next.status == CodePlanStep.STATUS_DONE || next.status == CodePlanStep.STATUS_SKIPPED) break
            if (resolveSubagentDefinition(resolveAssigneeHandle(plan, next)).handle != HANDLE_MINIAPP) break
            val nextTarget = resolveGroupHtmlTarget(next)
            if (target != null && nextTarget != null && !nextTarget.equals(target, ignoreCase = true)) break
            if (target == null) target = nextTarget
            group += next
            idx++
        }
        return group
    }

    private suspend fun buildMergedMiniAppBrief(
        userMessage: String,
        plan: CodePlan,
        group: List<CodePlanStep>,
        verifiedNotes: List<String>,
    ): String {
        val base = buildStepBrief(
            userMessage = userMessage,
            plan = plan,
            step = group.first(),
            verifiedNotes = verifiedNotes,
        )
        val head = base.substringBefore("\n## Current Step")
        return buildString {
            append(head.trimEnd())
            append("\n\n## Combined Build Steps\n")
            append("Build ONE complete, cohesive app in a single pass that satisfies ALL of these steps:\n")
            for (g in group) {
                append("- Step ").append(g.id).append(": ").append(g.title)
                if (g.details.isNotBlank()) {
                    append(" — ").append(PromptFormat.clamp(g.details.trim(), 400).first)
                }
                if (g.acceptanceCheck.isNotBlank()) {
                    append(" (check: ").append(PromptFormat.clamp(g.acceptanceCheck.trim(), 200).first).append(')')
                }
                append('\n')
            }
        }.trim()
    }

    private suspend fun executeMiniAppGroupStep(
        session: SessionState,
        subDef: SubagentDefinition,
        plan: CodePlan,
        group: List<CodePlanStep>,
        mergedBrief: String,
    ) {
        val preferredHtmlPath = group.firstNotNullOfOrNull { resolveGroupHtmlTarget(it) }
        session.activeSubagent = subDef.handle
        session.currentActivity = "Building ${preferredHtmlPath ?: MiniAppHtml.DEFAULT_FILENAME}"
        session.emitLive()

        val outcome = subagentRunner.runMiniAppTask(
            task = mergedBrief,
            designSpec = plan.designSpec,
            preferredTargetPath = preferredHtmlPath,
            parentMode = session.request.modelMode,
            thinkingOnFirstAttempt = false,
            captureScreenshot = config.enableVisualMiniAppQa,
            maxAttempts = config.maxStepAttempts,
            mutationTracker = session.mutationTracker,
            approvalController = session.approvalController,
            onProgress = { act ->
                session.currentActivity = act
                session.emitLive()
            },
            definition = subDef,
        )

        session.activeSubagent = null
        session.recordOutcome(outcome)

        val outPath = outcome.latestMiniAppPath
        if (outcome.trace.status == SubagentRunStatus.COMPLETED && outPath != null) {
            session.latestMiniAppPath = outPath
            outcome.latestMiniAppCheck?.let { check ->
                session.latestMiniAppCheck = check
                check.screenshotPath?.takeIf { it.isNotBlank() }?.let { session.qaScreenshotPath = it }
                backend.readFile(outPath)?.let { htmlOnDisk ->
                    session.verifiedHtmlCache[outPath] = CachedMiniAppCheck(
                        html = htmlOnDisk,
                        result = check,
                        withScreenshot = config.enableVisualMiniAppQa,
                    )
                }
            }
        } else if (outPath != null && session.latestMiniAppPath == null && backend.exists(outPath)) {
            session.latestMiniAppPath = outPath
        }

        val ok = outcome.trace.status == SubagentRunStatus.COMPLETED
        val note = if (ok) {
            outcome.trace.report.lineSequence().firstOrNull().orEmpty().take(180)
        } else {
            PromptFormat.clamp(outcome.trace.report, 180).first
        }
        for (g in group) {
            session.planHolder.updateStep(
                g.id,
                if (ok) CodePlanStep.STATUS_DONE else CodePlanStep.STATUS_FAILED,
                note = note,
            )
        }
        if (ok) {
            val titles = group.joinToString("; ") { it.title }
            session.verifiedNotes += "Steps ${group.joinToString(",") { it.id }} ($titles): ${PromptFormat.clamp(outcome.trace.report, 260).first}"
        }
    }

    private suspend fun executeCoderStep(
        session: SessionState,
        subDef: SubagentDefinition,
        plan: CodePlan,
        step: CodePlanStep,
        stepBrief: String,
    ) {
        val normalizedStepFiles = step.files.mapNotNull {
            CodePathPolicy.normalizeRelativePath(it, allowHidden = false)
        }
        val isGreenfieldPython = normalizedStepFiles.isNotEmpty() &&
            normalizedStepFiles.all { it.endsWith(".py", ignoreCase = true) } &&
            sandbox != null &&
            normalizedStepFiles.none { backend.exists(it) }

        session.activeSubagent = subDef.handle
        session.currentActivity = "Implementing ${step.title}"
        session.emitLive()

        var usedDirectCoder = false
        var outcome: SubagentInvocationOutcome? = null
        if (isGreenfieldPython) {
            outcome = subagentRunner.runDirectArtifactCoder(
                definition = subDef,
                task = stepBrief,
                designSpec = plan.designSpec,
                expectedFiles = normalizedStepFiles,
                verificationHint = step.acceptanceCheck,
                parentMode = session.request.modelMode,
                thinkingOnRetry = true,
                mutationTracker = session.mutationTracker,
                approvalController = session.approvalController,
                onProgress = { act ->
                    session.currentActivity = act
                    session.emitLive()
                },
            )
            if (outcome != null) {
                usedDirectCoder = true
            }
        }

        if (outcome == null) {
            outcome = subagentRunner.run(
                definition = subDef,
                task = stepBrief,
                parentMode = session.request.modelMode,
                parentThinking = session.request.thinking,
                mutationTracker = session.mutationTracker,
                approvalController = session.approvalController,
                webSearch = webSearch,
                urlFetchEnabled = session.request.urlFetchEnabled,
                onProgress = { act ->
                    session.currentActivity = act
                    session.emitLive()
                },
            )
        }

        session.activeSubagent = null
        session.recordOutcome(outcome)

        // Track or verify HTML artifacts if @coder produced or edited any
        val htmlCandidate = (normalizedStepFiles + outcome.trace.modifiedFiles)
            .firstOrNull { CodeTools.isHtmlPath(it) && backend.exists(it) }
        var stepOk = outcome.trace.status == SubagentRunStatus.COMPLETED
        var stepNote = outcome.trace.report.lineSequence().firstOrNull().orEmpty().take(180)

        if (htmlCandidate != null) {
            val htmlOnDisk = backend.readFile(htmlCandidate)
            if (htmlOnDisk != null) {
                session.latestMiniAppPath = htmlCandidate
                val validation = MiniAppHtml.validate(htmlOnDisk, fallbackTitle = htmlCandidate)
                if (!validation.ok) {
                    stepOk = false
                    stepNote = validation.errors.firstOrNull() ?: "HTML validation failed."
                } else if (miniAppVerifier != null) {
                    val cached = session.verifiedHtmlCache[htmlCandidate]
                    if (cached == null || cached.html != htmlOnDisk) {
                        session.currentActivity = "Verifying $htmlCandidate in WebView"
                        session.emitLive()
                        val rt = if (config.enableVisualMiniAppQa) {
                            miniAppVerifier.verifyWithScreenshot(validation.html)
                        } else {
                            miniAppVerifier.verify(validation.html)
                        }
                        session.latestMiniAppCheck = rt
                        rt.screenshotPath?.takeIf { it.isNotBlank() }?.let { session.qaScreenshotPath = it }
                        session.verifiedHtmlCache[htmlCandidate] = CachedMiniAppCheck(
                            html = htmlOnDisk,
                            result = rt,
                            withScreenshot = config.enableVisualMiniAppQa,
                        )
                        if (!isMiniAppRuntimeClean(rt)) {
                            stepOk = false
                            stepNote = rt.jsErrors.firstOrNull() ?: "WebView runtime check failed."
                        }
                    }
                }
            }
        }

        // For tool-loop @coder on Python files that didn't invoke runPython, run deterministic verification + up to 1 repair
        val pyFilesToCheck = (normalizedStepFiles + outcome.trace.modifiedFiles)
            .distinct()
            .filter { it.endsWith(".py", ignoreCase = true) && backend.exists(it) }
        val ranPythonInSubagent = outcome.trace.toolCalls.any { it.toolName == CodeTools.TOOL_RUN_PYTHON }

        if (!usedDirectCoder && sandbox != null && pyFilesToCheck.isNotEmpty() && !ranPythonInSubagent) {
            session.currentActivity = "Verifying Python files"
            session.emitLive()
            var pyCheck = runDeterministicPythonCheck(session, pyFilesToCheck, step.acceptanceCheck)
            if (pyCheck != null) {
                session.collectedCards += pyCheck.card
                if (!pyCheck.ok) {
                    session.activeSubagent = subDef.handle
                    session.currentActivity = "Repairing Python failure via @${subDef.handle}"
                    session.emitLive()
                    val repairOutcome = subagentRunner.run(
                        definition = subDef,
                        task = buildString {
                            append("Fix Python verification failure:\n")
                            append(PromptFormat.clamp(pyCheck.errorText, 900).first)
                            append("\n\nStep: ").append(step.title)
                            if (step.details.isNotBlank()) {
                                append('\n').append(PromptFormat.clamp(step.details, 400).first)
                            }
                        },
                        parentMode = session.request.modelMode,
                        parentThinking = true,
                        mutationTracker = session.mutationTracker,
                        approvalController = session.approvalController,
                        webSearch = webSearch,
                        urlFetchEnabled = session.request.urlFetchEnabled,
                        onProgress = { act ->
                            session.currentActivity = act
                            session.emitLive()
                        },
                    )
                    session.activeSubagent = null
                    session.recordOutcome(repairOutcome)

                    val updatedPyFiles = (pyFilesToCheck + repairOutcome.trace.modifiedFiles)
                        .distinct()
                        .filter { it.endsWith(".py", ignoreCase = true) && backend.exists(it) }
                    pyCheck = runDeterministicPythonCheck(session, updatedPyFiles, step.acceptanceCheck)
                    if (pyCheck != null) {
                        session.collectedCards += pyCheck.card
                    }
                    stepOk = (pyCheck?.ok == true) && repairOutcome.trace.status == SubagentRunStatus.COMPLETED
                    stepNote = if (stepOk) {
                        "Verified after Python repair: ${pyCheck?.summary?.lineSequence()?.firstOrNull().orEmpty()}".take(180)
                    } else {
                        (pyCheck?.errorText ?: repairOutcome.trace.report).lineSequence().firstOrNull().orEmpty().take(180)
                    }
                } else {
                    stepOk = outcome.trace.status == SubagentRunStatus.COMPLETED
                    if (stepOk && stepNote.isBlank()) {
                        stepNote = pyCheck.summary.lineSequence().firstOrNull().orEmpty().take(180)
                    }
                }
            }
        }

        if (stepOk) {
            session.planHolder.updateStep(step.id, CodePlanStep.STATUS_DONE, note = stepNote)
            session.verifiedNotes += "Step ${step.id} (${step.title}): ${PromptFormat.clamp(outcome.trace.report, 260).first}"
        } else {
            session.planHolder.updateStep(step.id, CodePlanStep.STATUS_FAILED, note = stepNote)
        }
    }

    private suspend fun executeGenericSubagentStep(
        session: SessionState,
        subDef: SubagentDefinition,
        step: CodePlanStep,
        stepBrief: String,
    ) {
        session.activeSubagent = subDef.handle
        session.currentActivity = "Running @${subDef.handle}"
        session.emitLive()

        val outcome = subagentRunner.run(
            definition = subDef,
            task = stepBrief,
            parentMode = session.request.modelMode,
            parentThinking = session.request.thinking,
            mutationTracker = session.mutationTracker,
            approvalController = session.approvalController,
            webSearch = webSearch,
            urlFetchEnabled = session.request.urlFetchEnabled,
            onProgress = { act ->
                session.currentActivity = act
                session.emitLive()
            },
        )

        session.activeSubagent = null
        session.recordOutcome(outcome)

        val touchedHtml = (outcome.trace.modifiedFiles + listOfNotNull(outcome.latestMiniAppPath))
            .firstOrNull { CodeTools.isHtmlPath(it) && backend.exists(it) }
        if (touchedHtml != null) {
            session.latestMiniAppPath = touchedHtml
        }

        if (outcome.trace.status == SubagentRunStatus.COMPLETED) {
            val note = outcome.trace.report.lineSequence().firstOrNull().orEmpty().take(180)
            session.planHolder.updateStep(step.id, CodePlanStep.STATUS_DONE, note = note)
            session.verifiedNotes += "Step ${step.id} (${step.title}): ${PromptFormat.clamp(outcome.trace.report, 260).first}"
        } else {
            val note = PromptFormat.clamp(outcome.trace.report, 180).first
            session.planHolder.updateStep(step.id, CodePlanStep.STATUS_FAILED, note = note)
        }
    }

    private suspend fun runReviewerGateAndOptionalPolish(
        session: SessionState,
        reviewerDef: SubagentDefinition,
        plan: CodePlan,
        step: CodePlanStep?,
    ) {
        val rawTargets = if (step != null && step.files.isNotEmpty()) {
            step.files
        } else {
            (listOfNotNull(session.latestMiniAppPath) + session.mutationTracker.touchedPaths()).distinct()
        }

        val targetFileContents = LinkedHashMap<String, String>()
        for (rawPath in rawTargets.take(6)) {
            val norm = CodePathPolicy.normalizeRelativePath(rawPath, allowHidden = false) ?: rawPath.trim()
            if (norm.isEmpty()) continue
            val content = backend.readFile(norm) ?: continue
            targetFileContents[norm] = content
        }
        if (targetFileContents.isEmpty() && session.latestMiniAppPath != null) {
            val mp = session.latestMiniAppPath!!
            backend.readFile(mp)?.let { targetFileContents[mp] = it }
        }

        val htmlTargetPath = targetFileContents.keys.firstOrNull { CodeTools.isHtmlPath(it) }
            ?: session.latestMiniAppPath?.takeIf { backend.exists(it) }
            ?: step?.files?.firstOrNull { CodeTools.isHtmlPath(it) }
                ?.let { CodePathPolicy.normalizeRelativePath(it, allowHidden = false) ?: it.trim() }
        if (htmlTargetPath != null && htmlTargetPath !in targetFileContents) {
            backend.readFile(htmlTargetPath)?.let { targetFileContents[htmlTargetPath] = it }
        }
        val pyTargetPaths = targetFileContents.keys.filter { it.endsWith(".py", ignoreCase = true) }

        var deterministicOk = true
        var deterministicSummary = "Deterministic checks passed."
        var currentHtmlRuntime: MiniAppRuntimeCheckResult? = null
        var reviewScreenshotPath: String? = null

        if (htmlTargetPath != null) {
            val htmlContent = targetFileContents[htmlTargetPath]
            if (htmlContent == null) {
                deterministicOk = false
                deterministicSummary = "Expected HTML file '$htmlTargetPath' is missing on disk."
            } else {
                val validation = MiniAppHtml.validate(htmlContent, fallbackTitle = htmlTargetPath)
                if (!validation.ok) {
                    deterministicOk = false
                    deterministicSummary = "Static HTML validation failed for $htmlTargetPath: ${validation.errors.joinToString("; ")}"
                } else {
                    session.latestMiniAppPath = htmlTargetPath
                    if (miniAppVerifier != null) {
                        val cached = session.verifiedHtmlCache[htmlTargetPath]
                        val rt = if (cached != null &&
                            cached.html == htmlContent &&
                            (!config.enableVisualMiniAppQa || cached.withScreenshot)
                        ) {
                            cached.result
                        } else {
                            session.currentActivity = "Verifying $htmlTargetPath in WebView"
                            session.emitLive()
                            val checked = if (config.enableVisualMiniAppQa) {
                                miniAppVerifier.verifyWithScreenshot(validation.html)
                            } else {
                                miniAppVerifier.verify(validation.html)
                            }
                            session.verifiedHtmlCache[htmlTargetPath] = CachedMiniAppCheck(
                                html = htmlContent,
                                result = checked,
                                withScreenshot = config.enableVisualMiniAppQa,
                            )
                            checked
                        }
                        currentHtmlRuntime = rt
                        session.latestMiniAppCheck = rt
                        rt.screenshotPath?.takeIf { it.isNotBlank() }?.let { shot ->
                            session.qaScreenshotPath = shot
                            reviewScreenshotPath = shot
                        }
                        if (isMiniAppRuntimeClean(rt)) {
                            deterministicOk = true
                            deterministicSummary = buildHtmlDeterministicSummary(htmlTargetPath, validation, rt)
                        } else {
                            deterministicOk = false
                            deterministicSummary = buildHtmlFailureSummary(htmlTargetPath, validation, rt)
                        }
                    } else {
                        deterministicOk = true
                        deterministicSummary = "Static HTML validation passed for '${validation.title}' (${validation.html.length} chars)."
                    }
                }
            }
        } else if (pyTargetPaths.isNotEmpty() && sandbox != null) {
            session.currentActivity = "Checking Python modules"
            session.emitLive()
            val pyCheck = runDeterministicPythonCheck(
                session = session,
                pyPaths = pyTargetPaths,
                acceptanceCheck = step?.acceptanceCheck.orEmpty(),
            )
            if (pyCheck != null) {
                session.collectedCards += pyCheck.card
                deterministicOk = pyCheck.ok
                deterministicSummary = pyCheck.summary
            }
        } else if (step != null && step.files.isNotEmpty() && targetFileContents.isEmpty()) {
            deterministicOk = false
            deterministicSummary = "Expected file(s) missing on disk: ${step.files.joinToString(", ")}"
        }

        session.activeSubagent = reviewerDef.handle
        session.currentActivity = "Reviewing via @${reviewerDef.handle}"
        session.emitLive()

        val review = subagentRunner.runStructuredReview(
            definition = reviewerDef,
            goal = session.request.userMessage,
            designSpec = plan.designSpec,
            stepTitle = step?.title ?: "Final Visual & Spec QA",
            acceptanceCheck = step?.acceptanceCheck?.takeIf { it.isNotBlank() }
                ?: "Verify all requested features, controls, layout, and runtime checks pass.",
            deterministicOk = deterministicOk,
            deterministicSummary = deterministicSummary,
            targetFileContents = targetFileContents,
            screenshotPath = reviewScreenshotPath,
            parentMode = session.request.modelMode,
            thinking = session.request.thinking,
            onProgress = { act ->
                session.currentActivity = act
                session.emitLive()
            },
        )

        session.activeSubagent = null
        session.subagentTraces += review.trace
        session.collectedCards += review.card
        session.subagentCallsCount++
        session.toolCallsCount += review.trace.toolCalls.size
        if (review.trace.thoughts.isNotBlank()) {
            session.currentThoughts = if (session.currentThoughts.isBlank()) {
                review.trace.thoughts.trim()
            } else {
                "${session.currentThoughts}\n\n${review.trace.thoughts.trim()}"
            }
        }

        var finalDeterministicOk = deterministicOk
        var finalNote = review.summary

        if (!review.passed && review.feedback.isNotBlank()) {
            if (htmlTargetPath != null) {
                val beforePolishHtml = backend.readFile(htmlTargetPath)
                val beforePolishRuntime = currentHtmlRuntime
                val beforePolishDetOk = deterministicOk
                val miniAppDef = resolveSubagentDefinition(HANDLE_MINIAPP)

                session.activeSubagent = miniAppDef.handle
                session.currentActivity = "Polishing $htmlTargetPath"
                session.emitLive()

                val polishOutcome = subagentRunner.runMiniAppTask(
                    task = "Polish and fix QA issues in $htmlTargetPath: ${PromptFormat.clamp(review.feedback, 600).first}",
                    designSpec = plan.designSpec,
                    preferredTargetPath = htmlTargetPath,
                    initialFeedback = review.feedback,
                    parentMode = session.request.modelMode,
                    thinkingOnFirstAttempt = true,
                    captureScreenshot = config.enableVisualMiniAppQa,
                    maxAttempts = 2,
                    mutationTracker = session.mutationTracker,
                    approvalController = session.approvalController,
                    onProgress = { act ->
                        session.currentActivity = act
                        session.emitLive()
                    },
                    definition = miniAppDef,
                )

                session.activeSubagent = null
                session.recordOutcome(polishOutcome)

                val afterPolishHtml = backend.readFile(htmlTargetPath)
                val afterValidation = afterPolishHtml?.let { MiniAppHtml.validate(it, fallbackTitle = htmlTargetPath) }

                if (polishOutcome.trace.status == SubagentRunStatus.COMPLETED &&
                    afterPolishHtml != null &&
                    afterPolishHtml != beforePolishHtml
                ) {
                    session.latestMiniAppPath = htmlTargetPath
                    val polishRt = polishOutcome.latestMiniAppCheck
                    if (polishRt != null) {
                        session.latestMiniAppCheck = polishRt
                        polishRt.screenshotPath?.takeIf { it.isNotBlank() }?.let { session.qaScreenshotPath = it }
                        session.verifiedHtmlCache[htmlTargetPath] = CachedMiniAppCheck(
                            html = afterPolishHtml,
                            result = polishRt,
                            withScreenshot = config.enableVisualMiniAppQa,
                        )
                    }
                    val runtimeClean = polishRt == null || isMiniAppRuntimeClean(polishRt)
                    finalDeterministicOk = (afterValidation?.ok == true) && runtimeClean
                    finalNote = if (finalDeterministicOk) {
                        "Fixed after 1 QA polish pass"
                    } else {
                        afterValidation?.errors?.firstOrNull() ?: "Polish pass failed final HTML validation"
                    }
                } else if (afterPolishHtml != null && afterPolishHtml == beforePolishHtml) {
                    // Monotonic keep-best preserved the previous verified HTML on disk
                    session.latestMiniAppPath = htmlTargetPath
                    if (beforePolishRuntime != null) {
                        session.latestMiniAppCheck = beforePolishRuntime
                        beforePolishRuntime.screenshotPath?.takeIf { it.isNotBlank() }?.let {
                            session.qaScreenshotPath = it
                        }
                    }
                    finalDeterministicOk = beforePolishDetOk && (afterValidation?.ok == true)
                    finalNote = if (finalDeterministicOk) {
                        "Preserved verified build after polish attempt failed"
                    } else {
                        afterValidation?.errors?.firstOrNull() ?: review.summary
                    }
                } else {
                    finalDeterministicOk = (afterValidation?.ok == true) &&
                        (polishOutcome.latestMiniAppCheck?.let(::isMiniAppRuntimeClean) ?: false)
                    finalNote = afterValidation?.errors?.firstOrNull() ?: review.summary
                }
            } else {
                val coderDef = resolveSubagentDefinition(HANDLE_CODER)
                session.activeSubagent = coderDef.handle
                session.currentActivity = "Fixing QA feedback via @${coderDef.handle}"
                session.emitLive()

                val fixOutcome = subagentRunner.run(
                    definition = coderDef,
                    task = "Fix QA feedback:\n${review.feedback}",
                    parentMode = session.request.modelMode,
                    parentThinking = true,
                    mutationTracker = session.mutationTracker,
                    approvalController = session.approvalController,
                    webSearch = webSearch,
                    urlFetchEnabled = session.request.urlFetchEnabled,
                    onProgress = { act ->
                        session.currentActivity = act
                        session.emitLive()
                    },
                )
                session.activeSubagent = null
                session.recordOutcome(fixOutcome)

                val updatedPyPaths = (pyTargetPaths + fixOutcome.trace.modifiedFiles)
                    .distinct()
                    .filter { it.endsWith(".py", ignoreCase = true) && backend.exists(it) }
                if (updatedPyPaths.isNotEmpty() && sandbox != null) {
                    val pyRecheck = runDeterministicPythonCheck(
                        session = session,
                        pyPaths = updatedPyPaths,
                        acceptanceCheck = step?.acceptanceCheck.orEmpty(),
                    )
                    if (pyRecheck != null) {
                        session.collectedCards += pyRecheck.card
                        finalDeterministicOk = pyRecheck.ok
                        finalNote = if (finalDeterministicOk) "Fixed after 1 QA polish pass" else pyRecheck.errorText
                    }
                } else {
                    finalDeterministicOk = fixOutcome.trace.status == SubagentRunStatus.COMPLETED
                    finalNote = if (finalDeterministicOk) "Fixed after 1 QA polish pass" else fixOutcome.trace.report
                }
            }
        } else if (htmlTargetPath != null) {
            // Re-check disk invariants even when review passed
            val finalDisk = backend.readFile(htmlTargetPath)
            val diskValid = finalDisk?.let { MiniAppHtml.validate(it, fallbackTitle = htmlTargetPath).ok } ?: false
            finalDeterministicOk = finalDeterministicOk && diskValid
        }

        if (step != null) {
            if (finalDeterministicOk) {
                session.planHolder.updateStep(step.id, CodePlanStep.STATUS_DONE, note = finalNote.take(180))
                session.verifiedNotes += "Step ${step.id} (${step.title}): ${PromptFormat.clamp(finalNote, 240).first}"
            } else {
                session.planHolder.updateStep(step.id, CodePlanStep.STATUS_FAILED, note = finalNote.take(180))
            }
        } else if (finalDeterministicOk) {
            session.verifiedNotes += "Final QA: ${PromptFormat.clamp(finalNote, 240).first}"
        }
    }

    private suspend fun runDeterministicPythonCheck(
        session: SessionState,
        pyPaths: List<String>,
        acceptanceCheck: String,
    ): PythonCheckResult? {
        val activeSandbox = sandbox ?: return null
        val pyFiles = LinkedHashMap<String, String>()
        for (path in pyPaths) {
            val content = backend.readFile(path) ?: continue
            pyFiles[path] = content
        }
        if (pyFiles.isEmpty()) return null

        val verifyCode = CodeSubagentRunner.buildPythonVerificationScript(pyFiles, acceptanceCheck)
        val execResult = activeSandbox.execute(
            CodeExecutionRequest(
                code = verifyCode,
                timeoutMs = config.sandboxTimeoutMs,
                files = backend.readAllTextFiles(),
            ),
        )
        syncPythonWrittenFiles(session, execResult)
        val scraped = OutputScraper().process(verifyCode, execResult)
        val card = CodeTools.buildCodeRunCard(verifyCode, execResult, scraped)
        val summary = if (execResult.ok) {
            scraped.text.ifBlank {
                execResult.stdout.trim().ifBlank { "Python verification passed (${execResult.durationMs} ms)." }
            }
        } else {
            execResult.error?.takeIf { it.isNotBlank() }
                ?: execResult.stderr.takeIf { it.isNotBlank() }
                ?: "Python verification failed."
        }
        return PythonCheckResult(
            ok = execResult.ok,
            summary = summary,
            errorText = if (execResult.ok) "" else summary,
            card = card,
        )
    }

    private suspend fun syncPythonWrittenFiles(
        session: SessionState,
        execResult: CodeExecutionResult,
    ) {
        for ((rawPath, fileContent) in execResult.writtenFiles) {
            val norm = CodePathPolicy.normalizeRelativePath(rawPath, allowHidden = false) ?: continue
            if (CodePathPolicy.hasIgnoredSegment(norm)) continue
            if (fileContent.toByteArray(Charsets.UTF_8).size > CodePathPolicy.MAX_TEXT_FILE_BYTES) continue
            val before = backend.readFile(norm)
            if (before != fileContent) {
                val op = if (before == null) FileChangeSnapshot.OP_CREATE else FileChangeSnapshot.OP_EDIT
                val approved = session.approvalController.requestApprovalIfNeeded(
                    path = norm,
                    operation = op,
                    before = before,
                    after = fileContent,
                    summary = "Write $norm from Python",
                )
                if (!approved) continue
                backend.writeFile(norm, fileContent)
                session.mutationTracker.recordChange(path = norm, beforeIfFirst = before, after = fileContent)
            }
            if (norm.endsWith(".svg", ignoreCase = true)) {
                CodeTools.buildSvgCardIfValid(norm, fileContent)?.let { session.collectedCards += it }
            } else if (CodeTools.isHtmlPath(norm)) {
                session.latestMiniAppPath = norm
            }
        }
    }

    private suspend fun buildReconciledMiniAppCards(
        session: SessionState,
        snapshot: TurnChangeSnapshot?,
    ): List<ActionCard> {
        val candidatePaths = LinkedHashSet<String>()
        if (snapshot != null) {
            for (change in snapshot.changes) {
                if (CodeTools.isHtmlPath(change.path)) {
                    candidatePaths += normalizeCardPath(change.path)
                }
            }
        }
        session.latestMiniAppPath?.let { candidatePaths += normalizeCardPath(it) }
        for (card in session.collectedCards) {
            if (card.kind == ActionCardKind.MINI_APP) {
                val fn = card.params["filename"] ?: continue
                if (CodeTools.isHtmlPath(fn)) {
                    candidatePaths += normalizeCardPath(fn)
                }
            }
        }
        if (candidatePaths.isEmpty()) return emptyList()

        val cards = mutableListOf<ActionCard>()
        for (htmlPath in candidatePaths) {
            val onDisk = backend.readFile(htmlPath) ?: continue
            val validation = MiniAppHtml.validate(onDisk, fallbackTitle = htmlPath)
            if (!validation.ok || validation.html.isBlank()) continue

            val cached = session.verifiedHtmlCache[htmlPath]?.takeIf { it.html == onDisk }?.result
                ?: if (htmlPath == session.latestMiniAppPath && session.latestMiniAppCheck != null) {
                    val lastCheck = session.latestMiniAppCheck!!
                    if (session.verifiedHtmlCache[htmlPath] == null || session.verifiedHtmlCache[htmlPath]?.html == onDisk) {
                        lastCheck
                    } else {
                        null
                    }
                } else {
                    null
                }

            val isVerified = if (miniAppVerifier == null) {
                true
            } else {
                cached != null && isMiniAppRuntimeClean(cached)
            }

            cards += ActionCard(
                kind = ActionCardKind.MINI_APP,
                title = validation.title,
                subtitle = "Interactive mini-app · offline",
                params = mapOf(
                    "html" to PromptFormat.clamp(validation.html, MiniAppHtml.MAX_HTML_CHARS).first,
                    "filename" to htmlPath,
                    "title" to validation.title,
                    "verified" to isVerified.toString(),
                ),
            )
        }
        return cards
    }

    private fun assembleFinalCards(
        session: SessionState,
        snapshot: TurnChangeSnapshot?,
        reconciledMiniAppCards: List<ActionCard>,
    ): List<ActionCard> {
        val out = mutableListOf<ActionCard>()
        val latestSvgByFile = LinkedHashMap<String, ActionCard>()
        val otherCards = mutableListOf<ActionCard>()

        for (card in session.collectedCards) {
            when (card.kind) {
                ActionCardKind.CODE_PLAN, ActionCardKind.FILE_CHANGES, ActionCardKind.MINI_APP -> Unit
                ActionCardKind.SVG_CHART -> {
                    val key = normalizeCardPath(card.params["filename"] ?: card.title)
                    latestSvgByFile[key] = card
                }
                else -> otherCards += card
            }
        }

        out += reconciledMiniAppCards
        out += latestSvgByFile.values
        session.planHolder.currentPlan?.let { out += CodeTools.buildPlanCard(it) }
        out += otherCards
        if (snapshot != null) {
            out += buildFileChangesCard(snapshot)
        }
        out += RunSummaryJson.buildCard(
            plan = session.planHolder.currentPlan,
            snapshot = snapshot,
            subagentTraces = session.subagentTraces,
            hasMiniApp = reconciledMiniAppCards.isNotEmpty(),
            elapsedMs = (System.currentTimeMillis() - session.startedAtMs).coerceAtLeast(1L),
        )
        return out
    }

    private suspend fun generateFastFinalSummary(
        session: SessionState,
        finalPlan: CodePlan,
        snapshot: TurnChangeSnapshot?,
        reconciledMiniAppCards: List<ActionCard>,
        hasHtmlArtifact: Boolean,
    ): String {
        val summaryMode = if (llm.isModeReady(NanoMode.FAST)) NanoMode.FAST else session.request.modelMode
        val summarySystem = if (hasHtmlArtifact) {
            AgentSchemas.SYNTHESIZER_MINI_APP_SYSTEM_PROMPT
        } else {
            AgentSchemas.SYNTHESIZER_SYSTEM_PROMPT
        }
        val summaryPrompt = buildSummaryPrompt(
            userMessage = session.request.userMessage,
            plan = finalPlan,
            snapshot = snapshot,
            verifiedNotes = session.verifiedNotes,
            miniAppCheck = session.latestMiniAppCheck,
            miniAppCardCount = reconciledMiniAppCards.size,
            qaScreenshotPath = session.qaScreenshotPath,
        )

        val resp = try {
            llm.generate(
                CodeLlmRequest(
                    mode = summaryMode,
                    thinking = false,
                    systemPrompt = summarySystem,
                    history = listOf(Turn(Role.USER, summaryPrompt)),
                    temperature = 0.2f,
                    maxOutputTokens = 384,
                    declarations = emptyList(),
                    toolRounds = emptyList(),
                ),
            ) { chunkText, _ ->
                val visible = PromptFormat.visibleText(chunkText, isFinal = false)
                val cleaned = if (hasHtmlArtifact) MiniAppHtml.stripLeakedHtmlBlocks(visible) else visible
                if (cleaned.isNotEmpty()) {
                    session.currentText = cleaned
                    session.emitLive()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }

        val cleanedText = resp?.text?.let { raw ->
            val visible = PromptFormat.visibleText(raw, isFinal = true).trim()
            if (hasHtmlArtifact) MiniAppHtml.stripLeakedHtmlBlocks(visible) else visible
        }.orEmpty()

        return cleanedText.ifBlank {
            buildDeterministicSummaryFallback(
                plan = finalPlan,
                snapshot = snapshot,
                reconciledMiniAppCards = reconciledMiniAppCards,
                verifiedNotes = session.verifiedNotes,
            )
        }
    }

    private fun buildSummaryPrompt(
        userMessage: String,
        plan: CodePlan,
        snapshot: TurnChangeSnapshot?,
        verifiedNotes: List<String>,
        miniAppCheck: MiniAppRuntimeCheckResult?,
        miniAppCardCount: Int,
        qaScreenshotPath: String?,
    ): String = buildString {
        append("Goal: ").append(PromptFormat.clamp(userMessage.trim(), 320).first).append('\n')
        append("Plan: ").append(plan.title).append('\n')
        for (s in plan.steps) {
            append("- [").append(s.status).append("] (").append(s.id).append(") ").append(s.title)
            if (s.note.isNotBlank()) {
                append(" — ").append(PromptFormat.clamp(s.note, 120).first)
            }
            append('\n')
        }
        val changes = snapshot?.changes.orEmpty()
        if (changes.isNotEmpty()) {
            append("Modified files:\n")
            for (c in changes) {
                append("- ").append(c.path).append(" (").append(c.operation.lowercase(Locale.ROOT))
                append(", +").append(c.addedLines).append("/-").append(c.removedLines).append(")\n")
            }
        }
        if (miniAppCardCount > 0 || miniAppCheck != null) {
            append("Mini-app cards embedded: ").append(miniAppCardCount)
            if (miniAppCheck != null) {
                append(", runtimeClean=").append(isMiniAppRuntimeClean(miniAppCheck))
            }
            if (!qaScreenshotPath.isNullOrBlank()) {
                append(", visualQaScreenshot=captured")
            }
            append('\n')
        }
        if (verifiedNotes.isNotEmpty()) {
            append("Verified notes:\n")
            append(PromptFormat.clamp(verifiedNotes.joinToString("\n"), 900).first)
        }
    }

    private fun buildDeterministicSummaryFallback(
        plan: CodePlan,
        snapshot: TurnChangeSnapshot?,
        reconciledMiniAppCards: List<ActionCard>,
        verifiedNotes: List<String>,
    ): String = buildString {
        val done = plan.steps.count { it.status == CodePlanStep.STATUS_DONE }
        val failed = plan.steps.filter { it.status == CodePlanStep.STATUS_FAILED }
        append("Completed ").append(done).append('/').append(plan.steps.size)
        append(" plan step").append(if (plan.steps.size == 1) "" else "s")
        append(" for **").append(plan.title).append("**.")

        val changes = snapshot?.changes.orEmpty()
        if (changes.isNotEmpty()) {
            append("\n\nModified files:\n")
            for (c in changes) {
                append("- `").append(c.path).append("` (").append(c.operation.lowercase(Locale.ROOT))
                append(", +").append(c.addedLines).append("/-").append(c.removedLines).append(")\n")
            }
        }
        if (reconciledMiniAppCards.isNotEmpty()) {
            val card = reconciledMiniAppCards.first()
            val verified = card.params["verified"] == "true"
            append("\nEmbedded runnable mini-app **").append(card.title).append("** (`")
                .append(card.params["filename"] ?: MiniAppHtml.DEFAULT_FILENAME).append("`, ")
                .append(if (verified) "verified" else "unverified").append(").")
        }
        if (failed.isNotEmpty()) {
            append("\nFailed steps: ").append(failed.joinToString("; ") { "(${it.id}) ${it.title}" })
        } else if (verifiedNotes.isNotEmpty()) {
            append("\n").append(PromptFormat.clamp(verifiedNotes.last(), 220).first)
        }
    }.trim()

    private suspend fun buildStepBrief(
        userMessage: String,
        plan: CodePlan,
        step: CodePlanStep,
        verifiedNotes: List<String>,
    ): String {
        val workspaceIndex = WorkspaceSymbolIndexer.buildIndex(backend, maxChars = 1_400)
        val handle = resolveAssigneeHandle(plan, step)
        val fileContentsBlock = if (handle == HANDLE_CODER || handle == HANDLE_EXPLORE) {
            buildFileContentsBlock(step.files, budgetChars = 2_400)
        } else {
            ""
        }
        return buildString {
            append("## Plan\n")
            append("Title: ").append(plan.title).append('\n')
            if (plan.summary.isNotBlank()) {
                append("Summary: ").append(PromptFormat.clamp(plan.summary.trim(), 320).first).append('\n')
            }
            if (userMessage.isNotBlank()) {
                append("Goal: ").append(PromptFormat.clamp(userMessage.trim(), 300).first).append('\n')
            }
            if (plan.designSpec.isNotBlank()) {
                append("\n## Design Specification\n")
                append(PromptFormat.clamp(plan.designSpec.trim(), 1_100).first).append('\n')
            }
            if (workspaceIndex.isNotBlank()) {
                append("\n## Workspace Symbols\n").append(workspaceIndex).append('\n')
            }
            if (fileContentsBlock.isNotBlank()) {
                append("\n## Current File Contents\n").append(fileContentsBlock).append('\n')
            }
            val failureBlock = buildPriorFailureBlock(plan, step)
            if (failureBlock.isNotBlank()) {
                append("\n## Earlier Step Failures (context — do not repeat these mistakes)\n")
                append(failureBlock).append('\n')
            }
            val conflictBlock = buildFileConflictBlock(plan, step)
            if (conflictBlock.isNotBlank()) {
                append("\n## Shared-File Warning\n")
                append(conflictBlock).append('\n')
            }
            if (verifiedNotes.isNotEmpty()) {
                append("\n## Prior Verified Notes\n")
                append(PromptFormat.clamp(verifiedNotes.joinToString("\n"), 900).first).append('\n')
            }
            append("\n## Current Step\n")
            append("Step ").append(step.id).append(": ").append(step.title).append('\n')
            if (step.details.isNotBlank()) {
                append("Details: ").append(PromptFormat.clamp(step.details.trim(), 700).first).append('\n')
            }
            if (step.files.isNotEmpty()) {
                append("Files: ").append(step.files.joinToString(", ")).append('\n')
            }
            if (step.acceptanceCheck.isNotBlank()) {
                append("Acceptance check: ").append(PromptFormat.clamp(step.acceptanceCheck.trim(), 400).first).append('\n')
            }
        }.trim()
    }

    /**
     * Summarizes failures from earlier steps (by plan order) so downstream steps know what went
     * wrong before them — e.g. a partial edit from a failed prior step may have left files in an
     * unexpected state.
     */
    private fun buildPriorFailureBlock(plan: CodePlan, step: CodePlanStep): String {
        val stepIndex = plan.steps.indexOfFirst { it.id == step.id }
        if (stepIndex <= 0) return ""
        val failures = plan.steps.subList(0, stepIndex).mapNotNull { prior ->
            val note = prior.note.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val failed = prior.status == CodePlanStep.STATUS_FAILED
            val hasFailureSignal = note.contains("fail", ignoreCase = true) ||
                note.contains("error", ignoreCase = true) ||
                note.contains("could not", ignoreCase = true)
            if (failed || hasFailureSignal) {
                "Step ${prior.id} (${prior.title}) [$prior.status]: ${PromptFormat.clamp(note, 200).first}"
            } else {
                null
            }
        }
        if (failures.isEmpty()) return ""
        return PromptFormat.clamp(failures.joinToString("\n"), 600).first
    }

    /**
     * Warns when later steps in the plan edit the same file(s) as this step, so the subagent
     * keeps its changes additive and compatible with what follows.
     */
    private fun buildFileConflictBlock(plan: CodePlan, step: CodePlanStep): String {
        if (step.files.isEmpty()) return ""
        val stepIndex = plan.steps.indexOfFirst { it.id == step.id }
        val laterConflicts = plan.steps
            .drop(stepIndex + 1)
            .filter { later -> later.files.any { laterFile -> step.files.any { same -> pathsOverlap(same, laterFile) } } }
        if (laterConflicts.isEmpty()) return ""
        val shared = laterConflicts.joinToString(", ") { "Step ${it.id} (${it.title})" }
        val sharedFiles = step.files.joinToString(", ")
        return "This step edits $sharedFiles, which later steps ($shared) also touch. " +
            "Keep edits minimal and additive so their assumptions about the file remain valid."
    }

    private fun pathsOverlap(a: String, b: String): Boolean {
        val na = CodePathPolicy.normalizeRelativePath(a, allowHidden = false) ?: a.trim()
        val nb = CodePathPolicy.normalizeRelativePath(b, allowHidden = false) ?: b.trim()
        return na.isNotEmpty() && na.equals(nb, ignoreCase = true)
    }

    /** Inlines up to [budgetChars] of the step's existing files so the subagent sees real code, not just symbols. */
    private suspend fun buildFileContentsBlock(files: List<String>, budgetChars: Int): String {
        if (files.isEmpty()) return ""
        val out = StringBuilder()
        var used = 0
        for (raw in files.distinct()) {
            if (used >= budgetChars) break
            val norm = CodePathPolicy.normalizeRelativePath(raw, allowHidden = false) ?: raw.trim()
            if (norm.isEmpty() || CodeTools.isHtmlPath(norm)) continue
            val content = backend.readFile(norm) ?: continue
            if (content.length > CodePathPolicy.MAX_TEXT_FILE_BYTES) continue
            val remaining = budgetChars - used
            val clipped = if (content.length > remaining) {
                content.take(remaining) + "\n... (truncated)"
            } else {
                content
            }
            out.append("### ").append(norm).append('\n')
                .append("```").append(fileExt(norm)).append('\n')
                .append(clipped).append("\n```\n\n")
            used += clipped.length + norm.length + 16
        }
        return out.toString().trim()
    }

    private fun fileExt(path: String): String =
        path.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)

    internal fun resolveAssigneeHandle(plan: CodePlan, step: CodePlanStep): String {
        val explicit = SubagentHandleValidator.normalize(step.assignee)
        if (explicit.isNotEmpty() && subagentStore.findByHandle(explicit) != null) {
            return explicit
        }

        val titleLower = step.title.lowercase(Locale.ROOT)
        val stepText = "${step.title} ${step.details}".lowercase(Locale.ROOT)
        val hasPyFile = step.files.any { it.endsWith(".py", ignoreCase = true) }
        val hasHtmlFile = step.files.any { CodeTools.isHtmlPath(it) }

        val hasBuildVerbInTitle = BUILD_VERB_REGEX.containsMatchIn(titleLower)
        if (REVIEW_INTENT_REGEX.containsMatchIn(stepText) && !hasBuildVerbInTitle) {
            return HANDLE_REVIEWER
        }
        if (EXPLORE_INTENT_REGEX.containsMatchIn(titleLower) && !hasBuildVerbInTitle) {
            return HANDLE_EXPLORE
        }
        if ((hasHtmlFile && !hasPyFile) ||
            (!hasPyFile && MINIAPP_INDICATOR_REGEX.containsMatchIn("$stepText ${plan.title}".lowercase(Locale.ROOT)))
        ) {
            return HANDLE_MINIAPP
        }
        return HANDLE_CODER
    }

    private fun resolveSubagentDefinition(handle: String): SubagentDefinition =
        subagentStore.findByHandle(handle)
            ?: BUILT_IN_SUBAGENTS.firstOrNull { it.handle == handle }
            ?: BUILT_IN_SUBAGENTS.first { it.handle == HANDLE_CODER }

    private fun buildHtmlDeterministicSummary(
        path: String,
        validation: MiniAppValidationResult,
        rt: MiniAppRuntimeCheckResult,
    ): String = buildString {
        append("Static HTML and WebView runtime checks passed for `$path` ('${validation.title}', ${validation.html.length} chars).")
        if (rt.canvasCount > 0) {
            append(" Canvas count=${rt.canvasCount}, uniqueColors=${rt.canvasUniqueColors}, overflow=${rt.canvasOverflowPx}px.")
        }
        if (rt.controlsTested > 0) {
            append(" Controls tested=${rt.controlsTested}, responsive=${rt.controlResponsive}.")
        }
        if (rt.restartOk != null) {
            append(" Restart ok=${rt.restartOk}.")
        }
        if (!rt.screenshotPath.isNullOrBlank()) {
            append(" Visual screenshot captured.")
        }
    }

    private fun buildHtmlFailureSummary(
        path: String,
        validation: MiniAppValidationResult,
        rt: MiniAppRuntimeCheckResult,
    ): String {
        val problems = mutableListOf<String>()
        if (rt.jsErrors.isNotEmpty()) {
            problems += "JS errors: ${rt.jsErrors.joinToString("; ")}"
        }
        val blankCanvas = !rt.skipped && rt.canvasCount > 0 && rt.canvasUniqueColors in 0..1
        if (blankCanvas) {
            problems += "Blank/monochrome canvas (${rt.canvasUniqueColors} color)"
        }
        val uiErrors = rt.warnings.filter { it.startsWith("UI displayed runtime error text") }
        if (uiErrors.isNotEmpty()) {
            problems += uiErrors.joinToString("; ")
        }
        if (rt.canvasOverflowPx > 12 || rt.horizontalOverflowPx > 12) {
            problems += "Viewport overflow (horizontal=${rt.horizontalOverflowPx}px, canvas=${rt.canvasOverflowPx}px)"
        }
        if (rt.restartOk == false) {
            problems += "Restart/reset failed"
        }
        if (rt.touchControlIssues.isNotEmpty()) {
            problems += rt.touchControlIssues.joinToString("; ")
        }
        if (problems.isEmpty() && !rt.ok) {
            problems += "WebView runtime check failed"
        }
        return "WebView verification failed for `$path` ('${validation.title}'): ${problems.joinToString("; ")}."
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

    private fun normalizeCardPath(raw: String): String =
        CodePathPolicy.normalizeRelativePath(raw, allowHidden = false) ?: raw

    private companion object {
        const val HANDLE_MINIAPP = "miniapp"
        const val HANDLE_CODER = "coder"
        const val HANDLE_REVIEWER = "reviewer"
        const val HANDLE_EXPLORE = "explore"

        val BUILD_VERB_REGEX = Regex("""\b(?:build|create|implement|write|add|draft|scaffold|generate)\b""")
        val REVIEW_INTENT_REGEX = Regex("""\b(?:review|qa|audit|critique|visual\s+check|verify\s+screenshot|screenshot\s+qa|inspect\s+rendered)\b""")
        val EXPLORE_INTENT_REGEX = Regex("""\b(?:explore|discover|search|scan|locate|read-only|analyze\s+codebase)\b""")
        val MINIAPP_INDICATOR_REGEX = Regex(
            """\b(?:mini-?app|html5?|canvas|webview|nanokit|platformer|arcade|game|calculator|dashboard|timer|stopwatch|pomodoro|widget|interactive\s+ui)\b""",
        )
    }
}
