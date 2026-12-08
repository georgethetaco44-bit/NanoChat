package dev.nanochat.code.agent

import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.ToolCallRecord
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.code.subagents.SubagentDefinition
import dev.nanochat.code.subagents.SubagentModelChoice
import dev.nanochat.code.subagents.SubagentPermissionTier
import dev.nanochat.code.subagents.SubagentRunStatus
import dev.nanochat.code.subagents.SubagentStore
import dev.nanochat.code.workspace.InMemoryWorkspaceBackend
import dev.nanochat.code.workspace.TurnSnapshotStore
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CodePlanOrchestratorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeCodeLlm(
        private val fastReady: Boolean = true,
        private val responder: suspend (callIndex: Int, request: CodeLlmRequest) -> CodeLlmResponse,
    ) : CodeLlm {
        val requests = mutableListOf<CodeLlmRequest>()

        override suspend fun isModeReady(mode: NanoMode): Boolean =
            if (mode == NanoMode.FAST) fastReady else true

        override suspend fun generate(
            request: CodeLlmRequest,
            onChunk: suspend (text: String, thoughts: String) -> Unit,
        ): CodeLlmResponse {
            val idx = requests.size
            requests += request
            val resp = responder(idx, request)
            if (resp.text.isNotEmpty() || resp.thoughts.isNotEmpty()) {
                onChunk(resp.text, resp.thoughts)
            }
            return resp
        }
    }

    private fun newStore(): SubagentStore = SubagentStore(File(tempFolder.root, "subagents.json"))
    private fun newSnapshotStore(): TurnSnapshotStore = TurnSnapshotStore(File(tempFolder.root, "snapshots"))

    private fun newOrchestrator(
        llm: CodeLlm,
        backend: InMemoryWorkspaceBackend,
        store: SubagentStore = newStore(),
        sandbox: CodeSandbox? = null,
        miniAppVerifier: MiniAppRuntimeVerifier? = null,
        snapshotStore: TurnSnapshotStore? = newSnapshotStore(),
        config: CodeRunnerConfig = CodeRunnerConfig(),
    ): CodePlanOrchestrator {
        val subagentRunner = CodeSubagentRunner(
            llm = llm,
            backend = backend,
            sandbox = sandbox,
            miniAppVerifier = miniAppVerifier,
            config = config,
        )
        return CodePlanOrchestrator(
            llm = llm,
            backend = backend,
            subagentStore = store,
            subagentRunner = subagentRunner,
            sandbox = sandbox,
            miniAppVerifier = miniAppVerifier,
            turnSnapshotStore = snapshotStore,
            config = config,
        )
    }

    private fun validPlatformerHtml(title: String, hudSnippet: String): String = """
        ```html
        <!DOCTYPE html>
        <html>
        <head><title>$title</title></head>
        <body>
          <div id="hud">$hudSnippet</div>
          <canvas id="game" width="320" height="200"></canvas>
          <div id="controls"></div>
          <button id="restart">Restart</button>
          <script>
            const canvas = document.getElementById('game');
            const ctx = canvas.getContext('2d');
            const hud = document.getElementById('hud');
            function draw() {
              ctx.fillStyle = '#112233';
              ctx.fillRect(0, 0, 320, 200);
              ctx.fillStyle = '#ffcc00';
              ctx.fillRect(40, 140, 24, 24);
            }
            document.getElementById('restart').addEventListener('click', () => {
              hud.textContent = '$hudSnippet';
              draw();
            });
            draw();
          </script>
        </body>
        </html>
        ```
    """.trimIndent()

    @Test
    fun twoStepPlatformerPlanExecutesMiniAppReviewerScreenshotPolishAndFastSummary() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val snapshotStore = newSnapshotStore()

        val v1Html = validPlatformerHtml("Hop Runner", "Coins: 0")
        val v2Html = validPlatformerHtml("Hop Runner", "Score: 0 | Lives: 3")

        val verifier = object : MiniAppRuntimeVerifier {
            override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                MiniAppRuntimeCheckResult(ok = true, canvasCount = 1, canvasUniqueColors = 4)

            override suspend fun verifyWithScreenshot(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult {
                val shot = if ("Score: 0 | Lives: 3" in html) "/cache/shot_v2.jpg" else "/cache/shot_v1.jpg"
                return MiniAppRuntimeCheckResult(
                    ok = true,
                    canvasCount = 1,
                    canvasUniqueColors = 6,
                    controlsTested = 2,
                    controlResponsive = true,
                    restartOk = true,
                    screenshotPath = shot,
                )
            }
        }

        val llm = FakeCodeLlm(fastReady = true) { idx, req ->
            assertFalse(req.declarations.any { it.name == CodeTools.TOOL_UPDATE_PLAN_STEP })
            when (idx) {
                0 -> {
                    // Step 1: @miniapp initial build
                    assertTrue(req.history.last().text.contains("Platformer Design"))
                    CodeLlmResponse(text = v1Html)
                }
                1 -> {
                    // Step 2: @reviewer receives screenshotPath in Turn.images and critiques
                    assertTrue(req.declarations.any { it.name == "submitVerdict" })
                    assertEquals(listOf("/cache/shot_v1.jpg"), req.history.last().images)
                    CodeLlmResponse(
                        toolCalls = listOf(
                            ToolCallRecord(
                                id = "rev1",
                                name = "submitVerdict",
                                args = mapOf(
                                    "passed" to false,
                                    "summary" to "HUD lacks score and lives counter.",
                                    "feedback" to "Add Score and Lives counters to #hud.",
                                ),
                            ),
                        ),
                    )
                }
                2 -> {
                    // Targeted @miniapp polish pass (thinking=true, maxOutputTokens=null)
                    assertTrue(req.thinking)
                    assertNull(req.maxOutputTokens)
                    assertTrue(req.history.last().text.contains("Add Score and Lives counters"))
                    CodeLlmResponse(text = v2Html)
                }
                else -> {
                    // Fast summary offloaded to NanoMode.FAST with no tool declarations
                    assertEquals(NanoMode.FAST, req.mode)
                    assertFalse(req.thinking)
                    assertTrue(req.declarations.isEmpty())
                    assertTrue(req.toolRounds.isEmpty())
                    CodeLlmResponse(text = "Built and polished Hop Runner in app.html with Score & Lives HUD.")
                }
            }
        }

        val plan = CodePlan(
            id = "plan-platformer",
            title = "Build Hop Runner",
            summary = "Offline HTML5 canvas platformer with visual QA",
            designSpec = "Platformer Design: player jump physics, 3 platforms, Score & Lives HUD, Restart button.",
            steps = listOf(
                CodePlanStep(
                    id = "1",
                    title = "Build 2D platformer mini-app",
                    files = listOf("app.html"),
                    assignee = "miniapp",
                    acceptanceCheck = "Canvas renders player and platforms without JS errors.",
                ),
                CodePlanStep(
                    id = "2",
                    title = "QA review and polish",
                    files = listOf("app.html"),
                    assignee = "reviewer",
                    acceptanceCheck = "HUD shows Score and Lives and screenshot looks clean.",
                ),
            ),
            approved = true,
        )

        val orchestrator = newOrchestrator(
            llm = llm,
            backend = backend,
            miniAppVerifier = verifier,
            snapshotStore = snapshotStore,
        )

        val outcome = orchestrator.executeApprovedPlan(
            request = CodeTurnRequest(
                conversationId = 201L,
                userMessage = "Implement the approved platformer plan",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = plan,
                orchestrateApprovedPlan = true,
            ),
            approvedPlan = plan,
        )

        assertEquals(4, llm.requests.size)
        assertEquals("/cache/shot_v2.jpg", outcome.qaScreenshotPath)
        assertEquals(3, outcome.subagentTraces.size)
        assertEquals(listOf("miniapp", "reviewer", "miniapp"), outcome.subagentTraces.map { it.subagentHandle })

        val resultPlan = requireNotNull(outcome.plan)
        assertTrue(resultPlan.steps.all { it.status == CodePlanStep.STATUS_DONE })
        assertTrue(backend.readFile("app.html")?.contains("Score: 0 | Lives: 3") == true)

        assertEquals(1, outcome.actionCards.count { it.kind == ActionCardKind.CODE_PLAN })
        assertEquals(1, outcome.actionCards.count { it.kind == ActionCardKind.MINI_APP })
        assertEquals(3, outcome.actionCards.count { it.kind == ActionCardKind.SUBAGENT_RUN })
        assertEquals(1, outcome.actionCards.count { it.kind == ActionCardKind.FILE_CHANGES })
        assertEquals(1, outcome.actionCards.count { it.kind == ActionCardKind.RUN_SUMMARY })

        val summaryCard = outcome.actionCards.first { it.kind == ActionCardKind.RUN_SUMMARY }
        val summary = requireNotNull(RunSummaryJson.decodeFromCardParams(summaryCard.params))
        assertEquals(2, summary.completedSteps)
        assertEquals(2, summary.totalSteps)
        assertEquals(0, summary.failedSteps)
        assertEquals(1, summary.fileCount)
        assertEquals(3, summary.subagents.size)
        assertTrue(summary.hasMiniApp)

        val miniAppCard = outcome.actionCards.first { it.kind == ActionCardKind.MINI_APP }
        assertEquals("true", miniAppCard.params["verified"])
        assertTrue(miniAppCard.params["html"]?.contains("Score: 0 | Lives: 3") == true)
        assertEquals(1, snapshotStore.loadAll(201L).size)
    }

    @Test
    fun automaticFinalQaGateRunsReviewerWhenPlanHasOnlyMiniAppStep() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val html = validPlatformerHtml("Auto QA Game", "Ready")

        val verifier = object : MiniAppRuntimeVerifier {
            override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                MiniAppRuntimeCheckResult(ok = true, canvasCount = 1, canvasUniqueColors = 4)

            override suspend fun verifyWithScreenshot(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                MiniAppRuntimeCheckResult(
                    ok = true,
                    canvasCount = 1,
                    canvasUniqueColors = 5,
                    controlsTested = 1,
                    controlResponsive = true,
                    screenshotPath = "/cache/auto_qa.jpg",
                )
        }

        val llm = FakeCodeLlm(fastReady = true) { idx, req ->
            when (idx) {
                0 -> CodeLlmResponse(text = html)
                1 -> {
                    // Automatic QA gate invokes @reviewer without touching user's step list count
                    assertTrue(req.declarations.any { it.name == "submitVerdict" })
                    assertEquals(listOf("/cache/auto_qa.jpg"), req.history.last().images)
                    CodeLlmResponse(
                        toolCalls = listOf(
                            ToolCallRecord(
                                id = "v_auto",
                                name = "submitVerdict",
                                args = mapOf("passed" to true, "summary" to "Visual and runtime QA passed."),
                            ),
                        ),
                    )
                }
                else -> CodeLlmResponse(text = "Created Auto QA Game in app.html and passed visual QA.")
            }
        }

        val plan = CodePlan(
            id = "plan-single-miniapp",
            title = "Single MiniApp Plan",
            summary = "Build app.html",
            steps = listOf(
                CodePlanStep(
                    id = "1",
                    title = "Build mini-app",
                    files = listOf("app.html"),
                    assignee = "miniapp",
                ),
            ),
            approved = true,
        )

        val orchestrator = newOrchestrator(
            llm = llm,
            backend = backend,
            miniAppVerifier = verifier,
        )

        val outcome = orchestrator.executeApprovedPlan(
            request = CodeTurnRequest(
                conversationId = 202L,
                userMessage = "Build app",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = plan,
                orchestrateApprovedPlan = true,
            ),
            approvedPlan = plan,
        )

        assertEquals(listOf("miniapp", "reviewer"), outcome.subagentTraces.map { it.subagentHandle })
        assertEquals("/cache/auto_qa.jpg", outcome.qaScreenshotPath)
        assertEquals(1, outcome.plan?.steps?.size)
        assertEquals(CodePlanStep.STATUS_DONE, outcome.plan?.steps?.single()?.status)
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.MINI_APP })
    }

    @Test
    fun monotonicKeepBestPreservesVerifiedStep1HtmlWhenPolishReturnsBrokenOutput() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val workingV1 = validPlatformerHtml("Solid App", "Score: 10")
        val brokenJsHtml = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Broken App</title></head>
            <body>
              <canvas id="game" width="320" height="200"></canvas>
              <button id="restart">Restart</button>
              <script>
                brokenRuntimeCall();
              </script>
            </body></html>
            ```
        """.trimIndent()
        val truncatedInvalidHtml = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Truncated</title></head>
            <body><button id="go">Go</button><script>function x() {
            ```
        """.trimIndent()

        val verifier = object : MiniAppRuntimeVerifier {
            override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                verifyWithScreenshot(html, timeoutMs)

            override suspend fun verifyWithScreenshot(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                if ("brokenRuntimeCall" in html) {
                    MiniAppRuntimeCheckResult(
                        ok = false,
                        jsErrors = listOf("ReferenceError: brokenRuntimeCall is not defined"),
                    )
                } else {
                    MiniAppRuntimeCheckResult(
                        ok = true,
                        canvasCount = 1,
                        canvasUniqueColors = 5,
                        screenshotPath = "/cache/solid_v1.jpg",
                    )
                }
        }

        val llm = FakeCodeLlm(fastReady = true) { idx, _ ->
            when (idx) {
                0 -> CodeLlmResponse(text = workingV1)
                1 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord(
                            id = "rev_polish",
                            name = "submitVerdict",
                            args = mapOf(
                                "passed" to false,
                                "summary" to "Try polishing contrast",
                                "feedback" to "Improve HUD contrast.",
                            ),
                        ),
                    ),
                )
                2 -> CodeLlmResponse(text = brokenJsHtml)
                3 -> CodeLlmResponse(text = truncatedInvalidHtml)
                else -> CodeLlmResponse(text = "Kept verified build in app.html.")
            }
        }

        val plan = CodePlan(
            id = "plan-keep-best",
            title = "Keep Best Plan",
            summary = "Build and QA",
            steps = listOf(
                CodePlanStep(id = "1", title = "Build app", files = listOf("app.html"), assignee = "miniapp"),
                CodePlanStep(id = "2", title = "Review app", files = listOf("app.html"), assignee = "reviewer"),
            ),
            approved = true,
        )

        val orchestrator = newOrchestrator(
            llm = llm,
            backend = backend,
            miniAppVerifier = verifier,
        )

        val outcome = orchestrator.executeApprovedPlan(
            request = CodeTurnRequest(
                conversationId = 203L,
                userMessage = "Implement keep-best test",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = plan,
                orchestrateApprovedPlan = true,
            ),
            approvedPlan = plan,
        )

        val savedOnDisk = requireNotNull(backend.readFile("app.html"))
        assertTrue(savedOnDisk.contains("Score: 10"))
        assertFalse(savedOnDisk.contains("brokenRuntimeCall"))

        val miniAppCard = outcome.actionCards.first { it.kind == ActionCardKind.MINI_APP }
        assertEquals("true", miniAppCard.params["verified"])
        assertTrue(miniAppCard.params["html"]?.contains("Score: 10") == true)
    }

    @Test
    fun hardDeterministicGateRejectsReviewerPassWhenHtmlFailsValidation() = runTest {
        val brokenInitialHtml = "<!DOCTYPE html><html><head><title>Bad</title></head><body><button id=\"b\">Go</button><script>eval('1+1')</script></body></html>"
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("app.html" to brokenInitialHtml))

        val llm = FakeCodeLlm(fastReady = true) { idx, req ->
            when (idx) {
                0 -> {
                    // Reviewer LLM erroneously tries to approve broken HTML
                    assertTrue(req.declarations.any { it.name == "submitVerdict" })
                    assertTrue(req.history.last().text.contains("Status: FAILED"))
                    CodeLlmResponse(
                        toolCalls = listOf(
                            ToolCallRecord(
                                id = "bad_pass",
                                name = "submitVerdict",
                                args = mapOf("passed" to true, "summary" to "Looks fine to me!"),
                            ),
                        ),
                    )
                }
                1, 2 -> {
                    // Polish pass fails to fix eval()
                    CodeLlmResponse(text = "```html\n$brokenInitialHtml\n```")
                }
                else -> CodeLlmResponse(text = "Validation failed for app.html.")
            }
        }

        val plan = CodePlan(
            id = "plan-hard-gate",
            title = "Audit app.html",
            summary = "Review existing app.html",
            steps = listOf(
                CodePlanStep(
                    id = "1",
                    title = "Verify app.html",
                    files = listOf("app.html"),
                    assignee = "reviewer",
                    acceptanceCheck = "Passes static validation",
                ),
            ),
            approved = true,
        )

        val orchestrator = newOrchestrator(
            llm = llm,
            backend = backend,
        )

        val outcome = orchestrator.executeApprovedPlan(
            request = CodeTurnRequest(
                conversationId = 204L,
                userMessage = "Verify app.html",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = plan,
                orchestrateApprovedPlan = true,
            ),
            approvedPlan = plan,
        )

        val reviewStep = requireNotNull(outcome.plan).steps.single()
        assertEquals(CodePlanStep.STATUS_FAILED, reviewStep.status)
        assertTrue(outcome.actionCards.none { it.kind == ActionCardKind.MINI_APP })
    }

    @Test
    fun greenfieldPythonStepUsesDirectArtifactCoderAndRetriesOnTraceback() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val snapshotStore = newSnapshotStore()
        var sandboxCalls = 0
        val sandbox = object : CodeSandbox {
            override suspend fun execute(request: CodeExecutionRequest): CodeExecutionResult {
                sandboxCalls++
                val solverCode = request.files["solver.py"].orEmpty()
                return if ("return a - b" in solverCode) {
                    CodeExecutionResult(
                        ok = false,
                        stderr = "AssertionError: add(2, 3) returned -1, expected 5",
                        durationMs = 8L,
                    )
                } else {
                    assertTrue("return a + b" in solverCode)
                    CodeExecutionResult(
                        ok = true,
                        stdout = "ALL_TESTS_PASSED\n",
                        durationMs = 10L,
                    )
                }
            }
        }

        val llm = FakeCodeLlm(fastReady = true) { idx, req ->
            when (idx) {
                0 -> {
                    // DirectArtifactCoder attempt 1: 0 tools, thinking=false
                    assertTrue(req.declarations.isEmpty())
                    assertFalse(req.thinking)
                    CodeLlmResponse(
                        text = """
                            ```python path=solver.py
                            def add(a, b):
                                return a - b
                            ```
                            ```python path=test_solver.py
                            import solver

                            def test_add():
                                assert solver.add(2, 3) == 5
                            ```
                        """.trimIndent(),
                    )
                }
                1 -> {
                    // DirectArtifactCoder retry: 0 tools, thinking=true, maxOutputTokens=null, receives traceback
                    assertTrue(req.declarations.isEmpty())
                    assertTrue(req.thinking)
                    assertNull(req.maxOutputTokens)
                    assertTrue(req.history.last().text.contains("AssertionError"))
                    CodeLlmResponse(
                        text = """
                            ```python path=solver.py
                            def add(a, b):
                                return a + b
                            ```
                            ```python path=test_solver.py
                            import solver

                            def test_add():
                                assert solver.add(2, 3) == 5
                            ```
                        """.trimIndent(),
                    )
                }
                else -> {
                    assertEquals(NanoMode.FAST, req.mode)
                    assertTrue(req.declarations.isEmpty())
                    CodeLlmResponse(text = "Created solver.py and test_solver.py; all tests passed.")
                }
            }
        }

        val plan = CodePlan(
            id = "plan-py",
            title = "Build Solver",
            summary = "Write solver and tests",
            steps = listOf(
                CodePlanStep(
                    id = "1",
                    title = "Implement solver and unit test",
                    files = listOf("solver.py", "test_solver.py"),
                    assignee = "coder",
                    acceptanceCheck = "test_add() passes with assert solver.add(2, 3) == 5",
                ),
            ),
            approved = true,
        )

        val orchestrator = newOrchestrator(
            llm = llm,
            backend = backend,
            sandbox = sandbox,
            snapshotStore = snapshotStore,
        )

        val outcome = orchestrator.executeApprovedPlan(
            request = CodeTurnRequest(
                conversationId = 205L,
                userMessage = "Build solver.py and test_solver.py",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = plan,
                orchestrateApprovedPlan = true,
            ),
            approvedPlan = plan,
        )

        assertEquals(2, sandboxCalls)
        assertTrue(backend.readFile("solver.py")?.contains("return a + b") == true)
        assertTrue(backend.exists("test_solver.py"))
        assertEquals(CodePlanStep.STATUS_DONE, outcome.plan?.steps?.single()?.status)
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.CODE_RUN })
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.FILE_CHANGES })
    }

    @Test
    fun customUserSubagentAssignedInPlanIsInvokedAndCompletesStep() = runTest {
        val store = newStore()
        store.upsertCustom(
            SubagentDefinition(
                id = "custom_sec_audit",
                handle = "sec_audit",
                displayName = "Security Auditor",
                description = "Audits auth files for security vulnerabilities.",
                instructions = "Inspect files using readFile and report any security issues.",
                permissionTier = SubagentPermissionTier.READ_ONLY,
                modelChoice = SubagentModelChoice.FAST,
                maxToolRounds = 4,
                builtIn = false,
            ),
        )
        val backend = InMemoryWorkspaceBackend(
            initialFiles = mapOf("auth.py" to "def verify_token(tok):\n    return len(tok) > 10\n"),
        )

        val llm = FakeCodeLlm(fastReady = true) { idx, req ->
            when (idx) {
                0 -> {
                    assertEquals(NanoMode.FAST, req.mode)
                    assertTrue(req.declarations.any { it.name == CodeTools.TOOL_READ_FILE })
                    CodeLlmResponse(
                        toolCalls = listOf(ToolCallRecord("r1", "readFile", mapOf("path" to "auth.py"))),
                    )
                }
                1 -> CodeLlmResponse(text = "auth.py: No hardcoded credentials detected.")
                else -> CodeLlmResponse(text = "Security audit completed cleanly.")
            }
        }

        val plan = CodePlan(
            id = "plan-custom",
            title = "Security Audit",
            summary = "Run custom sec_audit subagent",
            steps = listOf(
                CodePlanStep(
                    id = "1",
                    title = "Audit auth.py",
                    files = listOf("auth.py"),
                    assignee = "sec_audit",
                    acceptanceCheck = "Verify no hardcoded secrets exist.",
                ),
            ),
            approved = true,
        )

        val orchestrator = newOrchestrator(
            llm = llm,
            backend = backend,
            store = store,
        )

        val outcome = orchestrator.executeApprovedPlan(
            request = CodeTurnRequest(
                conversationId = 206L,
                userMessage = "Run the security audit plan",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = plan,
                orchestrateApprovedPlan = true,
            ),
            approvedPlan = plan,
        )

        assertEquals(1, outcome.subagentTraces.size)
        assertEquals("sec_audit", outcome.subagentTraces.single().subagentHandle)
        assertEquals(SubagentRunStatus.COMPLETED, outcome.subagentTraces.single().status)
        assertEquals(CodePlanStep.STATUS_DONE, outcome.plan?.steps?.single()?.status)
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.SUBAGENT_RUN })
    }

    @Test
    fun consecutiveMiniAppStepsTargetSameHtmlCoalesceIntoSingleBuildAndReviewerQa() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val html = validPlatformerHtml("Merged Game", "Score: 0")

        val verifier = object : MiniAppRuntimeVerifier {
            override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                MiniAppRuntimeCheckResult(ok = true, canvasCount = 1, canvasUniqueColors = 4)

            override suspend fun verifyWithScreenshot(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                MiniAppRuntimeCheckResult(
                    ok = true,
                    canvasCount = 1,
                    canvasUniqueColors = 5,
                    controlsTested = 1,
                    controlResponsive = true,
                    screenshotPath = "/cache/merged.jpg",
                )
        }

        val llm = FakeCodeLlm(fastReady = true) { idx, req ->
            when (idx) {
                0 -> {
                    // ONE merged @miniapp build covering all three steps
                    val prompt = req.history.last().text
                    assertTrue(prompt.contains("Combined Build Steps"))
                    assertTrue(prompt.contains("Setup canvas"))
                    assertTrue(prompt.contains("Physics"))
                    assertTrue(prompt.contains("Controls"))
                    CodeLlmResponse(text = html)
                }
                1 -> {
                    assertTrue(req.declarations.any { it.name == "submitVerdict" })
                    CodeLlmResponse(
                        toolCalls = listOf(
                            ToolCallRecord(
                                id = "rev",
                                name = "submitVerdict",
                                args = mapOf("passed" to true, "summary" to "Looks good."),
                            ),
                        ),
                    )
                }
                else -> {
                    assertEquals(NanoMode.FAST, req.mode)
                    CodeLlmResponse(text = "Built Merged Game in app.html.")
                }
            }
        }

        val plan = CodePlan(
            id = "plan-coalesce",
            title = "Merged Game",
            summary = "",
            steps = listOf(
                CodePlanStep(id = "1", title = "Setup canvas", assignee = "miniapp"),
                CodePlanStep(id = "2", title = "Physics", assignee = "miniapp", files = listOf("app.html")),
                CodePlanStep(id = "3", title = "Controls", assignee = "miniapp"),
                CodePlanStep(id = "4", title = "QA review", assignee = "reviewer", files = listOf("app.html")),
            ),
            approved = true,
        )

        val outcome = newOrchestrator(llm = llm, backend = backend, miniAppVerifier = verifier).executeApprovedPlan(
            request = CodeTurnRequest(
                conversationId = 203L,
                userMessage = "Build the game",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = plan,
                orchestrateApprovedPlan = true,
            ),
            approvedPlan = plan,
        )

        assertEquals(3, llm.requests.size)
        assertEquals(listOf("miniapp", "reviewer"), outcome.subagentTraces.map { it.subagentHandle })
        assertTrue(requireNotNull(outcome.plan).steps.all { it.status == CodePlanStep.STATUS_DONE })
        assertTrue(backend.readFile("app.html")?.contains("Merged Game") == true)
    }

    @Test
    fun structuredReviewPromptKeepsFullUpdateFunctionWithoutTruncationOn7500CharHtml() {
        val bigScript = buildString {
            append("function setup() {\n")
            repeat(95) { append("  var filler$it = $it; // keep this line long enough to bulk up the document\n") }
            append("}\n")
            append("function update() { /* UNIQUE_MARKER_UPDATE */ pad.left; }\n")
            repeat(20) { append("  var tail$it = $it;\n") }
        }
        val html = "<!DOCTYPE html><html><head><title>T</title><style>body{margin:0}</style></head>" +
            "<body><canvas id=\"c\"></canvas><script>$bigScript</script></body></html>"
        assertTrue(html.length in 7_000..9_500)

        val runner = CodeSubagentRunner(
            llm = FakeCodeLlm { _, _ -> CodeLlmResponse(text = "") },
            backend = InMemoryWorkspaceBackend(),
        )
        val prompt = runner.buildStructuredReviewPrompt(
            goal = "Build a game",
            designSpec = "",
            stepTitle = "QA",
            acceptanceCheck = "",
            deterministicOk = true,
            deterministicSummary = "ok",
            targetFileContents = mapOf("app.html" to html),
            hasScreenshot = false,
        )
        assertTrue(prompt.contains("UNIQUE_MARKER_UPDATE"))
        assertFalse(prompt.contains("omitted"))
        assertTrue(prompt.contains("pad.left/pad.right/pad.jump"))
    }
}
