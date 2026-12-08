package dev.nanochat.code.agent

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.ai.NanoException
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.Role
import dev.nanochat.ai.ToolCallRecord
import dev.nanochat.ai.ToolResponseRecord
import dev.nanochat.ai.ToolRoundExchange
import dev.nanochat.ai.Turn
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.tools.toFunctionArgValues
import dev.nanochat.code.subagents.BUILT_IN_SUBAGENTS
import dev.nanochat.code.subagents.SubagentPermissionTier
import dev.nanochat.code.subagents.SubagentRunStatus
import dev.nanochat.code.subagents.SubagentRunTrace
import dev.nanochat.code.subagents.SubagentStore
import dev.nanochat.code.workspace.FileChangeSnapshot
import dev.nanochat.code.workspace.InMemoryWorkspaceBackend
import dev.nanochat.data.ActionCardsJson
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.ui.code.CodeViewModel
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

class CodeToolsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeSandbox(
        private val handler: (CodeExecutionRequest) -> CodeExecutionResult,
    ) : CodeSandbox {
        val requests = mutableListOf<CodeExecutionRequest>()
        override suspend fun execute(request: CodeExecutionRequest): CodeExecutionResult {
            requests += request
            return handler(request)
        }
    }

    private fun newStore(): SubagentStore = SubagentStore(File(tempFolder.root, "subagents.json"))

    @Test
    fun modeAndSubagentToolsetsEnforcePermissionsAndCamelCaseNames() {
        val backend = InMemoryWorkspaceBackend()
        val store = newStore()
        val tracker = TurnMutationTracker()
        val approval = TurnApprovalController(reviewEdits = false)
        val planHolder = MutablePlanHolder()
        val sandbox = FakeSandbox { CodeExecutionResult(ok = true) }

        val askTools = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.ASK,
            backend = backend,
            mutationTracker = tracker,
            approvalController = approval,
            subagentStore = store,
            planHolder = planHolder,
            sandbox = sandbox,
            onInvokeSubagent = { def, task ->
                SubagentInvocationOutcome(
                    SubagentRunTrace("1", def.handle, def.displayName, def.permissionTier, "Fast", task, SubagentRunStatus.COMPLETED, 1L, "ok"),
                )
            },
        )
        val askNames = askTools.declarations.map { it.name }.toSet()
        assertTrue(askNames.containsAll(setOf("listFiles", "findFiles", "grepFiles", "readFile", "invokeSubagent")))
        assertFalse("writeFile" in askNames)
        assertFalse("editFile" in askNames)
        assertFalse("deleteFile" in askNames)
        assertFalse("runPython" in askNames)
        assertFalse("submitPlan" in askNames)

        val planTools = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.PLAN,
            backend = backend,
            mutationTracker = tracker,
            approvalController = approval,
            subagentStore = store,
            planHolder = planHolder,
            sandbox = sandbox,
            onInvokeSubagent = { def, task ->
                SubagentInvocationOutcome(
                    SubagentRunTrace("1", def.handle, def.displayName, def.permissionTier, "Fast", task, SubagentRunStatus.COMPLETED, 1L, "ok"),
                )
            },
        )
        val planNames = planTools.declarations.map { it.name }.toSet()
        assertTrue("submitPlan" in planNames)
        assertTrue("defineSubagent" in planNames)
        assertTrue("invokeSubagent" in planNames)
        assertFalse("writeFile" in planNames)
        assertFalse("editFile" in planNames)
        assertFalse("deleteFile" in planNames)
        assertFalse("runPython" in planNames)

        val codeTools = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.CODE,
            backend = backend,
            mutationTracker = tracker,
            approvalController = approval,
            subagentStore = store,
            planHolder = planHolder,
            sandbox = sandbox,
            onInvokeSubagent = { def, task ->
                SubagentInvocationOutcome(
                    SubagentRunTrace("1", def.handle, def.displayName, def.permissionTier, "Fast", task, SubagentRunStatus.COMPLETED, 1L, "ok"),
                )
            },
        )
        val codeNames = codeTools.declarations.map { it.name }.toSet()
        assertTrue(
            codeNames.containsAll(
                setOf(
                    "listFiles", "findFiles", "grepFiles", "readFile",
                    "writeFile", "editFile", "deleteFile", "runPython", "verifyMiniApp",
                    "submitPlan", "updatePlanStep", "defineSubagent", "invokeSubagent",
                ),
            ),
        )
        // Verify every tool name is camelCase (no underscores) and snake_case still resolves via ToolRegistry
        assertTrue(codeNames.none { '_' in it })
        assertNotNull(codeTools.find("read_file"))
        assertNotNull(codeTools.find("edit_file"))
        assertNotNull(codeTools.find("run_python"))
        assertNotNull(codeTools.find("submit_plan"))

        // Subagents NEVER include invokeSubagent (maxSubagentDepth = 1)
        for (tier in SubagentPermissionTier.entries) {
            val subTools = CodeTools.buildToolsForSubagent(
                tier = tier,
                backend = backend,
                mutationTracker = tracker,
                approvalController = approval,
                sandbox = sandbox,
            )
            val subNames = subTools.declarations.map { it.name }.toSet()
            assertFalse("invokeSubagent" in subNames)
            assertFalse("defineSubagent" in subNames)
            if (tier == SubagentPermissionTier.READ_ONLY) {
                assertFalse("writeFile" in subNames)
                assertFalse("runPython" in subNames)
            } else if (tier == SubagentPermissionTier.READ_WRITE) {
                assertTrue("writeFile" in subNames)
                assertFalse("runPython" in subNames)
            } else {
                assertTrue("writeFile" in subNames)
                assertTrue("runPython" in subNames)
            }
        }
    }

    @Test
    fun editFileValidatesAmbiguityAndTracksSingleSnapshotAcrossMultipleEdits() = runTest {
        val backend = InMemoryWorkspaceBackend(
            initialFiles = mapOf("math.py" to "def add(a, b):\n    return a - b\n\n# foo\n# foo\n"),
        )
        val tracker = TurnMutationTracker()
        val registry = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.CODE,
            backend = backend,
            mutationTracker = tracker,
            approvalController = TurnApprovalController(reviewEdits = false),
            subagentStore = newStore(),
            planHolder = MutablePlanHolder(),
        )
        val editTool = registry.find("editFile")!!

        // Ambiguous without replaceAll
        val ambig = editTool.execute(
            toFunctionArgValues(mapOf("path" to "math.py", "oldText" to "# foo", "newText" to "# bar")),
        )
        assertEquals(false, ambig.result["ok"])
        assertTrue(ambig.result["error"].toString().contains("2 occurrences"))

        // Identical text rejected
        val same = editTool.execute(
            toFunctionArgValues(mapOf("path" to "math.py", "oldText" to "return a - b", "newText" to "return a - b")),
        )
        assertEquals(false, same.result["ok"])

        // First edit
        val edit1 = editTool.execute(
            toFunctionArgValues(mapOf("path" to "math.py", "oldText" to "return a - b", "newText" to "return a + b")),
        )
        assertEquals(true, edit1.result["ok"])

        // Second edit on same file with replaceAll = true
        val edit2 = editTool.execute(
            toFunctionArgValues(
                mapOf("path" to "math.py", "oldText" to "# foo", "newText" to "# ok", "replaceAll" to true),
            ),
        )
        assertEquals(true, edit2.result["ok"])
        assertEquals(2, edit2.result["replacements"])

        // TurnMutationTracker collapses multiple edits into ONE snapshot from original -> final
        val snapshots = tracker.buildSnapshots()
        assertEquals(1, snapshots.size)
        val snap = snapshots.single()
        assertEquals("math.py", snap.path)
        assertEquals(FileChangeSnapshot.OP_EDIT, snap.operation)
        assertTrue(snap.beforeContent!!.contains("return a - b"))
        assertTrue(snap.afterContent!!.contains("return a + b"))
        assertTrue(snap.afterContent!!.contains("# ok"))
        assertTrue(snap.diff.contains("-    return a - b"))
        assertTrue(snap.diff.contains("+    return a + b"))
    }

    @Test
    fun editApprovalGateRejectAndApproveAllTurnWorkAcrossTools() = runTest {
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("a.py" to "x = 1\n"))
        val tracker = TurnMutationTracker()
        val seenApprovals = mutableListOf<PendingEditApproval>()
        val decisions = ArrayDeque(
            listOf(
                EditApprovalDecision.REJECT,
                EditApprovalDecision.APPROVE_ALL_TURN,
            ),
        )
        val approval = TurnApprovalController(
            reviewEdits = true,
            approvalHandler = object : EditApprovalHandler {
                override suspend fun requestApproval(pending: PendingEditApproval): EditApprovalDecision {
                    seenApprovals += pending
                    return decisions.removeFirst()
                }
            },
        )
        val registry = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.CODE,
            backend = backend,
            mutationTracker = tracker,
            approvalController = approval,
            subagentStore = newStore(),
            planHolder = MutablePlanHolder(),
        )

        // First edit rejected -> file untouched
        val rejected = registry.find("editFile")!!.execute(
            toFunctionArgValues(mapOf("path" to "a.py", "oldText" to "x = 1", "newText" to "x = 2")),
        )
        assertEquals(false, rejected.result["ok"])
        assertEquals(true, rejected.result["rejected_by_user"])
        assertEquals("x = 1\n", backend.readFile("a.py"))
        assertTrue(tracker.buildSnapshots().isEmpty())

        // Second edit triggers APPROVE_ALL_TURN
        val approved1 = registry.find("writeFile")!!.execute(
            toFunctionArgValues(mapOf("path" to "b.py", "content" to "y = 2\n")),
        )
        assertEquals(true, approved1.result["ok"])
        assertEquals("y = 2\n", backend.readFile("b.py"))

        // Third edit auto-approved without prompting handler again
        val approved2 = registry.find("deleteFile")!!.execute(
            toFunctionArgValues(mapOf("path" to "a.py")),
        )
        assertEquals(true, approved2.result["ok"])
        assertNull(backend.readFile("a.py"))
        assertEquals(2, seenApprovals.size)
    }

    @Test
    fun runPythonSyncsValidFilesRejectsTraversalAndEmitsSvgCard() = runTest {
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("data.txt" to "1,2,3"))
        val tracker = TurnMutationTracker()
        val sandbox = FakeSandbox { req ->
            assertEquals("1,2,3", req.files["data.txt"])
            CodeExecutionResult(
                ok = true,
                stdout = "sum=6\n",
                durationMs = 15L,
                writtenFiles = mapOf(
                    "chart.svg" to "<svg width=\"100\" height=\"50\"><title>Sales</title><script>alert(1)</script><rect width=\"50\" height=\"20\"/></svg>",
                    "../escape.txt" to "nope",
                    "out.txt" to "done",
                ),
            )
        }
        val registry = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.CODE,
            backend = backend,
            mutationTracker = tracker,
            approvalController = TurnApprovalController(reviewEdits = false),
            subagentStore = newStore(),
            planHolder = MutablePlanHolder(),
            sandbox = sandbox,
        )

        val output = registry.find("runPython")!!.execute(
            toFunctionArgValues(mapOf("code" to "print('sum=6')")),
        )
        assertEquals(true, output.result["ok"])
        assertEquals("done", backend.readFile("out.txt"))
        assertNull(backend.readFile("../escape.txt"))
        assertTrue(output.actionCards.any { it.kind == ActionCardKind.CODE_RUN })
        val svgCard = output.actionCards.firstOrNull { it.kind == ActionCardKind.SVG_CHART }
        assertNotNull(svgCard)
        assertEquals("Sales", svgCard!!.title)
        assertFalse(svgCard.params["svg"].orEmpty().contains("<script"))
        assertEquals(listOf("../escape.txt"), output.result["invalid_paths"])
    }

    @Test
    fun writeFileAutoVerifiesHtmlMiniAppAndEmitsMiniAppCard() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val verifier = object : MiniAppRuntimeVerifier {
            override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 1,
                    domChanged = true,
                )
        }
        val registry = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.CODE,
            backend = backend,
            mutationTracker = TurnMutationTracker(),
            approvalController = TurnApprovalController(reviewEdits = false),
            subagentStore = newStore(),
            planHolder = MutablePlanHolder(),
            miniAppVerifier = verifier,
        )

        val html = """
            <!DOCTYPE html>
            <html><head><title>Counter</title></head>
            <body>
              <div id="val">0</div>
              <button id="inc">+1</button>
              <script>
                let n = 0;
                document.getElementById('inc').addEventListener('click', () => {
                  n++;
                  document.getElementById('val').textContent = String(n);
                });
              </script>
            </body></html>
        """.trimIndent()

        val out = registry.find("writeFile")!!.execute(
            toFunctionArgValues(mapOf("path" to "app.html", "content" to html)),
        )
        assertEquals(true, out.result["ok"])
        assertEquals(true, out.result["mini_app_static_ok"])
        assertEquals(true, out.result["mini_app_runtime_ok"])
        val card = out.actionCards.firstOrNull { it.kind == ActionCardKind.MINI_APP }
        assertNotNull(card)
        assertEquals("Counter", card!!.title)
        assertEquals("true", card.params["verified"])
    }

    @Test
    fun askModeInvokeSubagentRefusesWriteSubagent() = runTest {
        val store = newStore()
        var invokedHandle: String? = null
        val registry = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.ASK,
            backend = InMemoryWorkspaceBackend(),
            mutationTracker = TurnMutationTracker(),
            approvalController = TurnApprovalController(reviewEdits = false),
            subagentStore = store,
            planHolder = MutablePlanHolder(),
            onInvokeSubagent = { def, task ->
                invokedHandle = def.handle
                SubagentInvocationOutcome(
                    SubagentRunTrace("r1", def.handle, def.displayName, def.permissionTier, "Fast", task, SubagentRunStatus.COMPLETED, 5L, "found files"),
                )
            },
        )
        val invoke = registry.find("invokeSubagent")!!

        val denied = invoke.execute(toFunctionArgValues(mapOf("handle" to "coder", "task" to "edit main.py")))
        assertEquals(false, denied.result["ok"])
        assertNull(invokedHandle)
        assertTrue(denied.result["error"].toString().contains("Ask mode"))

        val allowed = invoke.execute(toFunctionArgValues(mapOf("handle" to "explore", "task" to "find main.py")))
        assertEquals(true, allowed.result["ok"])
        assertEquals("explore", invokedHandle)
    }

    @Test
    fun invokeSubagentSchemaExcludesWriteSubagentsInAskAndPlanModes() {
        val backend = InMemoryWorkspaceBackend()
        val store = newStore()
        val noopInvoke: suspend (dev.nanochat.code.subagents.SubagentDefinition, String) -> SubagentInvocationOutcome = { def, task ->
            SubagentInvocationOutcome(
                SubagentRunTrace("1", def.handle, def.displayName, def.permissionTier, "Fast", task, SubagentRunStatus.COMPLETED, 1L, "ok"),
            )
        }

        for (roMode in listOf(CodeInteractionMode.ASK, CodeInteractionMode.PLAN)) {
            val reg = CodeTools.buildToolsForMode(
                mode = roMode,
                backend = backend,
                mutationTracker = TurnMutationTracker(),
                approvalController = TurnApprovalController(reviewEdits = false),
                subagentStore = store,
                planHolder = MutablePlanHolder(),
                onInvokeSubagent = noopInvoke,
            )
            val decl = reg.find("invokeSubagent")!!.declaration
            val handleDesc = decl.parameters?.properties?.get("handle")?.description.orEmpty()
            assertFalse(decl.description.contains("coder"))
            assertFalse(decl.description.contains("miniapp"))
            assertFalse(handleDesc.contains("coder"))
            assertFalse(handleDesc.contains("miniapp"))
            assertTrue(decl.description.contains("read-only", ignoreCase = true))
        }

        val codeReg = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.CODE,
            backend = backend,
            mutationTracker = TurnMutationTracker(),
            approvalController = TurnApprovalController(reviewEdits = false),
            subagentStore = store,
            planHolder = MutablePlanHolder(),
            onInvokeSubagent = noopInvoke,
        )
        val codeDecl = codeReg.find("invokeSubagent")!!.declaration
        val codeHandleDesc = codeDecl.parameters?.properties?.get("handle")?.description.orEmpty()
        assertTrue(codeDecl.description.contains("coder"))
        assertTrue(codeDecl.description.contains("miniapp"))
        assertTrue(codeHandleDesc.contains("miniapp"))
    }

    @Test
    fun mutablePlanHolderDistinguishesWasCreatedFromUpdateStep() = runTest {
        val initialPlan = CodePlan(
            id = "p1",
            title = "Existing plan",
            summary = "Already created earlier",
            steps = listOf(CodePlanStep(id = "1", title = "Step one")),
            approved = true,
        )
        val updatingHolder = MutablePlanHolder(initialPlan = initialPlan)
        assertFalse(updatingHolder.wasCreated)
        assertFalse(updatingHolder.wasUpdated)

        updatingHolder.updateStep("1", CodePlanStep.STATUS_DONE, "Finished")
        assertFalse(updatingHolder.wasCreated)
        assertTrue(updatingHolder.wasUpdated)

        val creatingHolder = MutablePlanHolder()
        assertFalse(creatingHolder.wasCreated)
        creatingHolder.setPlan(initialPlan.copy(approved = false))
        assertTrue(creatingHolder.wasCreated)
        assertTrue(creatingHolder.wasUpdated)
    }

    @Test
    fun findLatestIncompleteApprovedPlanReturnsOnlyActiveIncompletePlan() {
        fun modelMsg(id: Long, plan: CodePlan): MessageWithAttachments = MessageWithAttachments(
            message = MessageEntity(
                id = id,
                conversationId = 1L,
                role = MessageEntity.ROLE_MODEL,
                text = "msg",
                actionCards = ActionCardsJson.encode(listOf(CodeTools.buildPlanCard(plan))),
            ),
            attachments = emptyList(),
        )

        val incompleteApproved = CodePlan(
            id = "p1",
            title = "Active Plan",
            summary = "",
            approved = true,
            steps = listOf(
                CodePlanStep(id = "1", title = "Done", status = CodePlanStep.STATUS_DONE),
                CodePlanStep(id = "2", title = "Remaining", status = CodePlanStep.STATUS_IN_PROGRESS),
            ),
        )
        val completedApproved = CodePlan(
            id = "p2",
            title = "Finished Plan",
            summary = "",
            approved = true,
            steps = listOf(
                CodePlanStep(id = "1", title = "Done", status = CodePlanStep.STATUS_DONE),
                CodePlanStep(id = "2", title = "Skipped", status = CodePlanStep.STATUS_SKIPPED),
            ),
        )
        val newerUnapproved = CodePlan(
            id = "p3",
            title = "Draft Plan",
            summary = "",
            approved = false,
            steps = listOf(CodePlanStep(id = "1", title = "New Step")),
        )

        val found = CodeViewModel.findLatestIncompleteApprovedPlan(listOf(modelMsg(1L, incompleteApproved)))
        assertEquals("p1", found?.id)

        val allDone = CodeViewModel.findLatestIncompleteApprovedPlan(
            listOf(modelMsg(1L, incompleteApproved), modelMsg(2L, completedApproved)),
        )
        assertNull(allDone)

        val unapprovedLatest = CodeViewModel.findLatestIncompleteApprovedPlan(
            listOf(modelMsg(1L, incompleteApproved), modelMsg(3L, newerUnapproved)),
        )
        assertNull(unapprovedLatest)
    }

    @Test
    fun verifyMiniAppReportsRuntimeFalseAndActionRequiredOnScriptMismatch() = runTest {
        var verifierCalled = false
        val verifier = object : MiniAppRuntimeVerifier {
            override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult {
                verifierCalled = true
                return MiniAppRuntimeCheckResult(ok = true, interactiveCount = 1, domChanged = true)
            }
        }
        val badHtml = """
            <!DOCTYPE html>
            <html><head><title>Broken</title></head>
            <body>
              <button id="go">Go</button>
              <script>
                console.log('unclosed script tag');
            </body></html>
        """.trimIndent()
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("app.html" to badHtml))
        val registry = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.CODE,
            backend = backend,
            mutationTracker = TurnMutationTracker(),
            approvalController = TurnApprovalController(reviewEdits = false),
            subagentStore = newStore(),
            planHolder = MutablePlanHolder(),
            miniAppVerifier = verifier,
        )

        val verifyOut = registry.find("verifyMiniApp")!!.execute(
            toFunctionArgValues(mapOf("path" to "app.html")),
        )
        assertFalse(verifierCalled)
        assertEquals(false, verifyOut.result["ok"])
        assertEquals(false, verifyOut.result["static_ok"])
        assertEquals(false, verifyOut.result["runtime_tested"])
        assertEquals(false, verifyOut.result["runtime_ok"])
        assertTrue(verifyOut.result["action_required"].toString().contains("Verification FAILED"))
        assertTrue(verifyOut.actionCards.isEmpty())

        // Also check writeFile mini-app auto-verify reports mini_app_runtime_ok=false and action_required
        val writeOut = registry.find("writeFile")!!.execute(
            toFunctionArgValues(mapOf("path" to "broken.html", "content" to badHtml)),
        )
        assertEquals(false, writeOut.result["mini_app_static_ok"])
        assertEquals(false, writeOut.result["mini_app_runtime_tested"])
        assertEquals(false, writeOut.result["mini_app_runtime_ok"])
        assertTrue(writeOut.result["action_required"].toString().contains("Verification FAILED"))
        assertTrue(writeOut.actionCards.none { it.kind == ActionCardKind.MINI_APP })
    }

    @Test
    fun verifyMiniAppRejectsCanvasOverflowRestartFailureAndTouchIssues() = runTest {
        val verifier = object : MiniAppRuntimeVerifier {
            override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 2,
                    controlsTested = 2,
                    controlResponsive = true,
                    canvasOverflowPx = 28,
                    restartOk = false,
                    touchControlIssues = listOf("Touch control buttons use non-<button> elements"),
                )
        }
        val validHtml = """
            <!DOCTYPE html>
            <html><head><title>Arcade</title></head>
            <body>
              <canvas id="c" width="500" height="300"></canvas>
              <button id="restart">Restart</button>
              <script>const c = document.getElementById('c');</script>
            </body></html>
        """.trimIndent()
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("app.html" to validHtml))
        val registry = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.CODE,
            backend = backend,
            mutationTracker = TurnMutationTracker(),
            approvalController = TurnApprovalController(reviewEdits = false),
            subagentStore = newStore(),
            planHolder = MutablePlanHolder(),
            miniAppVerifier = verifier,
        )

        val out = registry.find("verifyMiniApp")!!.execute(
            toFunctionArgValues(mapOf("path" to "app.html")),
        )
        assertEquals(false, out.result["ok"])
        assertEquals(true, out.result["static_ok"])
        assertEquals(true, out.result["runtime_tested"])
        assertEquals(false, out.result["runtime_ok"])
        assertEquals(28, out.result["canvas_overflow_px"])
        assertEquals(2, out.result["controls_tested"])
        assertEquals(true, out.result["control_responsive"])
        assertEquals(false, out.result["restart_ok"])
        assertEquals(listOf("Touch control buttons use non-<button> elements"), out.result["touch_control_issues"])
        assertTrue(out.result["action_required"].toString().contains("Verification FAILED"))
        val card = out.actionCards.single()
        assertEquals("false", card.params["verified"])
    }

    @Test
    fun submitPlanStoresDesignSpecNormalizedAssigneeAndAcceptanceCheck() = runTest {
        val planHolder = MutablePlanHolder()
        val registry = CodeTools.buildToolsForMode(
            mode = CodeInteractionMode.PLAN,
            backend = InMemoryWorkspaceBackend(),
            mutationTracker = TurnMutationTracker(),
            approvalController = TurnApprovalController(reviewEdits = false),
            subagentStore = newStore(),
            planHolder = planHolder,
        )

        val submitOut = registry.find("submitPlan")!!.execute(
            toFunctionArgValues(
                mapOf(
                    "title" to "Breakout Mini-App",
                    "summary" to "Build and verify Breakout game.",
                    "designSpec" to "Entities: paddle, ball, 5x6 bricks. HUD: score, lives, Restart.",
                    "steps" to listOf(
                        mapOf(
                            "id" to "1",
                            "title" to "Build Breakout HTML",
                            "details" to "Implement canvas loop and NanoKit controls",
                            "files" to listOf("app.html"),
                            "assignee" to "@MiniApp",
                            "acceptanceCheck" to "WebView verifies no JS errors and responsive controls.",
                        ),
                        mapOf(
                            "id" to "2",
                            "title" to "Review implementation",
                            "files" to listOf("app.html"),
                            "subagent" to "  @REVIEWER ",
                            "acceptance_check" to "Confirm restart resets bricks and score.",
                        ),
                    ),
                ),
            ),
        )

        assertEquals(true, submitOut.result["ok"])
        val plan = planHolder.currentPlan
        assertNotNull(plan)
        assertEquals("Entities: paddle, ball, 5x6 bricks. HUD: score, lives, Restart.", plan!!.designSpec)
        assertEquals(2, plan.steps.size)
        assertEquals("miniapp", plan.steps[0].assignee)
        assertEquals("WebView verifies no JS errors and responsive controls.", plan.steps[0].acceptanceCheck)
        assertEquals("reviewer", plan.steps[1].assignee)
        assertEquals("Confirm restart resets bricks and score.", plan.steps[1].acceptanceCheck)

        // Ensure Plan card round-trips designSpec, assignee, and acceptanceCheck via CodePlanJson
        val planCard = submitOut.actionCards.single { it.kind == ActionCardKind.CODE_PLAN }
        val decoded = CodePlanJson.decodeFromCardParams(planCard.params)
        assertEquals(plan.designSpec, decoded?.designSpec)
        assertEquals("miniapp", decoded?.steps?.get(0)?.assignee)
        assertEquals("reviewer", decoded?.steps?.get(1)?.assignee)
        assertEquals("Confirm restart resets bricks and score.", decoded?.steps?.get(1)?.acceptanceCheck)
    }

    @Test
    fun compactToolRoundsCompactsLargeCallArgsInOlderRoundsWhileKeepingRecentVerbatim() {
        val hugeContent = "x".repeat(4_000)
        val hugeOldText = "old_line\n".repeat(400)
        val hugeNewText = "new_line\n".repeat(400)
        val rounds = listOf(
            ToolRoundExchange(
                calls = listOf(
                    ToolCallRecord(
                        id = "c1",
                        name = "writeFile",
                        args = mapOf("path" to "app.html", "content" to hugeContent),
                    ),
                ),
                responses = listOf(
                    ToolResponseRecord(
                        id = "c1",
                        name = "writeFile",
                        response = mapOf("ok" to true, "path" to "app.html", "detail" to "z".repeat(1_500)),
                    ),
                ),
            ),
            ToolRoundExchange(
                calls = listOf(
                    ToolCallRecord(
                        id = "c2",
                        name = "editFile",
                        args = mapOf("path" to "solver.py", "oldText" to hugeOldText, "newText" to hugeNewText),
                    ),
                ),
                responses = listOf(
                    ToolResponseRecord(
                        id = "c2",
                        name = "editFile",
                        response = mapOf("ok" to true, "path" to "solver.py"),
                    ),
                ),
            ),
            ToolRoundExchange(
                calls = listOf(
                    ToolCallRecord(
                        id = "c3",
                        name = "writeFile",
                        args = mapOf("path" to "recent1.py", "content" to "a".repeat(900)),
                    ),
                ),
                responses = listOf(
                    ToolResponseRecord(id = "c3", name = "writeFile", response = mapOf("ok" to true)),
                ),
            ),
            ToolRoundExchange(
                calls = listOf(
                    ToolCallRecord(
                        id = "c4",
                        name = "editFile",
                        args = mapOf("path" to "recent2.py", "oldText" to "b".repeat(500), "newText" to "c".repeat(500)),
                    ),
                ),
                responses = listOf(
                    ToolResponseRecord(id = "c4", name = "editFile", response = mapOf("ok" to true)),
                ),
            ),
        )

        val compacted = CodeSubagentRunner.compactToolRounds(rounds, maxTotalChars = 3_000)
        assertEquals(4, compacted.size)

        // Older round 0 call args: short path preserved, giant content compacted
        val round0CallArgs = compacted[0].calls.single().args
        assertEquals("app.html", round0CallArgs["path"])
        val compactedContent = round0CallArgs["content"] as String
        assertTrue(compactedContent.contains("...[compacted: 4000 chars]"))
        assertTrue(compactedContent.length < 150)

        // Older round 1 call args: short path preserved, giant oldText/newText compacted
        val round1CallArgs = compacted[1].calls.single().args
        assertEquals("solver.py", round1CallArgs["path"])
        assertTrue((round1CallArgs["oldText"] as String).contains("...[compacted:"))
        assertTrue((round1CallArgs["newText"] as String).contains("...[compacted:"))

        // Latest 2 rounds remain verbatim
        assertEquals("a".repeat(900), compacted[2].calls.single().args["content"])
        assertEquals("b".repeat(500), compacted[3].calls.single().args["oldText"])
        assertEquals("c".repeat(500), compacted[3].calls.single().args["newText"])
    }

    @Test
    fun parseFencedArtifactFilesHandlesPathHeaderMarkersAndRejectsTraversal() {
        val raw = """
            Here are the files:
            ```python path=pkg/solver.py
            def solve(n):
                return n * 2
            ```

            # file: test_solver.py
            ```python
            from pkg import solver
            assert solver.solve(5) == 10
            ```

            ```python path=../escape.py
            print("bad")
            ```
        """.trimIndent()

        val parsed = CodeSubagentRunner.parseFencedArtifactFiles(raw)
        assertEquals(2, parsed.size)
        assertTrue(parsed.containsKey("pkg/solver.py"))
        assertTrue(parsed.containsKey("test_solver.py"))
        assertFalse(parsed.containsKey("../escape.py"))

        // Single unlabeled block falls back when expectedFiles has 1 valid target
        val singleFallback = CodeSubagentRunner.parseFencedArtifactFiles(
            rawText = "```python\ndef fib(n): return n\n```",
            fallbackFiles = listOf("fib.py"),
        )
        assertEquals(setOf("fib.py"), singleFallback.keys)
    }

    @Test
    fun generateWithThinkingFallbackStripsImagesOnTooLargeOrOtherError() = runTest {
        val seenRequests = mutableListOf<CodeLlmRequest>()
        val fakeLlm = object : CodeLlm {
            override suspend fun isModeReady(mode: NanoMode): Boolean = true
            override suspend fun generate(
                request: CodeLlmRequest,
                onChunk: suspend (text: String, thoughts: String) -> Unit,
            ): CodeLlmResponse {
                seenRequests += request
                if (seenRequests.size == 1) {
                    throw NanoException(NanoException.Kind.TOO_LARGE, "Image exceeds token window")
                }
                return CodeLlmResponse(text = "Reviewed without image.")
            }
        }

        val resp = CodeSubagentRunner.generateWithThinkingFallback(
            llm = fakeLlm,
            request = CodeLlmRequest(
                mode = NanoMode.FULL,
                thinking = true,
                systemPrompt = "Reviewer",
                history = listOf(Turn(Role.USER, "Review app.html", images = listOf("/tmp/shot.jpg"))),
                maxOutputTokens = 1024,
            ),
        )

        assertEquals("Reviewed without image.", resp.text)
        assertEquals(2, seenRequests.size)
        // First request must never cap maxOutputTokens when thinking == true
        assertNull(seenRequests[0].maxOutputTokens)
        assertEquals(listOf("/tmp/shot.jpg"), seenRequests[0].history.single().images)
        // Fallback strips images, adds omission note, and disables thinking
        assertFalse(seenRequests[1].thinking)
        assertTrue(seenRequests[1].history.single().images.isEmpty())
        assertTrue(seenRequests[1].history.single().text.contains("[Screenshot omitted due to model/token limit]"))
    }

    @Test
    fun directArtifactCoderAndStructuredReviewEnforceHardDeterministicGate() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val tracker = TurnMutationTracker()
        val approval = TurnApprovalController(reviewEdits = false)
        val coderDef = BUILT_IN_SUBAGENTS.first { it.handle == "coder" }
        val reviewerDef = BUILT_IN_SUBAGENTS.first { it.handle == "reviewer" }

        var llmCalls = 0
        val fakeLlm = object : CodeLlm {
            override suspend fun isModeReady(mode: NanoMode): Boolean = true
            override suspend fun generate(
                request: CodeLlmRequest,
                onChunk: suspend (text: String, thoughts: String) -> Unit,
            ): CodeLlmResponse {
                llmCalls++
                return when (llmCalls) {
                    1 -> CodeLlmResponse(
                        text = """
                            ```python path=math_ops.py
                            def square(x):
                                return x + x

                            if __name__ == "__main__":
                                assert square(4) == 16
                            ```
                        """.trimIndent(),
                    )
                    2 -> CodeLlmResponse(
                        text = """
                            ```python path=math_ops.py
                            def square(x):
                                return x * x

                            if __name__ == "__main__":
                                assert square(4) == 16
                                print("OK")
                            ```
                        """.trimIndent(),
                    )
                    else -> CodeLlmResponse(
                        // Model claims passed=true, but deterministicOk=false must override it
                        toolCalls = listOf(
                            ToolCallRecord(
                                "v1",
                                "submitVerdict",
                                mapOf("passed" to true, "summary" to "Looks fine."),
                            ),
                        ),
                    )
                }
            }
        }
        val sandbox = FakeSandbox { req ->
            if (req.code.contains("x + x")) {
                CodeExecutionResult(ok = false, error = "AssertionError at assert square(4) == 16")
            } else {
                CodeExecutionResult(ok = true, stdout = "OK\n", durationMs = 7L)
            }
        }
        val subagentRunner = CodeSubagentRunner(
            llm = fakeLlm,
            backend = backend,
            sandbox = sandbox,
        )

        val directOutcome = subagentRunner.runDirectArtifactCoder(
            definition = coderDef,
            task = "Implement square(x) in math_ops.py",
            expectedFiles = listOf("math_ops.py"),
            verificationHint = "square(4) == 16",
            parentMode = NanoMode.FULL,
            mutationTracker = tracker,
            approvalController = approval,
        )
        assertNotNull(directOutcome)
        assertEquals(SubagentRunStatus.COMPLETED, directOutcome!!.trace.status)
        assertEquals(2, sandbox.requests.size)
        assertTrue(backend.readFile("math_ops.py")!!.contains("return x * x"))
        assertTrue(directOutcome.actionCards.any { it.kind == ActionCardKind.CODE_RUN })
        assertTrue(directOutcome.actionCards.any { it.kind == ActionCardKind.SUBAGENT_RUN })

        val review = subagentRunner.runStructuredReview(
            definition = reviewerDef,
            goal = "Implement square",
            designSpec = "square(x) returns x*x",
            stepTitle = "Verify square",
            acceptanceCheck = "square(4) == 16",
            deterministicOk = false,
            deterministicSummary = "Sandbox assertion failed",
            targetFileContents = mapOf("math_ops.py" to backend.readFile("math_ops.py")!!),
            parentMode = NanoMode.FULL,
        )
        assertFalse(review.passed)
        assertTrue(review.feedback.contains("Sandbox assertion failed"))
        assertEquals(SubagentRunStatus.FAILED, review.trace.status)
        assertEquals(ActionCardKind.SUBAGENT_RUN, review.card.kind)
    }

    @Test
    fun runMiniAppTaskKeepsBestVerifiedCandidateWhenLaterPolishAttemptFails() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val tracker = TurnMutationTracker()
        val approval = TurnApprovalController(reviewEdits = false)

        val playableOverflowHtml = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Playable</title></head>
            <body>
              <canvas id="c" width="460" height="240"></canvas>
              <button id="btn">Go</button>
              <script>
                const g = NanoKit.canvas('c', 460, 240);
                g.rect(0, 0, 100, 100, '#112233');
              </script>
            </body></html>
            ```
        """.trimIndent()

        val brokenSecondAttemptHtml = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Broken</title></head>
            <body>
              <button id="btn">Go</button>
              <script>
                const x = (1 + 2;
              </script>
            </body></html>
            ```
        """.trimIndent()

        var llmCall = 0
        val fakeLlm = object : CodeLlm {
            override suspend fun isModeReady(mode: NanoMode): Boolean = true
            override suspend fun generate(
                request: CodeLlmRequest,
                onChunk: suspend (text: String, thoughts: String) -> Unit,
            ): CodeLlmResponse {
                llmCall++
                return if (llmCall == 1) {
                    CodeLlmResponse(text = playableOverflowHtml)
                } else {
                    CodeLlmResponse(text = brokenSecondAttemptHtml)
                }
            }
        }
        val fakeVerifier = object : MiniAppRuntimeVerifier {
            override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult =
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 2,
                    canvasCount = 1,
                    canvasUniqueColors = 3,
                    controlResponsive = true,
                    canvasOverflowPx = 24,
                    horizontalOverflowPx = 24,
                )
        }
        val runner = CodeSubagentRunner(
            llm = fakeLlm,
            backend = backend,
            miniAppVerifier = fakeVerifier,
        )

        val outcome = runner.runMiniAppTask(
            task = "Build a canvas game",
            preferredTargetPath = "game.html",
            parentMode = NanoMode.FULL,
            maxAttempts = 2,
            mutationTracker = tracker,
            approvalController = approval,
        )

        assertEquals(SubagentRunStatus.COMPLETED, outcome.trace.status)
        assertEquals("game.html", outcome.latestMiniAppPath)
        assertNotNull(outcome.latestMiniAppCheck)
        assertEquals(24, outcome.latestMiniAppCheck!!.canvasOverflowPx)
        // Kept the playable Attempt 1 instead of failing on broken Attempt 2
        assertTrue(backend.readFile("game.html")!!.contains("<title>Playable</title>"))
    }
}
