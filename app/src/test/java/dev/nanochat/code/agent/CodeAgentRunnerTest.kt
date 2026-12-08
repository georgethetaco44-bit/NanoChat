package dev.nanochat.code.agent

import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.ai.NanoException
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.ToolCallRecord
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.code.subagents.SubagentRunStatus
import dev.nanochat.code.subagents.SubagentRunTraceJson
import dev.nanochat.code.subagents.SubagentStore
import dev.nanochat.code.workspace.FileChangeSnapshot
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

class CodeAgentRunnerTest {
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

    @Test
    fun codeModeAnswersSimpleConversationWithZeroToolCalls() = runTest {
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("main.py" to "print('hi')"))
        val llm = FakeCodeLlm { _, req ->
            // Must never set maxOutputTokens when thinking == true
            assertNull(req.maxOutputTokens)
            CodeLlmResponse(text = "A pure function always returns the same output for the same input and has no side effects.")
        }
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            turnSnapshotStore = newSnapshotStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 1L,
                userMessage = "What is a pure function?",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = true,
                reviewEdits = false,
                maxOutputTokens = 1024, // Must be cleared because thinking == true
            ),
        )

        assertEquals(1, llm.requests.size)
        assertEquals(0, outcome.toolCallsCount)
        assertNull(outcome.snapshot)
        assertTrue(outcome.actionCards.isEmpty())
        assertTrue(outcome.text.contains("pure function"))
    }

    @Test
    fun askModeGuaranteesZeroWritesAndRefusesWriteSubagentMention() = runTest {
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("app.py" to "VALUE = 1\n"))
        val llm = FakeCodeLlm { idx, req ->
            assertFalse(req.declarations.any { it.name == "writeFile" || it.name == "editFile" || it.name == "runPython" })
            if (idx == 0) {
                CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord("c1", "writeFile", mapOf("path" to "app.py", "content" to "VALUE = 999\n")),
                    ),
                )
            } else {
                CodeLlmResponse(text = "Ask mode is read-only; I did not modify app.py.")
            }
        }
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            turnSnapshotStore = newSnapshotStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 2L,
                userMessage = "Change VALUE to 999",
                history = emptyList(),
                interactionMode = CodeInteractionMode.ASK,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
            ),
        )

        assertEquals("VALUE = 1\n", backend.readFile("app.py"))
        assertNull(outcome.snapshot)
        assertTrue(outcome.text.contains("read-only"))

        // Leading @coder mention in ASK mode must politely refuse without calling LLM or mutating
        val mentionOutcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 2L,
                userMessage = "@coder change VALUE to 999",
                history = emptyList(),
                interactionMode = CodeInteractionMode.ASK,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
            ),
        )
        assertEquals("VALUE = 1\n", backend.readFile("app.py"))
        assertEquals(0, mentionOutcome.subagentCallsCount)
        assertTrue(mentionOutcome.text.contains("Code"))
    }

    @Test
    fun planModeProducesCodePlanWithZeroWrites() = runTest {
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("calc.py" to "def add(a, b): return a - b\n"))
        val llm = FakeCodeLlm { idx, req ->
            assertFalse(req.declarations.any { it.name == "writeFile" || it.name == "editFile" || it.name == "runPython" })
            when (idx) {
                0 -> CodeLlmResponse(
                    toolCalls = listOf(ToolCallRecord("c1", "readFile", mapOf("path" to "calc.py"))),
                )
                1 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord(
                            "c2",
                            "submitPlan",
                            mapOf(
                                "title" to "Fix add function",
                                "summary" to "Correct operator and add unit test.",
                                "steps" to listOf(
                                    mapOf("id" to "1", "title" to "Fix addition operator", "files" to listOf("calc.py")),
                                    mapOf("id" to "2", "title" to "Verify with Python test", "files" to listOf("calc.py")),
                                ),
                            ),
                        ),
                    ),
                )
                else -> CodeLlmResponse(text = "Here is the implementation plan to fix calc.py.")
            }
        }
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            turnSnapshotStore = newSnapshotStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 3L,
                userMessage = "Plan how to fix calc.py",
                history = emptyList(),
                interactionMode = CodeInteractionMode.PLAN,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
            ),
        )

        assertEquals("def add(a, b): return a - b\n", backend.readFile("calc.py"))
        assertNull(outcome.snapshot)
        val plan = requireNotNull(outcome.plan)
        assertEquals("Fix add function", plan.title)
        assertEquals(2, plan.steps.size)
        val planCard = requireNotNull(outcome.actionCards.firstOrNull { it.kind == ActionCardKind.CODE_PLAN })
        val decoded = CodePlanJson.decodeFromCardParams(planCard.params)
        assertEquals(2, decoded?.steps?.size)
    }

    @Test
    fun codeModeMultiRoundEditPythonVerifyAndPersistsSnapshot() = runTest {
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("calc.py" to "def add(a, b):\n    return a - b\n"))
        val snapshotStore = newSnapshotStore()
        val sandbox = object : CodeSandbox {
            override suspend fun execute(request: CodeExecutionRequest): CodeExecutionResult {
                assertTrue(request.files["calc.py"]!!.contains("return a + b"))
                return CodeExecutionResult(ok = true, stdout = "ALL PASSED\n", durationMs = 12L)
            }
        }
        val approvedPlan = CodePlan(
            id = "p1",
            title = "Fix calc",
            summary = "Fix add and test",
            steps = listOf(CodePlanStep(id = "1", title = "Fix add", files = listOf("calc.py"))),
            approved = true,
        )

        val llm = FakeCodeLlm { idx, _ ->
            when (idx) {
                0 -> CodeLlmResponse(
                    toolCalls = listOf(ToolCallRecord("c1", "readFile", mapOf("path" to "calc.py"))),
                )
                1 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord(
                            "c2",
                            "editFile",
                            mapOf("path" to "calc.py", "oldText" to "return a - b", "newText" to "return a + b"),
                        ),
                    ),
                )
                2 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord("c3", "runPython", mapOf("code" to "import calc; assert calc.add(2, 3) == 5; print('ALL PASSED')")),
                        ToolCallRecord("c4", "updatePlanStep", mapOf("stepId" to "1", "status" to "done", "note" to "Verified")),
                    ),
                )
                else -> CodeLlmResponse(text = "Fixed `calc.py` and verified `add(2, 3) == 5`.")
            }
        }

        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            sandbox = sandbox,
            turnSnapshotStore = snapshotStore,
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 42L,
                userMessage = "Fix calc.py and test it",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = approvedPlan,
            ),
        )

        assertEquals("def add(a, b):\n    return a + b\n", backend.readFile("calc.py"))
        assertEquals(4, outcome.toolCallsCount)
        val snapshot = requireNotNull(outcome.snapshot)
        assertEquals(1, snapshot.changes.size)
        assertEquals(FileChangeSnapshot.OP_EDIT, snapshot.changes.single().operation)
        assertEquals(CodePlanStep.STATUS_DONE, outcome.plan?.steps?.single()?.status)

        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.FILE_CHANGES })
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.CODE_RUN })
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.CODE_PLAN })

        val persisted = snapshotStore.loadAll(42L)
        assertEquals(1, persisted.size)
        assertEquals(snapshot.id, persisted.single().id)
    }

    @Test
    fun reviewEditsRejectLeavesWorkspaceUnchangedAndApproveWrites() = runTest {
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("note.txt" to "hello\n"))
        val snapshotStore = newSnapshotStore()
        var decision = EditApprovalDecision.REJECT
        val seenPending = mutableListOf<PendingEditApproval>()

        val llm = FakeCodeLlm { idx, req ->
            if (req.toolRounds.isEmpty()) {
                CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord(
                            "c$idx",
                            "editFile",
                            mapOf("path" to "note.txt", "oldText" to "hello", "newText" to "world"),
                        ),
                    ),
                )
            } else {
                val rejected = req.toolRounds.last().responses.first().response["rejected_by_user"] == true
                CodeLlmResponse(text = if (rejected) "Edit was rejected." else "Edit applied.")
            }
        }

        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            turnSnapshotStore = snapshotStore,
            editApprovalHandler = object : EditApprovalHandler {
                override suspend fun requestApproval(pending: PendingEditApproval): EditApprovalDecision {
                    seenPending += pending
                    return decision
                }
            },
        )

        // Turn 1: REJECT
        val rejectedOutcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 7L,
                userMessage = "Change hello to world",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = true,
            ),
        )
        assertEquals("hello\n", backend.readFile("note.txt"))
        assertNull(rejectedOutcome.snapshot)
        assertTrue(rejectedOutcome.text.contains("rejected"))
        assertEquals(1, seenPending.size)
        assertTrue(seenPending.single().diff.contains("-hello"))

        // Turn 2: APPROVE
        decision = EditApprovalDecision.APPROVE
        val approvedOutcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 7L,
                userMessage = "Change hello to world",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = true,
            ),
        )
        assertEquals("world\n", backend.readFile("note.txt"))
        assertNotNull(approvedOutcome.snapshot)
        assertEquals(1, snapshotStore.loadAll(7L).size)
    }

    @Test
    fun defineAndInvokeCustomSubagentWorksEndToEnd() = runTest {
        val store = newStore()
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("schema.sql" to "CREATE TABLE users(id INT);"))
        val llm = FakeCodeLlm { idx, req ->
            when (idx) {
                0 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord(
                            "c1",
                            "defineSubagent",
                            mapOf(
                                "handle" to "sql_auditor",
                                "displayName" to "SQL Auditor",
                                "description" to "Reviews SQL schema files.",
                                "instructions" to "Inspect SQL files and report missing constraints.",
                                "permissionTier" to "READ_ONLY",
                                "modelChoice" to "FAST",
                            ),
                        ),
                    ),
                )
                1 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord(
                            "c2",
                            "invokeSubagent",
                            mapOf("handle" to "sql_auditor", "task" to "Audit schema.sql"),
                        ),
                    ),
                )
                // Inside @sql_auditor subagent call 0 (isolated history, FAST mode, NO invokeSubagent tool)
                2 -> {
                    assertEquals(NanoMode.FAST, req.mode)
                    assertFalse(req.declarations.any { it.name == "invokeSubagent" })
                    CodeLlmResponse(
                        toolCalls = listOf(ToolCallRecord("s1", "readFile", mapOf("path" to "schema.sql"))),
                    )
                }
                // Inside @sql_auditor subagent call 1
                3 -> CodeLlmResponse(text = "schema.sql: users.id should be PRIMARY KEY.")
                // Back in main agent
                else -> CodeLlmResponse(text = "Created @sql_auditor. Audit result: users.id should be PRIMARY KEY.")
            }
        }

        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = store,
            turnSnapshotStore = newSnapshotStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 9L,
                userMessage = "Create a sql_auditor subagent and audit schema.sql",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
            ),
        )

        assertNotNull(store.findByHandle("sql_auditor"))
        assertEquals(1, outcome.subagentCallsCount)
        assertEquals(1, outcome.subagentTraces.size)
        assertEquals("sql_auditor", outcome.subagentTraces.single().subagentHandle)
        assertEquals(SubagentRunStatus.COMPLETED, outcome.subagentTraces.single().status)
        assertEquals(1, outcome.subagentTraces.single().toolCalls.size)
        val subCard = outcome.actionCards.firstOrNull { it.kind == ActionCardKind.SUBAGENT_RUN }
        assertNotNull(subCard)
        val decodedTrace = SubagentRunTraceJson.decodeFromCardParams(subCard!!.params)
        assertEquals("sql_auditor", decodedTrace?.subagentHandle)
    }

    @Test
    fun leadingExploreMentionRunsExploreSubagentDirectly() = runTest {
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("src/Main.kt" to "fun main() = println(42)"))
        val llm = FakeCodeLlm(fastReady = true) { idx, req ->
            assertEquals(NanoMode.FAST, req.mode)
            if (idx == 0) {
                CodeLlmResponse(
                    toolCalls = listOf(ToolCallRecord("e1", "findFiles", mapOf("pattern" to "*.kt"))),
                )
            } else {
                CodeLlmResponse(text = "Found entrypoint in `src/Main.kt` line 1.")
            }
        }
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 10L,
                userMessage = "@explore find the Kotlin entrypoint",
                history = emptyList(),
                interactionMode = CodeInteractionMode.ASK,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
            ),
        )

        assertEquals(1, outcome.subagentCallsCount)
        assertEquals("explore", outcome.subagentTraces.single().subagentHandle)
        assertTrue(outcome.text.contains("src/Main.kt"))
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.SUBAGENT_RUN })
    }

    @Test
    fun miniAppSubagentVerifiesAndAutoRepairsRuntimeJsError() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val snapshotStore = newSnapshotStore()

        val brokenHtml = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Tip Calc</title></head>
            <body>
              <input id="bill" type="number" value="50">
              <div id="out">0</div>
              <script>
                document.getElementById('bill').addEventListener('input', () => {
                  missingFn();
                });
              </script>
            </body></html>
            ```
        """.trimIndent()

        val fixedHtml = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Tip Calc</title></head>
            <body>
              <input id="bill" type="number" value="50">
              <div id="out">10.00</div>
              <script>
                const bill = document.getElementById('bill');
                const out = document.getElementById('out');
                function update() {
                  const v = parseFloat(bill.value) || 0;
                  out.textContent = (v * 0.2).toFixed(2);
                }
                bill.addEventListener('input', update);
                update();
              </script>
            </body></html>
            ```
        """.trimIndent()

        var verifyCalls = 0
        val fakeVerifier = object : MiniAppRuntimeVerifier {
            override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult {
                verifyCalls++
                return if (html.contains("missingFn")) {
                    MiniAppRuntimeCheckResult(
                        ok = false,
                        jsErrors = listOf("ReferenceError: missingFn is not defined"),
                        interactiveCount = 1,
                    )
                } else {
                    MiniAppRuntimeCheckResult(
                        ok = true,
                        interactiveCount = 1,
                        domChanged = true,
                    )
                }
            }
        }

        val llm = FakeCodeLlm { idx, req ->
            if (idx == 0) {
                CodeLlmResponse(text = brokenHtml)
            } else {
                // Ensure repair prompt includes the runtime JS error feedback!
                assertTrue(req.history.last().text.contains("missingFn is not defined"))
                CodeLlmResponse(text = fixedHtml)
            }
        }

        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            miniAppVerifier = fakeVerifier,
            turnSnapshotStore = snapshotStore,
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 99L,
                userMessage = "@miniapp build a 20% tip calculator",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
            ),
        )

        assertEquals(2, llm.requests.size)
        assertEquals(2, verifyCalls)
        assertEquals(SubagentRunStatus.COMPLETED, outcome.subagentTraces.single().status)
        assertTrue(backend.readFile("app.html")!!.contains("bill.addEventListener('input', update)"))
        assertNotNull(outcome.snapshot)
        assertEquals("app.html", outcome.snapshot!!.changes.single().path)
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.MINI_APP })
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.SUBAGENT_RUN })
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.FILE_CHANGES })
    }

    @Test
    fun thinkingWithToolsRetriesWithoutThinkingOnOtherError() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val llm = FakeCodeLlm { idx, req ->
            if (idx == 0) {
                assertTrue(req.thinking)
                assertNull(req.maxOutputTokens)
                throw NanoException(NanoException.Kind.OTHER, "Synthetic AICore thinking+tools error")
            }
            assertFalse(req.thinking)
            CodeLlmResponse(text = "Recovered cleanly without thinking.")
        }
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 55L,
                userMessage = "Hello",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = true,
                reviewEdits = false,
            ),
        )

        assertEquals(2, llm.requests.size)
        assertEquals("Recovered cleanly without thinking.", outcome.text)
    }

    @Test
    fun planModeStopsImmediatelyAfterSubmitPlanAndHidesWriteSubagents() = runTest {
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("app.html" to "<!DOCTYPE html><html></html>"))
        val llm = FakeCodeLlm { idx, req ->
            // Write subagents must be filtered out of the PLAN system prompt
            assertFalse(req.systemPrompt.contains("`@coder`"))
            assertFalse(req.systemPrompt.contains("`@miniapp`"))
            assertTrue(req.systemPrompt.contains("`@explore`"))
            assertTrue(req.systemPrompt.contains("## Runtime Environment"))
            when (idx) {
                0 -> CodeLlmResponse(
                    toolCalls = listOf(ToolCallRecord("c1", "listFiles", emptyMap())),
                )
                1 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord(
                            "c2",
                            "submitPlan",
                            mapOf(
                                "title" to "Canvas Game Plan",
                                "summary" to "Build playable HTML5 Canvas game.",
                                "steps" to listOf(
                                    mapOf("id" to "1", "title" to "Create HTML5 Canvas loop", "files" to listOf("app.html")),
                                ),
                            ),
                        ),
                    ),
                )
                // Should NEVER be reached because Plan mode terminates immediately after submitPlan
                else -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord("c3", "invokeSubagent", mapOf("handle" to "coder", "task" to "implement")),
                    ),
                )
            }
        }
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            turnSnapshotStore = newSnapshotStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 101L,
                userMessage = "Plan a 2d platformer game",
                history = emptyList(),
                interactionMode = CodeInteractionMode.PLAN,
                modelMode = NanoMode.FULL,
                thinking = true,
                reviewEdits = false,
            ),
        )

        assertEquals(2, llm.requests.size)
        assertEquals(2, outcome.toolCallsCount)
        assertEquals(0, outcome.subagentCallsCount)
        assertNotNull(outcome.plan)
        assertTrue(outcome.text.contains("Approve & Implement"))
    }

    @Test
    fun codeModeWrapUpUsesPlainTextDigestAndNeverClaimsCreatedPlanOnFallback() = runTest {
        val approvedPlan = CodePlan(
            id = "p-wrap",
            title = "Platformer Plan",
            summary = "Build steps",
            approved = true,
            steps = listOf(
                CodePlanStep(id = "1", title = "Create game shell", files = listOf("game.py")),
                CodePlanStep(id = "2", title = "Add collision check", files = listOf("game.py")),
            ),
        )

        // Case A: Non-empty wrap-up response receives plain-text digest with declarations=empty & toolRounds=empty
        val backendA = InMemoryWorkspaceBackend(initialFiles = mapOf("game.py" to "x = 1\n"))
        val llmA = FakeCodeLlm { _, req ->
            if (req.declarations.isNotEmpty()) {
                if (req.toolRounds.isEmpty()) {
                    CodeLlmResponse(
                        toolCalls = listOf(
                            ToolCallRecord("w1", "writeFile", mapOf("path" to "game.py", "content" to "x = 2\n")),
                            ToolCallRecord("w2", "updatePlanStep", mapOf("stepId" to "1", "status" to "done")),
                        ),
                    )
                } else {
                    CodeLlmResponse(
                        toolCalls = listOf(
                            ToolCallRecord("w3", "readFile", mapOf("path" to "game.py")),
                        ),
                    )
                }
            } else {
                assertTrue(req.toolRounds.isEmpty())
                val wrapMsg = req.history.last().text
                assertTrue(wrapMsg.contains("game.py"))
                assertTrue(wrapMsg.contains("1/2 steps done"))
                assertTrue(wrapMsg.contains("writeFile"))
                CodeLlmResponse(text = "Updated `game.py`; step 2 still remains.")
            }
        }
        val runnerA = CodeAgentRunner(
            llm = llmA,
            backend = backendA,
            subagentStore = newStore(),
            config = CodeRunnerConfig(maxToolRounds = 2, maxPlanBookkeepingRounds = 2),
        )
        val outcomeA = runnerA.runTurn(
            CodeTurnRequest(
                conversationId = 102L,
                userMessage = "Implement the plan",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = approvedPlan,
            ),
        )
        assertEquals("Updated `game.py`; step 2 still remains.", outcomeA.text)

        // Case B: Wrap-up returns blank -> deterministic fallback summarizes files & progress, never "Created plan"
        val backendB = InMemoryWorkspaceBackend(initialFiles = mapOf("game.py" to "x = 1\n"))
        val llmB = FakeCodeLlm { _, req ->
            if (req.declarations.isNotEmpty()) {
                if (req.toolRounds.isEmpty()) {
                    CodeLlmResponse(
                        toolCalls = listOf(
                            ToolCallRecord("b1", "writeFile", mapOf("path" to "game.py", "content" to "x = 2\n")),
                            ToolCallRecord("b2", "updatePlanStep", mapOf("stepId" to "1", "status" to "done")),
                        ),
                    )
                } else {
                    CodeLlmResponse(
                        toolCalls = listOf(ToolCallRecord("b3", "readFile", mapOf("path" to "game.py"))),
                    )
                }
            } else {
                CodeLlmResponse(text = "")
            }
        }
        val runnerB = CodeAgentRunner(
            llm = llmB,
            backend = backendB,
            subagentStore = newStore(),
            config = CodeRunnerConfig(maxToolRounds = 2, maxPlanBookkeepingRounds = 2),
        )
        val outcomeB = runnerB.runTurn(
            CodeTurnRequest(
                conversationId = 103L,
                userMessage = "Implement the plan",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = approvedPlan,
            ),
        )
        assertFalse(outcomeB.text.contains("Created plan"))
        assertTrue(outcomeB.text.contains("game.py"))
        assertTrue(outcomeB.text.contains("1/2 steps done"))
        assertTrue(outcomeB.text.contains("Add collision check"))
        assertTrue(outcomeB.text.contains("tool-round limit"))
    }

    @Test
    fun codeModeUpdatePlanStepBookkeepingDoesNotStarveWorkBudget() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val sandbox = object : CodeSandbox {
            override suspend fun execute(request: CodeExecutionRequest): CodeExecutionResult =
                CodeExecutionResult(ok = true, stdout = "OK\n", durationMs = 5L)
        }
        val approvedPlan = CodePlan(
            id = "p-bookkeeping",
            title = "Two step build",
            summary = "",
            approved = true,
            steps = listOf(
                CodePlanStep(id = "1", title = "Write script"),
                CodePlanStep(id = "2", title = "Verify script"),
            ),
        )
        val llm = FakeCodeLlm { idx, _ ->
            when (idx) {
                0 -> CodeLlmResponse(
                    toolCalls = listOf(ToolCallRecord("t0", "updatePlanStep", mapOf("stepId" to "1", "status" to "in_progress"))),
                )
                1 -> CodeLlmResponse(
                    toolCalls = listOf(ToolCallRecord("t1", "writeFile", mapOf("path" to "app.py", "content" to "print('OK')\n"))),
                )
                2 -> CodeLlmResponse(
                    toolCalls = listOf(ToolCallRecord("t2", "updatePlanStep", mapOf("stepId" to "1", "status" to "done"))),
                )
                3 -> CodeLlmResponse(
                    toolCalls = listOf(ToolCallRecord("t3", "updatePlanStep", mapOf("stepId" to "2", "status" to "in_progress"))),
                )
                4 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord("t4", "runPython", mapOf("code" to "import app")),
                        ToolCallRecord("t5", "updatePlanStep", mapOf("stepId" to "2", "status" to "done")),
                    ),
                )
                else -> CodeLlmResponse(text = "Finished both steps and verified app.py.")
            }
        }
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            sandbox = sandbox,
            config = CodeRunnerConfig(maxToolRounds = 2, maxPlanBookkeepingRounds = 4),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 104L,
                userMessage = "Run the plan",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = approvedPlan,
            ),
        )

        assertEquals("Finished both steps and verified app.py.", outcome.text)
        assertEquals(6, outcome.toolCallsCount)
        assertTrue(outcome.plan!!.steps.all { it.status == CodePlanStep.STATUS_DONE })
    }

    @Test
    fun codeModePromptDocumentsHeadlessPythonAndMiniAppRuntime() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val llm = FakeCodeLlm { _, req ->
            assertTrue(req.systemPrompt.contains("## Runtime Environment"))
            assertTrue(req.systemPrompt.contains("HTML5/CSS/JS"))
            assertTrue(req.systemPrompt.contains(".html"))
            assertTrue(req.systemPrompt.contains("no pygame"))
            assertTrue(req.systemPrompt.contains("@miniapp"))
            CodeLlmResponse(text = "Ready to build an offline HTML5 mini-app.")
        }
        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 105L,
                userMessage = "What runtime do you use?",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
            ),
        )

        assertTrue(outcome.text.contains("mini-app"))
    }

    @Test
    fun staleMiniAppCardIsDroppedWhenLaterEditBreaksHtmlOnDisk() = runTest {
        val validHtml = "<!DOCTYPE html><html><head><title>Calc</title></head><body><button id=\"b\">1</button><script>document.getElementById('b').onclick = () => {};</script></body></html>"
        val backend = InMemoryWorkspaceBackend(initialFiles = mapOf("app.html" to validHtml))
        val llm = FakeCodeLlm { idx, _ ->
            when (idx) {
                0 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord(
                            "e1",
                            "editFile",
                            mapOf(
                                "path" to "app.html",
                                "oldText" to "<title>Calc</title>",
                                "newText" to "<title>Calc v2</title>",
                            ),
                        ),
                    ),
                )
                1 -> CodeLlmResponse(
                    toolCalls = listOf(
                        ToolCallRecord(
                            "e2",
                            "editFile",
                            mapOf(
                                "path" to "app.html",
                                "oldText" to "</script>",
                                "newText" to "",
                            ),
                        ),
                    ),
                )
                else -> CodeLlmResponse(text = "Edited app.html, but the second edit left an unclosed script tag.")
            }
        }

        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            turnSnapshotStore = newSnapshotStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 106L,
                userMessage = "Update app.html",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
            ),
        )

        assertTrue(outcome.actionCards.none { it.kind == ActionCardKind.MINI_APP })
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.FILE_CHANGES })
    }

    @Test
    fun codeModeWithOrchestrateApprovedPlanRoutesToCodePlanOrchestrator() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val llm = FakeCodeLlm(fastReady = true) { idx, req ->
            when (idx) {
                0 -> CodeLlmResponse(
                    text = "```html\n<!DOCTYPE html><html><head><title>App</title></head><body><button id=\"b\">Go</button><script>document.getElementById('b').onclick = () => {};</script></body></html>\n```",
                )
                1 -> {
                    assertTrue(req.declarations.any { it.name == "submitVerdict" })
                    CodeLlmResponse(
                        toolCalls = listOf(
                            ToolCallRecord(
                                "v1",
                                "submitVerdict",
                                args = mapOf("passed" to true, "summary" to "Verified."),
                            ),
                        ),
                    )
                }
                else -> {
                    assertEquals(NanoMode.FAST, req.mode)
                    CodeLlmResponse(text = "Orchestrated plan complete.")
                }
            }
        }

        val approvedPlan = CodePlan(
            id = "p-orch",
            title = "MiniApp Plan",
            summary = "Create app.html",
            steps = listOf(
                CodePlanStep(id = "1", title = "Create app.html", files = listOf("app.html"), assignee = "miniapp"),
            ),
            approved = true,
        )

        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
            turnSnapshotStore = newSnapshotStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 107L,
                userMessage = "Implement the approved plan",
                history = emptyList(),
                interactionMode = CodeInteractionMode.CODE,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
                approvedPlan = approvedPlan,
                orchestrateApprovedPlan = true,
            ),
        )

        assertEquals("Orchestrated plan complete.", outcome.text)
        assertEquals(listOf("miniapp", "reviewer"), outcome.subagentTraces.map { it.subagentHandle })
        assertEquals(CodePlanStep.STATUS_DONE, outcome.plan?.steps?.single()?.status)
        assertTrue(outcome.actionCards.any { it.kind == ActionCardKind.MINI_APP })
    }

    @Test
    fun planModePromptIncludesSpecFieldsAndMiniAppHintWithoutWriteSubagentMentions() = runTest {
        val backend = InMemoryWorkspaceBackend()
        val llm = FakeCodeLlm { _, req ->
            assertTrue(req.systemPrompt.contains("designSpec"))
            assertTrue(req.systemPrompt.contains("assignee"))
            assertTrue(req.systemPrompt.contains("acceptanceCheck"))
            assertTrue(req.systemPrompt.contains("NanoKit"))
            assertFalse(req.systemPrompt.contains("`@coder`"))
            assertFalse(req.systemPrompt.contains("`@miniapp`"))
            assertTrue(req.systemPrompt.contains("`@explore`"))
            CodeLlmResponse(
                toolCalls = listOf(
                    ToolCallRecord(
                        "p1",
                        "submitPlan",
                        mapOf(
                            "title" to "Platformer Plan",
                            "designSpec" to "Player jumps between 3 platforms with score HUD.",
                            "steps" to listOf(
                                mapOf(
                                    "id" to "1",
                                    "title" to "Build platformer app.html",
                                    "files" to listOf("app.html"),
                                    "assignee" to "miniapp",
                                    "acceptanceCheck" to "Canvas renders and jump works.",
                                ),
                            ),
                        ),
                    ),
                ),
            )
        }

        val runner = CodeAgentRunner(
            llm = llm,
            backend = backend,
            subagentStore = newStore(),
        )

        val outcome = runner.runTurn(
            CodeTurnRequest(
                conversationId = 108L,
                userMessage = "Plan a 2D platformer game",
                history = emptyList(),
                interactionMode = CodeInteractionMode.PLAN,
                modelMode = NanoMode.FULL,
                thinking = false,
                reviewEdits = false,
            ),
        )

        assertNotNull(outcome.plan)
        assertEquals("miniapp", outcome.plan?.steps?.single()?.assignee)
    }
}
