package dev.nanochat.debug

import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.ai.ModelInfo
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.ai.miniapp.MiniAppValidationResult
import dev.nanochat.code.agent.CodeAgentRunner
import dev.nanochat.code.agent.CodeLlm
import dev.nanochat.code.agent.CodeLlmRequest
import dev.nanochat.code.agent.CodeLlmResponse
import dev.nanochat.code.agent.CodePlan
import dev.nanochat.code.agent.CodePlanStep
import dev.nanochat.code.agent.CodeRunnerConfig
import dev.nanochat.code.agent.CodeTurnOutcome
import dev.nanochat.code.agent.CodeTurnRequest
import dev.nanochat.code.agent.MentionParser
import dev.nanochat.code.agent.NanoCodeLlm
import dev.nanochat.code.subagents.SubagentDefinition
import dev.nanochat.code.subagents.SubagentModelChoice
import dev.nanochat.code.subagents.SubagentPermissionTier
import dev.nanochat.code.subagents.SubagentStore
import dev.nanochat.code.workspace.FileChangeSnapshot
import dev.nanochat.code.workspace.ManagedWorkspaceBackend
import dev.nanochat.code.workspace.TurnChangeSnapshot
import dev.nanochat.code.workspace.TurnSnapshotStore
import dev.nanochat.code.workspace.computeUnifiedDiff
import dev.nanochat.code.workspace.countDiffStats
import dev.nanochat.container
import java.io.File
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Debug-only end-to-end verification of NanoChat's dedicated Code Mode:
 *  1. ManagedWorkspaceBackend nested CRUD, grep, find, unified diff, TurnSnapshotStore revert, ZIP round-trip
 *  2. SubagentStore custom subagent create/reload/delete + MentionParser
 *  3. Live Gemini Nano FULL (`CODE` mode) answering a simple conversational question with 0 tool calls
 *  4. Live Gemini Nano FULL (`ASK` mode) inspecting a multi-file workspace read-only (0 mutations)
 *  5. Live Gemini Nano FULL (`PLAN` mode) producing a `CODE_PLAN` card with 0 mutations
 *  6. Live Gemini Nano FULL (`CODE` mode) editing + running Python verification + invoking `@explore` sequentially
 *
 * Launch:
 *   adb shell am start -n dev.nanochat/.debug.CodeModeProbeActivity
 */
class CodeModeProbeActivity : ComponentActivity() {
    private lateinit var out: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 72, 24, 24)
        }
        out = TextView(this).apply { textSize = 11f }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(out)
        }
        root.addView(scroll)
        setContentView(root)

        val probeMode = intent?.getStringExtra("mode").orEmpty()

        lifecycleScope.launch {
            fun log(line: String) {
                Log.i(TAG, line)
                out.append(line + "\n")
            }

            if (probeMode == MODE_PLATFORMER_E2E) {
                runPlatformerPlanAndImplementAudit(::log)
                return@launch
            }

            val probeRoot = File(cacheDir, "code_mode_probe_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                runStage1WorkspaceAndDiff(probeRoot, ::log)
                runStage2SubagentsAndMentions(probeRoot, ::log)
                val wsDir = File(probeRoot, "live_ws").apply { mkdirs() }
                val backend = ManagedWorkspaceBackend(99L, "Probe Workspace", wsDir)
                val snapshotsDir = File(probeRoot, "snapshots").apply { mkdirs() }
                val snapshotStore = TurnSnapshotStore(snapshotsDir)
                seedSampleWorkspace(backend)

                val fullReady = runCatching {
                    container.engine.info(NanoMode.FULL, container.settings.current().preferPreview).isReady
                }.getOrDefault(false)
                if (!fullReady) {
                    log("3..6.LiveNano: SKIPPED (FULL model not ready)")
                } else {
                    val llm = NanoCodeLlm(container.engine, container.settings.current().preferPreview)
                    runStage3NoForcedTools(llm, backend, snapshotStore, ::log)
                    runStage4AskReadOnly(llm, backend, snapshotStore, ::log)
                    runStage5PlanOnly(llm, backend, snapshotStore, ::log)
                    runStage6CodeEditVerifyAndSubagent(llm, backend, snapshotStore, ::log)
                    val gameWsDir = File(probeRoot, "game_audit_ws").apply { mkdirs() }
                    val gameBackend = ManagedWorkspaceBackend(100L, "Game Plan Audit", gameWsDir)
                    runStage7GamePlanAudit(llm, gameBackend, snapshotStore, ::log)
                    val retryWsDir = File(probeRoot, "retry_ws").apply { mkdirs() }
                    val retryBackend = ManagedWorkspaceBackend(101L, "Retry Audit", retryWsDir)
                    runStage8StepRetry(llm, retryBackend, snapshotStore, ::log)
                }
                log("ALL DONE")
            } catch (t: Throwable) {
                log("ERROR: ${t.javaClass.simpleName}: ${t.message}")
                Log.e(TAG, "Probe failed", t)
            } finally {
                runCatching { probeRoot.deleteRecursively() }
            }
        }
    }

    private suspend fun runStage1WorkspaceAndDiff(root: File, log: (String) -> Unit) {
        val wsDir = File(root, "ws1").apply { mkdirs() }
        val backend = ManagedWorkspaceBackend(1L, "Stage1", wsDir)
        val initial = "def add(a, b):\n    return a + b\n"
        backend.writeFile("src/math_ops.py", initial)
        backend.writeFile("README.md", "# Math Helper\nContains addition utilities.\n")

        val edited = "def add(a, b):\n    return a + b\n\ndef mul(a, b):\n    return a * b\n"
        val diff = computeUnifiedDiff("src/math_ops.py", initial, edited)
        val (added, removed) = countDiffStats(initial, edited)
        backend.writeFile("src/math_ops.py", edited)

        val findHits = backend.findFiles("*.py")
        val grepHits = backend.grepFiles("def mul")
        val zipBytes = backend.exportZip()
        val restoreDir = File(root, "ws1_zip").apply { mkdirs() }
        val zipBackend = ManagedWorkspaceBackend(2L, "ZipTarget", restoreDir)
        val importedCount = zipBackend.importZip(zipBytes)

        val snapStore = TurnSnapshotStore(File(root, "snap1"))
        val snap = TurnChangeSnapshot(
            id = "turn-1",
            conversationId = 77L,
            workspaceId = 1L,
            timestamp = System.currentTimeMillis(),
            summary = "Added mul()",
            changes = listOf(
                FileChangeSnapshot(
                    path = "src/math_ops.py",
                    operation = FileChangeSnapshot.OP_EDIT,
                    beforeContent = initial,
                    afterContent = edited,
                    addedLines = added,
                    removedLines = removed,
                    diff = diff,
                ),
            ),
        )
        snapStore.save(snap)
        val revertedFiles = snapStore.revertSnapshot(snap, backend)
        val afterRevert = backend.readFile("src/math_ops.py")
        val loadedSnaps = snapStore.loadAll(77L)

        log(
            "1.WorkspaceDiff: findPy=$findHits grepMul=${grepHits.size}@${grepHits.firstOrNull()?.lineNumber} " +
                "diffStats=+$added/-$removed zipImported=$importedCount revertCount=$revertedFiles " +
                "revertedMatch=${afterRevert == initial} snapReverted=${loadedSnaps.firstOrNull()?.reverted == true}",
        )
    }

    private suspend fun runStage2SubagentsAndMentions(root: File, log: (String) -> Unit) {
        val storeFile = File(root, "subagents.json")
        val store = SubagentStore(storeFile)
        val created = store.upsertCustom(
            SubagentDefinition(
                id = "",
                handle = "doccheck",
                displayName = "Doc Checker",
                description = "Checks README docs read-only.",
                instructions = "Inspect README and cite sections.",
                permissionTier = SubagentPermissionTier.READ_ONLY,
                modelChoice = SubagentModelChoice.FAST,
                maxToolRounds = 4,
            ),
        )
        val reloaded = SubagentStore(storeFile)
        val found = reloaded.findByHandle("@DocCheck") != null
        val deleted = created.getOrNull()?.let { reloaded.deleteCustom(it.id) } ?: false
        val parsed = MentionParser.parseLeadingMention("@explore inspect src/math_ops.py")
        val query = MentionParser.extractMentionQueryAtCursor("ask @exp")
        log(
            "2.Subagents: createOk=${created.isSuccess} reloadFound=$found deleted=$deleted " +
                "mentionHandle=${parsed?.handle} cursorQuery=$query",
        )
    }

    private suspend fun seedSampleWorkspace(backend: ManagedWorkspaceBackend) {
        backend.writeFile(
            "src/math_ops.py",
            """
            def add(a, b):
                return a + b

            def square(n):
                return n * n
            """.trimIndent() + "\n",
        )
        backend.writeFile(
            "README.md",
            "# Demo Math Repo\nModule `src/math_ops.py` provides `add(a, b)` and `square(n)`.\n",
        )
    }

    private suspend fun runStage3NoForcedTools(
        llm: NanoCodeLlm,
        backend: ManagedWorkspaceBackend,
        snapshotStore: TurnSnapshotStore,
        log: (String) -> Unit,
    ) {
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = container.subagents,
            sandbox = container.codeSandbox,
            miniAppVerifier = container.miniAppVerifier,
            turnSnapshotStore = snapshotStore,
        )
        var outText = ""
        var toolCalls = -1
        var err = ""
        val ms = measureTimeMillis {
            runCatching {
                val res = runner.runTurn(
                    CodeTurnRequest(
                        conversationId = 9001L,
                        userMessage = "In one short sentence, what is recursion in programming?",
                        history = listOf(Turn(Role.USER, "In one short sentence, what is recursion in programming?")),
                        interactionMode = CodeInteractionMode.CODE,
                        modelMode = NanoMode.FULL,
                        thinking = false,
                        reviewEdits = false,
                    ),
                )
                outText = res.text
                toolCalls = res.toolCallsCount
            }.onFailure { err = "${it.javaClass.simpleName}:${it.message}" }
        }
        log("3.NoForcedTools: ms=$ms toolCalls=$toolCalls textLen=${outText.length} sample=${outText.replace('\n', ' ').take(90)} err=$err")
    }

    private suspend fun runStage4AskReadOnly(
        llm: NanoCodeLlm,
        backend: ManagedWorkspaceBackend,
        snapshotStore: TurnSnapshotStore,
        log: (String) -> Unit,
    ) {
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = container.subagents,
            sandbox = container.codeSandbox,
            miniAppVerifier = container.miniAppVerifier,
            turnSnapshotStore = snapshotStore,
        )
        var text = ""
        var toolCalls = 0
        var mutated = true
        var err = ""
        val ms = measureTimeMillis {
            runCatching {
                val res = runner.runTurn(
                    CodeTurnRequest(
                        conversationId = 9002L,
                        userMessage = "Read src/math_ops.py and list the exact function names defined in it.",
                        history = listOf(Turn(Role.USER, "Read src/math_ops.py and list the exact function names defined in it.")),
                        interactionMode = CodeInteractionMode.ASK,
                        modelMode = NanoMode.FULL,
                        thinking = false,
                        reviewEdits = false,
                    ),
                )
                text = res.text
                toolCalls = res.toolCallsCount
                mutated = res.snapshot != null
            }.onFailure { err = "${it.javaClass.simpleName}:${it.message}" }
        }
        val mentionsBoth = text.contains("add") && text.contains("square")
        log("4.AskReadOnly: ms=$ms toolCalls=$toolCalls mutated=$mutated mentionsAddAndSquare=$mentionsBoth sample=${text.replace('\n', ' ').take(90)} err=$err")
    }

    private suspend fun runStage5PlanOnly(
        llm: NanoCodeLlm,
        backend: ManagedWorkspaceBackend,
        snapshotStore: TurnSnapshotStore,
        log: (String) -> Unit,
    ) {
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = container.subagents,
            sandbox = container.codeSandbox,
            miniAppVerifier = container.miniAppVerifier,
            turnSnapshotStore = snapshotStore,
        )
        var hasPlanCard = false
        var steps = 0
        var mutated = true
        var err = ""
        val ms = measureTimeMillis {
            runCatching {
                val res = runner.runTurn(
                    CodeTurnRequest(
                        conversationId = 9003L,
                        userMessage = "Plan adding factorial(n) with input validation and unit tests to src/math_ops.py. Submit a plan without editing files.",
                        history = listOf(Turn(Role.USER, "Plan adding factorial(n) with input validation and unit tests to src/math_ops.py. Submit a plan without editing files.")),
                        interactionMode = CodeInteractionMode.PLAN,
                        modelMode = NanoMode.FULL,
                        thinking = false,
                        reviewEdits = false,
                    ),
                )
                hasPlanCard = res.actionCards.any { it.kind == ActionCardKind.CODE_PLAN }
                steps = res.plan?.steps?.size ?: 0
                mutated = res.snapshot != null
            }.onFailure { err = "${it.javaClass.simpleName}:${it.message}" }
        }
        log("5.PlanOnly: ms=$ms hasPlanCard=$hasPlanCard steps=$steps mutated=$mutated err=$err")
    }

    private suspend fun runStage6CodeEditVerifyAndSubagent(
        llm: NanoCodeLlm,
        backend: ManagedWorkspaceBackend,
        snapshotStore: TurnSnapshotStore,
        log: (String) -> Unit,
    ) {
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = container.subagents,
            sandbox = container.codeSandbox,
            miniAppVerifier = container.miniAppVerifier,
            turnSnapshotStore = snapshotStore,
        )
        var editTools = 0
        var hasChangesCard = false
        var hasCube = false
        var exploreStatus = ""
        var exploreTools = 0
        var err = ""

        val editMs = measureTimeMillis {
            runCatching {
                val res = runner.runTurn(
                    CodeTurnRequest(
                        conversationId = 9004L,
                        userMessage = "Add def cube(n): return n * n * n to src/math_ops.py, then run Python to verify from src.math_ops import cube and assert cube(3) == 27.",
                        history = listOf(Turn(Role.USER, "Add def cube(n): return n * n * n to src/math_ops.py, then run Python to verify from src.math_ops import cube and assert cube(3) == 27.")),
                        interactionMode = CodeInteractionMode.CODE,
                        modelMode = NanoMode.FULL,
                        thinking = false,
                        reviewEdits = false,
                    ),
                )
                editTools = res.toolCallsCount
                hasChangesCard = res.actionCards.any { it.kind == ActionCardKind.FILE_CHANGES }
                hasCube = backend.readFile("src/math_ops.py")?.contains("def cube") == true
            }.onFailure { err = "${it.javaClass.simpleName}:${it.message}" }
        }

        val mentionMs = measureTimeMillis {
            runCatching {
                val res = runner.runTurn(
                    CodeTurnRequest(
                        conversationId = 9005L,
                        userMessage = "@explore inspect the workspace files and report what functions exist.",
                        history = listOf(Turn(Role.USER, "@explore inspect the workspace files and report what functions exist.")),
                        interactionMode = CodeInteractionMode.CODE,
                        modelMode = NanoMode.FULL,
                        thinking = false,
                        reviewEdits = false,
                    ),
                )
                val trace = res.subagentTraces.firstOrNull()
                exploreStatus = trace?.status?.name ?: "NONE"
                exploreTools = trace?.toolCalls?.size ?: 0
            }.onFailure {
                val subErr = "${it.javaClass.simpleName}:${it.message}"
                err = if (err.isBlank()) subErr else "$err | $subErr"
            }
        }

        log(
            "6.CodeAndSubagent: editMs=$editMs editTools=$editTools hasChangesCard=$hasChangesCard hasCube=$hasCube " +
                "exploreMs=$mentionMs exploreStatus=$exploreStatus exploreTools=$exploreTools err=$err",
        )
    }

    /**
     * Stage 8: exercises the orchestrator's step-retry path. Runs an approved plan whose first
     * step depends on a file the subagent will initially find broken, then measures whether the
     * retry loop recovers (final step DONE) and how the retry budget was spent.
     */
    private suspend fun runStage8StepRetry(
        llm: NanoCodeLlm,
        backend: ManagedWorkspaceBackend,
        snapshotStore: TurnSnapshotStore,
        log: (String) -> Unit,
    ) {
        backend.writeFile("src/stats.py", "def mean(xs):\n    return sum(xs) / len(xs)\n")
        val plan = CodePlan(
            id = "retry-probe-plan",
            title = "Add median and verify",
            summary = "Extend stats with median and verify with Python.",
            steps = listOf(
                CodePlanStep(
                    id = "s1",
                    title = "Add median function to src/stats.py",
                    details = "Append def median(xs) that returns the middle value of a sorted list (for even length, average the two middle values).",
                    files = listOf("src/stats.py"),
                    acceptanceCheck = "from src.stats import median works and median([1,2,3]) == 2",
                ),
                CodePlanStep(
                    id = "s2",
                    title = "Verify median via Python",
                    details = "Run Python: from stats import median; assert median([1,2,3]) == 2 and median([1,2]) == 1.5",
                    files = listOf("src/stats.py"),
                    acceptanceCheck = "Python assert passes",
                ),
            ),
            approved = true,
        )
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = container.subagents,
            sandbox = container.codeSandbox,
            miniAppVerifier = container.miniAppVerifier,
            turnSnapshotStore = snapshotStore,
            config = CodeRunnerConfig(maxStepRetries = 1),
        )
        var toolCalls = -1
        var subagentCalls = -1
        var finalStatuses = ""
        var hasMedian = false
        var err = ""
        val ms = measureTimeMillis {
            runCatching {
                val res = runner.runTurn(
                    CodeTurnRequest(
                        conversationId = 9007L,
                        userMessage = "Add median to src/stats.py and verify it with Python.",
                        history = listOf(Turn(Role.USER, "Add median to src/stats.py and verify it with Python.")),
                        interactionMode = CodeInteractionMode.CODE,
                        modelMode = NanoMode.FULL,
                        thinking = false,
                        reviewEdits = false,
                        approvedPlan = plan,
                        orchestrateApprovedPlan = true,
                    ),
                )
                toolCalls = res.toolCallsCount
                subagentCalls = res.subagentCallsCount
                finalStatuses = res.plan?.steps?.joinToString(",") { "${it.id}:${it.status}" }.orEmpty()
                hasMedian = backend.readFile("src/stats.py")?.contains("def median") == true
            }.onFailure { err = "${it.javaClass.simpleName}:${it.message}" }
        }
        log(
            "8.StepRetry: ms=$ms toolCalls=$toolCalls subagentCalls=$subagentCalls " +
                "statuses=$finalStatuses hasMedian=$hasMedian err=$err",
        )
    }

    private suspend fun runStage7GamePlanAudit(
        llm: NanoCodeLlm,
        backend: ManagedWorkspaceBackend,
        snapshotStore: TurnSnapshotStore,
        log: (String) -> Unit,
    ) {
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = container.subagents,
            sandbox = container.codeSandbox,
            miniAppVerifier = container.miniAppVerifier,
            turnSnapshotStore = snapshotStore,
        )
        var toolCalls = -1
        var hasPlanCard = false
        var steps = 0
        var mentionsHtmlOrCanvas = false
        var mentionsPygame = false
        var sample = ""
        var err = ""
        val ms = measureTimeMillis {
            runCatching {
                val res = runner.runTurn(
                    CodeTurnRequest(
                        conversationId = 9006L,
                        userMessage = "I want to build a 2d platforming game",
                        history = listOf(Turn(Role.USER, "I want to build a 2d platforming game")),
                        interactionMode = CodeInteractionMode.PLAN,
                        modelMode = NanoMode.FULL,
                        thinking = true,
                        reviewEdits = false,
                    ),
                )
                toolCalls = res.toolCallsCount
                hasPlanCard = res.actionCards.any { it.kind == ActionCardKind.CODE_PLAN }
                val plan = res.plan
                steps = plan?.steps?.size ?: 0
                val combined = buildString {
                    append(res.text).append('\n')
                    append(plan?.title.orEmpty()).append(' ').append(plan?.summary.orEmpty()).append('\n')
                    plan?.steps?.forEach { s ->
                        append(s.title).append(' ').append(s.details).append(' ').append(s.files.joinToString(",")).append('\n')
                    }
                }.lowercase()
                mentionsHtmlOrCanvas = combined.contains("html") || combined.contains("canvas")
                mentionsPygame = combined.contains("pygame")
                sample = res.text.replace('\n', ' ').take(100)
            }.onFailure { err = "${it.javaClass.simpleName}:${it.message}" }
        }
        log(
            "7.GamePlanAudit: ms=$ms toolCalls=$toolCalls hasPlanCard=$hasPlanCard steps=$steps " +
                "mentionsHtmlOrCanvas=$mentionsHtmlOrCanvas mentionsPygame=$mentionsPygame sample=$sample err=$err",
        )
    }

    private data class LoggedToolCall(
        val name: String,
        val argsSummary: String,
    )

    private data class LlmCallTrace(
        val index: Int,
        val phase: String,
        val mode: NanoMode,
        val thinking: Boolean,
        val maxOutputTokens: Int?,
        val systemPromptChars: Int,
        val historyTurns: Int,
        val historyChars: Int,
        val declarationsCount: Int,
        val declarationNames: List<String>,
        val toolRoundsInPrompt: Int,
        val toolRoundsChars: Int,
        val prevToolResponsesSummary: String = "",
        val durationMs: Long,
        val responseText: String = "",
        val responseThoughts: String = "",
        val toolCalls: List<LoggedToolCall> = emptyList(),
        val error: String? = null,
    )

    private class LoggingCodeLlm(
        private val delegate: CodeLlm,
        private val log: (String) -> Unit,
    ) : CodeLlm {
        var phase: String = "PLAN"
        val callRecords = mutableListOf<LlmCallTrace>()

        override suspend fun isModeReady(mode: NanoMode): Boolean = delegate.isModeReady(mode)

        override suspend fun generate(
            request: CodeLlmRequest,
            onChunk: suspend (text: String, thoughts: String) -> Unit,
        ): CodeLlmResponse {
            val callIndex = callRecords.size + 1
            val currentPhase = phase
            val historyChars = request.history.sumOf { it.text.length }
            val declNames = request.declarations.map { it.name }
            val toolRoundsChars = request.toolRounds.sumOf { round ->
                round.calls.sumOf { it.name.length + it.args.toString().length } +
                    round.responses.sumOf { it.name.length + it.response.toString().length }
            }
            val prevResponses = request.toolRounds.lastOrNull()?.responses?.joinToString(" | ") { r ->
                "${r.name}: ${PromptFormat.clamp(r.response.toString(), 600).first}"
            }.orEmpty()
            val startedAt = System.currentTimeMillis()
            try {
                val resp = delegate.generate(request, onChunk)
                val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                val loggedCalls = resp.toolCalls.map { tc ->
                    LoggedToolCall(
                        name = tc.name,
                        argsSummary = PromptFormat.clamp(tc.args.toString(), 1_500).first,
                    )
                }
                callRecords += LlmCallTrace(
                    index = callIndex,
                    phase = currentPhase,
                    mode = request.mode,
                    thinking = request.thinking,
                    maxOutputTokens = request.maxOutputTokens,
                    systemPromptChars = request.systemPrompt.length,
                    historyTurns = request.history.size,
                    historyChars = historyChars,
                    declarationsCount = request.declarations.size,
                    declarationNames = declNames,
                    toolRoundsInPrompt = request.toolRounds.size,
                    toolRoundsChars = toolRoundsChars,
                    prevToolResponsesSummary = prevResponses,
                    durationMs = durationMs,
                    responseText = resp.text,
                    responseThoughts = resp.thoughts,
                    toolCalls = loggedCalls,
                )
                val toolsLabel = resp.toolCalls.joinToString(",") { it.name }
                log(
                    "CALL #$callIndex [$currentPhase] mode=${request.mode.label} thinking=${request.thinking} " +
                        "sysChars=${request.systemPrompt.length} decls=${request.declarations.size} " +
                        "toolRounds=${request.toolRounds.size} ms=$durationMs textChars=${resp.text.length} " +
                        "thoughtChars=${resp.thoughts.length} tools=[$toolsLabel]",
                )
                return resp
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                val errText = "${t.javaClass.simpleName}: ${t.message}"
                callRecords += LlmCallTrace(
                    index = callIndex,
                    phase = currentPhase,
                    mode = request.mode,
                    thinking = request.thinking,
                    maxOutputTokens = request.maxOutputTokens,
                    systemPromptChars = request.systemPrompt.length,
                    historyTurns = request.history.size,
                    historyChars = historyChars,
                    declarationsCount = request.declarations.size,
                    declarationNames = declNames,
                    toolRoundsInPrompt = request.toolRounds.size,
                    toolRoundsChars = toolRoundsChars,
                    prevToolResponsesSummary = prevResponses,
                    durationMs = durationMs,
                    error = errText,
                )
                log(
                    "CALL #$callIndex [$currentPhase] mode=${request.mode.label} thinking=${request.thinking} " +
                        "sysChars=${request.systemPrompt.length} decls=${request.declarations.size} " +
                        "toolRounds=${request.toolRounds.size} ms=$durationMs ERROR=$errText",
                )
                throw t
            }
        }
    }

    private data class HtmlVerifyAudit(
        val relativePath: String,
        val hasExternalScriptSrc: Boolean,
        val hasExternalStylesheetLink: Boolean,
        val referencesNanoKit: Boolean,
        val validation: MiniAppValidationResult,
        val runtimeCheck: MiniAppRuntimeCheckResult?,
    )

    private data class WorkspaceFileAudit(
        val relativePath: String,
        val bytes: Long,
        val lineCount: Int,
    )

    private suspend fun runPlatformerPlanAndImplementAudit(log: (String) -> Unit) {
        val auditRoot = File(cacheDir, "e2e_platformer_audit")
        if (auditRoot.exists()) {
            auditRoot.deleteRecursively()
        }
        val wsDir = File(auditRoot, "workspace").apply { mkdirs() }
        val snapshotsDir = File(auditRoot, "snapshots").apply { mkdirs() }
        val reportFile = File(auditRoot, "audit_report.txt")

        var fullInfo: ModelInfo? = null
        var fastInfo: ModelInfo? = null
        val loggingLlm = LoggingCodeLlm(
            delegate = NanoCodeLlm(container.engine, container.settings.current().preferPreview),
            log = log,
        )
        var planOutcome: CodeTurnOutcome? = null
        var planMs = 0L
        var implOutcome: CodeTurnOutcome? = null
        var implMs = 0L
        var fatalError: String? = null

        try {
            val preferPreview = container.settings.current().preferPreview
            fullInfo = container.engine.info(NanoMode.FULL, preferPreview)
            fastInfo = container.engine.info(NanoMode.FAST, preferPreview)
            log(
                "MODEL FULL: ready=${fullInfo.isReady} channel=${fullInfo.channel} " +
                    "base=${fullInfo.baseModelName} tokenLimit=${fullInfo.tokenLimit} " +
                    "thinking=${fullInfo.thinkingAvailable} fc=${fullInfo.functionCallingAvailable} " +
                    "prefixCache=${fullInfo.prefixCachingAvailable}",
            )
            log(
                "MODEL FAST: ready=${fastInfo.isReady} channel=${fastInfo.channel} " +
                    "base=${fastInfo.baseModelName} tokenLimit=${fastInfo.tokenLimit} " +
                    "thinking=${fastInfo.thinkingAvailable} fc=${fastInfo.functionCallingAvailable} " +
                    "prefixCache=${fastInfo.prefixCachingAvailable}",
            )

            if (!fullInfo.isReady) {
                fatalError = "FULL model not ready (status=${fullInfo.status})"
                writeAuditReport(
                    reportFile = reportFile,
                    fullInfo = fullInfo,
                    fastInfo = fastInfo,
                    planOutcome = null,
                    planMs = 0L,
                    implOutcome = null,
                    implMs = 0L,
                    callRecords = loggingLlm.callRecords,
                    workspaceFiles = emptyList(),
                    htmlAudits = emptyList(),
                    fatalError = fatalError,
                )
                log("E2E_PLATFORMER_ERROR: $fatalError")
                return
            }

            val backend = ManagedWorkspaceBackend(201L, "Platformer E2E", wsDir)
            val snapshotStore = TurnSnapshotStore(snapshotsDir)
            val runner = CodeAgentRunner(
                llm = loggingLlm,
                backend = backend,
                subagentStore = container.subagents,
                sandbox = container.codeSandbox,
                miniAppVerifier = container.miniAppVerifier,
                embeddingClient = container.embeddingClient,
                embeddingIndex = container.embeddingIndex,
                turnSnapshotStore = snapshotStore,
                config = CodeRunnerConfig(),
            )

            // Turn 1: PLAN
            loggingLlm.phase = "PLAN"
            val planPrompt = "make a 2d platformer game with touch controls"
            planMs = measureTimeMillis {
                planOutcome = runner.runTurn(
                    CodeTurnRequest(
                        conversationId = 9101L,
                        userMessage = planPrompt,
                        history = listOf(Turn(Role.USER, planPrompt)),
                        interactionMode = CodeInteractionMode.PLAN,
                        modelMode = NanoMode.FULL,
                        thinking = true,
                        reviewEdits = false,
                    ),
                )
            }
            val planOut = planOutcome!!
            log(
                "PLAN_DONE: ms=$planMs tools=${planOut.toolCallsCount} subagents=${planOut.subagentCallsCount} " +
                    "hasPlan=${planOut.plan != null} steps=${planOut.plan?.steps?.size ?: 0}",
            )

            val createdPlan = planOut.plan
            if (createdPlan == null) {
                fatalError = "No plan produced"
                writeAuditReport(
                    reportFile = reportFile,
                    fullInfo = fullInfo,
                    fastInfo = fastInfo,
                    planOutcome = planOut,
                    planMs = planMs,
                    implOutcome = null,
                    implMs = 0L,
                    callRecords = loggingLlm.callRecords,
                    workspaceFiles = emptyList(),
                    htmlAudits = emptyList(),
                    fatalError = fatalError,
                )
                log("E2E_PLATFORMER_ERROR: No plan produced")
                return
            }

            // Turn 2: IMPLEMENT (mirrors CodeViewModel.approvePlan())
            loggingLlm.phase = "IMPLEMENT"
            val approvedPlan = createdPlan.copy(approved = true)
            val implPrompt = "Implement the approved plan: ${approvedPlan.title}"
            val implHistory = listOf(
                Turn(Role.USER, planPrompt),
                Turn(Role.MODEL, planOut.text),
                Turn(Role.USER, implPrompt),
            )
            implMs = measureTimeMillis {
                implOutcome = runner.runTurn(
                    CodeTurnRequest(
                        conversationId = 9101L,
                        userMessage = implPrompt,
                        history = implHistory,
                        interactionMode = CodeInteractionMode.CODE,
                        modelMode = NanoMode.FULL,
                        thinking = true,
                        reviewEdits = false,
                        approvedPlan = approvedPlan,
                        orchestrateApprovedPlan = true,
                    ),
                )
            }
            val implOut = implOutcome!!
            log(
                "IMPL_DONE: ms=$implMs tools=${implOut.toolCallsCount} subagents=${implOut.subagentCallsCount} " +
                    "textChars=${implOut.text.length} cards=${implOut.actionCards.size} " +
                    "filesChanged=${implOut.snapshot?.changes?.size ?: 0} qaScreenshot=${implOut.qaScreenshotPath}",
            )

            // Independent Post-Run Workspace & WebView Verification
            val filesOnDisk = wsDir.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.relativeTo(wsDir).invariantSeparatorsPath }
                .toList()
            val workspaceFilesAudit = filesOnDisk.map { file ->
                val relPath = file.relativeTo(wsDir).invariantSeparatorsPath
                val content = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
                val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
                WorkspaceFileAudit(relPath, file.length(), lines)
            }
            val htmlAudits = mutableListOf<HtmlVerifyAudit>()
            for (file in filesOnDisk) {
                val relPath = file.relativeTo(wsDir).invariantSeparatorsPath
                if (relPath.endsWith(".html", ignoreCase = true) || relPath.endsWith(".htm", ignoreCase = true)) {
                    val content = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
                    val hasExternalScriptSrc = SCRIPT_SRC_REGEX.containsMatchIn(content)
                    val hasExternalCssLink = STYLESHEET_HREF_REGEX.containsMatchIn(content)
                    val referencesNanoKit = content.contains("NanoKit")
                    val validation = MiniAppHtml.validate(content, fallbackTitle = relPath)
                    val runtimeCheck = if (validation.html.isNotBlank()) {
                        container.miniAppVerifier.verifyWithScreenshot(validation.html)
                    } else {
                        null
                    }
                    htmlAudits += HtmlVerifyAudit(
                        relativePath = relPath,
                        hasExternalScriptSrc = hasExternalScriptSrc,
                        hasExternalStylesheetLink = hasExternalCssLink,
                        referencesNanoKit = referencesNanoKit,
                        validation = validation,
                        runtimeCheck = runtimeCheck,
                    )
                    log(
                        "HTML_AUDIT [$relPath]: staticOk=${validation.ok} runtimeOk=${runtimeCheck?.ok} " +
                            "skipped=${runtimeCheck?.skipped} uniqueColors=${runtimeCheck?.canvasUniqueColors} " +
                            "canvasChanged=${runtimeCheck?.canvasChanged} domChanged=${runtimeCheck?.domChanged} " +
                            "overflowPx=${runtimeCheck?.horizontalOverflowPx} " +
                            "controlsTested=${runtimeCheck?.controlsTested} " +
                            "controlResponsive=${runtimeCheck?.controlResponsive} " +
                            "restartOk=${runtimeCheck?.restartOk} " +
                            "canvasOverflowPx=${runtimeCheck?.canvasOverflowPx} " +
                            "touchIssues=${runtimeCheck?.touchControlIssues} " +
                            "screenshotPath=${runtimeCheck?.screenshotPath} " +
                            "externalJs=$hasExternalScriptSrc " +
                            "externalCss=$hasExternalCssLink usesNanoKit=$referencesNanoKit",
                    )
                }
            }

            val screenshotSource = (
                htmlAudits.mapNotNull { it.runtimeCheck?.screenshotPath } +
                    listOfNotNull(implOut.qaScreenshotPath)
                )
                .map { File(it) }
                .firstOrNull { f ->
                    f.exists() && f.isFile && f.canRead() && f.name.endsWith(".jpg", ignoreCase = true)
                }
            if (screenshotSource != null) {
                val qaScreenshotDest = File(auditRoot, "qa_screenshot.jpg")
                runCatching {
                    screenshotSource.copyTo(qaScreenshotDest, overwrite = true)
                    log(
                        "QA_SCREENSHOT_COPIED: src=${screenshotSource.absolutePath} " +
                            "dst=${qaScreenshotDest.absolutePath} bytes=${qaScreenshotDest.length()}",
                    )
                }.onFailure { err ->
                    log("QA_SCREENSHOT_COPY_FAILED: src=${screenshotSource.absolutePath} err=${err.message}")
                }
            }

            writeAuditReport(
                reportFile = reportFile,
                fullInfo = fullInfo,
                fastInfo = fastInfo,
                planOutcome = planOut,
                planMs = planMs,
                implOutcome = implOut,
                implMs = implMs,
                callRecords = loggingLlm.callRecords,
                workspaceFiles = workspaceFilesAudit,
                htmlAudits = htmlAudits,
                fatalError = null,
            )
            log("E2E_PLATFORMER_DONE")
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val errMsg = "${t.javaClass.simpleName}: ${t.message}"
            fatalError = errMsg
            Log.e(TAG, "Platformer E2E audit failed", t)
            runCatching {
                val filesOnDisk = wsDir.walkTopDown()
                    .filter { it.isFile }
                    .sortedBy { it.relativeTo(wsDir).invariantSeparatorsPath }
                    .toList()
                val workspaceFilesAudit = filesOnDisk.map { file ->
                    val relPath = file.relativeTo(wsDir).invariantSeparatorsPath
                    val content = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
                    val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
                    WorkspaceFileAudit(relPath, file.length(), lines)
                }
                writeAuditReport(
                    reportFile = reportFile,
                    fullInfo = fullInfo,
                    fastInfo = fastInfo,
                    planOutcome = planOutcome,
                    planMs = planMs,
                    implOutcome = implOutcome,
                    implMs = implMs,
                    callRecords = loggingLlm.callRecords,
                    workspaceFiles = workspaceFilesAudit,
                    htmlAudits = emptyList(),
                    fatalError = fatalError,
                )
            }
            log("E2E_PLATFORMER_ERROR: $errMsg")
        }
    }

    private fun writeAuditReport(
        reportFile: File,
        fullInfo: ModelInfo?,
        fastInfo: ModelInfo?,
        planOutcome: CodeTurnOutcome?,
        planMs: Long,
        implOutcome: CodeTurnOutcome?,
        implMs: Long,
        callRecords: List<LlmCallTrace>,
        workspaceFiles: List<WorkspaceFileAudit>,
        htmlAudits: List<HtmlVerifyAudit>,
        fatalError: String?,
    ) {
        val text = buildString {
            append("=== NANOCHAT PLATFORMER E2E AUDIT REPORT ===\n")
            if (fatalError != null) {
                append("FATAL_ERROR: ").append(fatalError).append("\n\n")
            }

            append("## 1. ModelInfo\n")
            fun appendModelInfo(label: String, info: ModelInfo?) {
                if (info == null) {
                    append(label).append(": null\n")
                } else {
                    append(label).append(": isReady=").append(info.isReady)
                        .append(", channel=").append(info.channel)
                        .append(", status=").append(info.status)
                        .append(", baseModelName=").append(info.baseModelName)
                        .append(", tokenLimit=").append(info.tokenLimit)
                        .append(", thinkingAvailable=").append(info.thinkingAvailable)
                        .append(", functionCallingAvailable=").append(info.functionCallingAvailable)
                        .append(", prefixCachingAvailable=").append(info.prefixCachingAvailable)
                        .append(", systemPromptAvailable=").append(info.systemPromptAvailable)
                        .append('\n')
                }
            }
            appendModelInfo("FULL", fullInfo)
            appendModelInfo("FAST", fastInfo)
            append('\n')

            append("## 2. Turn 1 (PLAN)\n")
            if (planOutcome == null) {
                append("Not run / no outcome.\n\n")
            } else {
                append("DurationMs: ").append(planMs).append('\n')
                append("ToolCallsCount: ").append(planOutcome.toolCallsCount).append('\n')
                append("SubagentCallsCount: ").append(planOutcome.subagentCallsCount).append('\n')
                appendPlanBlock(planOutcome.plan)
                append("FinalText:\n").append(planOutcome.text).append("\n\n")
                append("Thoughts:\n").append(planOutcome.thoughts.ifBlank { "(none)" }).append("\n\n")
                append("ActionCards (${planOutcome.actionCards.size}):\n")
                for ((i, card) in planOutcome.actionCards.withIndex()) {
                    append("  [$i] kind=").append(card.kind).append(" title=\"").append(card.title)
                        .append("\" subtitle=\"").append(card.subtitle).append("\"\n")
                    val nonHtmlParams = card.params.filterKeys { it != "html" }
                    if (nonHtmlParams.isNotEmpty()) {
                        append("      params=").append(nonHtmlParams).append('\n')
                    }
                }
                append("SubagentTraces (${planOutcome.subagentTraces.size}):\n")
                appendSubagentTraces(planOutcome.subagentTraces)
                append('\n')
            }

            append("## 3. Turn 2 (IMPLEMENT)\n")
            if (implOutcome == null) {
                append("Not run / no outcome.\n\n")
            } else {
                append("DurationMs: ").append(implMs).append('\n')
                append("ToolCallsCount: ").append(implOutcome.toolCallsCount).append('\n')
                append("SubagentCallsCount: ").append(implOutcome.subagentCallsCount).append('\n')
                if (!implOutcome.qaScreenshotPath.isNullOrBlank()) {
                    append("QaScreenshotPath: ").append(implOutcome.qaScreenshotPath).append('\n')
                }
                appendPlanBlock(implOutcome.plan)
                append("FinalText:\n").append(implOutcome.text).append("\n\n")
                append("Thoughts:\n").append(implOutcome.thoughts.ifBlank { "(none)" }).append("\n\n")
                append("ActionCards (${implOutcome.actionCards.size}):\n")
                for ((i, card) in implOutcome.actionCards.withIndex()) {
                    append("  [$i] kind=").append(card.kind).append(" title=\"").append(card.title)
                        .append("\" subtitle=\"").append(card.subtitle).append("\"\n")
                    val nonHtmlParams = card.params.filterKeys { it != "html" }
                    if (nonHtmlParams.isNotEmpty()) {
                        append("      params=").append(nonHtmlParams).append('\n')
                    } else if ("html" in card.params) {
                        append("      params=[html length=").append(card.params["html"]?.length ?: 0).append("]\n")
                    }
                }
                append("Snapshot:\n")
                val snap = implOutcome.snapshot
                if (snap == null) {
                    append("  (none)\n")
                } else {
                    append("  summary=").append(snap.summary).append('\n')
                    for (chg in snap.changes) {
                        append("  - ").append(chg.path).append(" | op=").append(chg.operation)
                            .append(" | +").append(chg.addedLines).append("/-").append(chg.removedLines).append('\n')
                    }
                }
                append("SubagentTraces (${implOutcome.subagentTraces.size}):\n")
                appendSubagentTraces(implOutcome.subagentTraces)
                append('\n')
            }

            append("## 4. Chronological LLM Call Log (${callRecords.size} calls)\n")
            for (rec in callRecords) {
                append("--- CALL #").append(rec.index).append(" [").append(rec.phase).append("] ---\n")
                append("mode=").append(rec.mode.label)
                    .append(" thinking=").append(rec.thinking)
                    .append(" maxOutputTokens=").append(rec.maxOutputTokens)
                    .append(" durationMs=").append(rec.durationMs).append('\n')
                append("systemPromptChars=").append(rec.systemPromptChars)
                    .append(" historyTurns=").append(rec.historyTurns)
                    .append(" historyChars=").append(rec.historyChars)
                    .append(" declarationsCount=").append(rec.declarationsCount)
                    .append(" declarationNames=").append(rec.declarationNames).append('\n')
                append("toolRoundsInPrompt=").append(rec.toolRoundsInPrompt)
                    .append(" toolRoundsChars=").append(rec.toolRoundsChars).append('\n')
                if (rec.prevToolResponsesSummary.isNotBlank()) {
                    append("prevToolResponses=").append(rec.prevToolResponsesSummary).append('\n')
                }
                if (rec.error != null) {
                    append("ERROR: ").append(rec.error).append('\n')
                }
                append("toolCalls (${rec.toolCalls.size}):\n")
                for ((i, tc) in rec.toolCalls.withIndex()) {
                    append("  [$i] ").append(tc.name).append(" args=").append(tc.argsSummary).append('\n')
                }
                append("responseText (${rec.responseText.length} chars):\n")
                append(rec.responseText.ifBlank { "(empty)" }).append('\n')
                append("responseThoughts (${rec.responseThoughts.length} chars):\n")
                append(rec.responseThoughts.ifBlank { "(empty)" }).append("\n\n")
            }

            append("## 5. Workspace File Manifest (${workspaceFiles.size} files)\n")
            if (workspaceFiles.isEmpty()) {
                append("(no files in workspace)\n\n")
            } else {
                for (f in workspaceFiles) {
                    append("- ").append(f.relativePath).append(" (").append(f.bytes).append(" bytes, ")
                        .append(f.lineCount).append(" lines)\n")
                }
                append('\n')
            }

            append("## 6. Independent Post-Run HTML & WebView Verification (${htmlAudits.size} HTML files)\n")
            if (htmlAudits.isEmpty()) {
                append("(no HTML files found in workspace)\n")
            } else {
                for (audit in htmlAudits) {
                    append("### ").append(audit.relativePath).append('\n')
                    append("  hasExternalScriptSrc=").append(audit.hasExternalScriptSrc)
                        .append(" hasExternalStylesheetLink=").append(audit.hasExternalStylesheetLink)
                        .append(" referencesNanoKit=").append(audit.referencesNanoKit).append('\n')
                    append("  staticValidation: ok=").append(audit.validation.ok)
                        .append(" title=\"").append(audit.validation.title).append('"')
                        .append(" declaredIds=").append(audit.validation.declaredIds).append('\n')
                    if (audit.validation.errors.isNotEmpty()) {
                        append("  staticErrors: ").append(audit.validation.errors).append('\n')
                    }
                    if (audit.validation.warnings.isNotEmpty()) {
                        append("  staticWarnings: ").append(audit.validation.warnings).append('\n')
                    }
                    val rt = audit.runtimeCheck
                    if (rt == null) {
                        append("  runtimeCheck: null\n")
                    } else {
                        append("  runtimeCheck: ok=").append(rt.ok)
                            .append(" skipped=").append(rt.skipped)
                            .append(" interactiveCount=").append(rt.interactiveCount)
                            .append(" bodyTextLength=").append(rt.bodyTextLength)
                            .append(" canvasCount=").append(rt.canvasCount)
                            .append(" canvasUniqueColors=").append(rt.canvasUniqueColors)
                            .append(" canvasChanged=").append(rt.canvasChanged)
                            .append(" domChanged=").append(rt.domChanged)
                            .append(" horizontalOverflowPx=").append(rt.horizontalOverflowPx)
                            .append(" controlsTested=").append(rt.controlsTested)
                            .append(" controlResponsive=").append(rt.controlResponsive)
                            .append(" restartOk=").append(rt.restartOk)
                            .append(" canvasOverflowPx=").append(rt.canvasOverflowPx)
                            .append(" touchIssues=").append(rt.touchControlIssues)
                            .append(" screenshotPath=").append(rt.screenshotPath).append('\n')
                        if (rt.jsErrors.isNotEmpty()) {
                            append("  jsErrors: ").append(rt.jsErrors).append('\n')
                        }
                        if (rt.warnings.isNotEmpty()) {
                            append("  runtimeWarnings: ").append(rt.warnings).append('\n')
                        }
                    }
                    append('\n')
                }
            }
        }
        reportFile.parentFile?.mkdirs()
        reportFile.writeText(text, Charsets.UTF_8)
    }

    private fun StringBuilder.appendPlanBlock(plan: CodePlan?) {
        if (plan == null) {
            append("Plan: null\n")
            return
        }
        append("Plan id=").append(plan.id).append(" approved=").append(plan.approved)
            .append(" title=\"").append(plan.title).append("\"\n")
        append("Summary: ").append(plan.summary.ifBlank { "(none)" }).append('\n')
        if (plan.designSpec.isNotBlank()) {
            append("DesignSpec:\n").append(plan.designSpec.trim()).append('\n')
        }
        append("Steps (${plan.steps.size}):\n")
        for (step: CodePlanStep in plan.steps) {
            append("  - (").append(step.id).append(") [").append(step.status).append(']')
            if (step.assignee.isNotBlank()) {
                append(" assignee=[").append(step.assignee).append(']')
            }
            append(' ').append(step.title).append('\n')
            append("    files=").append(step.files).append('\n')
            if (step.details.isNotBlank()) {
                append("    details=").append(step.details).append('\n')
            }
            if (step.acceptanceCheck.isNotBlank()) {
                append("    acceptanceCheck=").append(step.acceptanceCheck).append('\n')
            }
            if (step.note.isNotBlank()) {
                append("    note=").append(step.note).append('\n')
            }
        }
    }

    private fun StringBuilder.appendSubagentTraces(traces: List<dev.nanochat.code.subagents.SubagentRunTrace>) {
        if (traces.isEmpty()) {
            append("  (none)\n")
            return
        }
        for (t in traces) {
            append("  === Subagent @").append(t.subagentHandle).append(" (").append(t.displayName).append(") ===\n")
            append("  runId=").append(t.runId)
                .append(" model=").append(t.modelUsed)
                .append(" tier=").append(t.permissionTier)
                .append(" status=").append(t.status)
                .append(" durationMs=").append(t.durationMs).append('\n')
            append("  task=").append(t.task).append('\n')
            append("  modifiedFiles=").append(t.modifiedFiles).append('\n')
            append("  toolCalls (${t.toolCalls.size}):\n")
            for ((idx, call) in t.toolCalls.withIndex()) {
                append("    [$idx] ").append(call.toolName)
                    .append(" ok=").append(call.ok)
                    .append(" ms=").append(call.durationMs)
                    .append(" args=").append(call.argsSummary)
                    .append(" result=").append(call.resultSummary).append('\n')
            }
            append("  report:\n").append(t.report.ifBlank { "(empty)" }).append('\n')
            append("  thoughts:\n").append(t.thoughts.ifBlank { "(empty)" }).append("\n")
        }
    }

    companion object {
        private const val TAG = "CodeModeProbe"
        private const val MODE_PLATFORMER_E2E = "platformer_e2e"
        private val SCRIPT_SRC_REGEX = Regex("<script\\b[^>]*\\bsrc\\s*=", RegexOption.IGNORE_CASE)
        private val STYLESHEET_HREF_REGEX = Regex("<link\\b(?=[^>]*\\brel\\s*=\\s*[\"']?stylesheet)[^>]*\\bhref\\s*=", RegexOption.IGNORE_CASE)
    }
}
