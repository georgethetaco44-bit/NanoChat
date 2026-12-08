package dev.nanochat.ai.agent

import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.NanoException
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.miniapp.MiniAppRuntimeCheckResult
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentOrchestratorTest {
    private class ScriptedLlm(
        private val handler: suspend (index: Int, req: AgentLlmRequest) -> AgentLlmResponse,
    ) : AgentLlm {
        val requests = mutableListOf<AgentLlmRequest>()

        override suspend fun generate(
            request: AgentLlmRequest,
            onChunk: suspend (text: String, thoughts: String) -> Unit,
        ): AgentLlmResponse {
            val idx = requests.size
            requests += request
            val resp = handler(idx, request)
            if (request.role == AgentRole.SYNTHESIZER && resp.text.isNotEmpty()) {
                onChunk(resp.text, resp.thoughts)
            }
            return resp
        }
    }

    private class FakeSandbox(
        private val execHandler: (CodeExecutionRequest) -> CodeExecutionResult,
    ) : CodeSandbox {
        val requests = mutableListOf<CodeExecutionRequest>()

        override suspend fun execute(request: CodeExecutionRequest): CodeExecutionResult {
            requests += request
            return execHandler(request)
        }
    }

    private class FakeMiniAppRuntimeVerifier(
        private val handler: suspend (index: Int, html: String) -> MiniAppRuntimeCheckResult,
    ) : MiniAppRuntimeVerifier {
        val verifiedHtml = mutableListOf<String>()

        override suspend fun verify(html: String, timeoutMs: Long): MiniAppRuntimeCheckResult {
            val idx = verifiedHtml.size
            verifiedHtml += html
            return handler(idx, html)
        }
    }

    @Test fun multiStepHappyPathSharesWorkspaceAndEmitsTraceCards() = runTest {
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf("title" to "Write helper", "instructions" to "Save helper.py", "check" to "sq(3)==9"),
                                    mapOf("title" to "Use helper", "instructions" to "Compute sq(5)", "check" to "Prints 25"),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    val user = req.history.last().text
                    if (user.contains("Step [1]")) {
                        AgentLlmResponse(
                            toolCalls = listOf(
                                AgentToolCall(
                                    AgentSchemas.TOOL_RUN_STEP_CODE,
                                    mapOf(
                                        "code" to "def sq(x): return x * x",
                                        "save_file" to "helper.py",
                                        "test_code" to "import helper\nassert helper.sq(3) == 9\nprint(helper.sq(3))",
                                    ),
                                ),
                            ),
                        )
                    } else {
                        AgentLlmResponse(
                            toolCalls = listOf(
                                AgentToolCall(
                                    AgentSchemas.TOOL_RUN_STEP_CODE,
                                    mapOf("code" to "import helper\nprint(helper.sq(5))"),
                                ),
                            ),
                        )
                    }
                }
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_VERDICT,
                            mapOf("passed" to true, "summary" to "Exact value verified."),
                        ),
                    ),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "The verified result is **25**.")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { req ->
            assertTrue("helper.py" in req.files)
            CodeExecutionResult(ok = true, stdout = "25\n", durationMs = 12L)
        }

        val outcome = AgentOrchestrator(llm, sandbox).run("Compute square of 5 via helper")
        assertTrue(outcome.completed)
        assertEquals("The verified result is **25**.", outcome.finalText)
        assertEquals(2, outcome.stepsPassed)
        assertEquals(2, outcome.totalLeafSteps)
        assertEquals(6, outcome.callsUsed)
        assertEquals(ActionCardKind.AGENT_TRACE, outcome.actionCards.first().kind)
        assertEquals(2, outcome.actionCards.count { it.kind == ActionCardKind.CODE_RUN })
        assertTrue(outcome.actionCards.first().params["files_json"]?.contains("helper.py") == true)
    }

    @Test fun deterministicFastFailSkipsVerifierAndRetriesExecutor() = runTest {
        var execAttempt = 0
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf("steps" to listOf(mapOf("title" to "Divide", "instructions" to "Compute", "check" to "ok"))),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    execAttempt++
                    if (execAttempt == 1) {
                        AgentLlmResponse(toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "1 / 0"))))
                    } else {
                        assertTrue(req.history.last().text.contains("ZeroDivisionError"))
                        AgentLlmResponse(toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "print(10)"))))
                    }
                }
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "10"))),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Result: 10")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { req ->
            if (req.code.contains("1 / 0")) {
                CodeExecutionResult(ok = false, error = "ZeroDivisionError: division by zero", durationMs = 5L)
            } else {
                CodeExecutionResult(ok = true, stdout = "10\n", durationMs = 4L)
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox).run("Safe divide")
        assertTrue(outcome.completed)
        assertEquals(1, outcome.stepsPassed)
        assertEquals(1, llm.requests.count { it.role == AgentRole.VERIFIER })
    }

    @Test fun verifierRejectsPassingRunTriggersRetryWithFeedback() = runTest {
        var verifierCalls = 0
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf("steps" to listOf(mapOf("title" to "Compute sum", "instructions" to "Sum 1..5", "check" to "15"))),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    val prompt = req.history.last().text
                    val code = if (prompt.contains("Verifier rejected")) "print(15)" else "print(14)"
                    AgentLlmResponse(toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to code))))
                }
                AgentRole.VERIFIER -> {
                    verifierCalls++
                    if (verifierCalls == 1) {
                        AgentLlmResponse(
                            toolCalls = listOf(
                                AgentToolCall(
                                    AgentSchemas.TOOL_SUBMIT_VERDICT,
                                    mapOf("passed" to false, "summary" to "Got 14", "feedback" to "Include 5 in range"),
                                ),
                            ),
                        )
                    } else {
                        AgentLlmResponse(
                            toolCalls = listOf(
                                AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "Got 15")),
                            ),
                        )
                    }
                }
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Sum is 15")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { CodeExecutionResult(ok = true, stdout = "15\n") }

        val outcome = AgentOrchestrator(llm, sandbox).run("Sum 1..5")
        assertTrue(outcome.completed)
        assertEquals(1, outcome.stepsPassed)
        assertEquals(2, verifierCalls)
    }

    @Test fun oversizedOutputInvokesSequentialScraperAndHonorsBudget() = runTest {
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf("steps" to listOf(mapOf("title" to "Loop", "instructions" to "Print lines", "check" to "62500"))),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "print(62500)"))),
                )
                AgentRole.SCRAPER -> AgentLlmResponse(text = "FINAL_ANSWER=62500")
                AgentRole.VERIFIER -> {
                    assertTrue(req.history.last().text.contains("FINAL_ANSWER=62500"))
                    AgentLlmResponse(
                        toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "62500"))),
                    )
                }
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Done: 62500")
                else -> AgentLlmResponse()
            }
        }
        val bigStdout = buildString {
            repeat(200) { append("row=$it ok\n") }
            append("FINAL_ANSWER=62500")
        }
        val sandbox = FakeSandbox { CodeExecutionResult(ok = true, stdout = bigStdout) }

        val outcome = AgentOrchestrator(llm, sandbox).run("Run big loop")
        assertTrue(outcome.completed)
        assertEquals(1, llm.requests.count { it.role == AgentRole.SCRAPER })
    }

    @Test fun boundedSubOrchestratorSplitsStuckStepOnceAtDepthZero() = runTest {
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf("steps" to listOf(mapOf("title" to "Hard step", "instructions" to "Solve all", "check" to "Verified"))),
                        ),
                    ),
                )
                AgentRole.SUB_ORCHESTRATOR -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf("title" to "Sub part A", "instructions" to "Part A", "check" to "A ok"),
                                    mapOf("title" to "Sub part B", "instructions" to "Part B", "check" to "B ok"),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    val prompt = req.history.last().text
                    val code = if (prompt.contains("Current Step [1]:")) "raise ValueError('stuck')" else "print('sub ok')"
                    AgentLlmResponse(toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to code))))
                }
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "sub passed"))),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Recovered via split.")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { req ->
            if (req.code.contains("ValueError")) {
                CodeExecutionResult(ok = false, error = "ValueError: stuck")
            } else {
                CodeExecutionResult(ok = true, stdout = "sub ok\n")
            }
        }

        val config = OrchestratorConfig(maxRetriesPerStep = 1, maxStepSplits = 1, maxInferenceCalls = 14)
        val outcome = AgentOrchestrator(llm, sandbox, config).run("Solve complex problem")
        assertTrue(outcome.completed)
        assertEquals(2, outcome.stepsPassed)
        assertEquals(2, outcome.totalLeafSteps)
        assertEquals(1, llm.requests.count { it.role == AgentRole.SUB_ORCHESTRATOR })
        assertTrue(outcome.actionCards.first().params["steps_json"]?.contains("\"state\":\"SPLIT\"") == true)
    }

    @Test fun hardCallCapReservesSynthesizerAndStopsBeforeOverflow() = runTest {
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf("title" to "Step 1", "instructions" to "One", "check" to "ok"),
                                    mapOf("title" to "Step 2", "instructions" to "Two", "check" to "ok"),
                                    mapOf("title" to "Step 3", "instructions" to "Three", "check" to "ok"),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "print(1)"))),
                )
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "1"))),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Final capped summary.")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { CodeExecutionResult(ok = true, stdout = "1\n") }

        val config = OrchestratorConfig(maxInferenceCalls = 5)
        val outcome = AgentOrchestrator(llm, sandbox, config).run("Three steps")
        assertTrue(outcome.completed)
        assertTrue(outcome.callsUsed <= 5)
        assertEquals("Final capped summary.", outcome.finalText)
        assertEquals(1, llm.requests.count { it.role == AgentRole.SYNTHESIZER })
    }

    @Test fun stateCompactorTriggersWhenVerifiedNotesExceedThreshold() = runTest {
        val longSummary = "V".repeat(180)
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf("title" to "Step 1", "instructions" to "One", "check" to "ok"),
                                    mapOf("title" to "Step 2", "instructions" to "Two", "check" to "ok"),
                                    mapOf("title" to "Step 3", "instructions" to "Three", "check" to "ok"),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "print(42)"))),
                )
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to longSummary))),
                )
                AgentRole.COMPACTOR -> AgentLlmResponse(text = "• Compacted verified state")
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "All steps done.")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { CodeExecutionResult(ok = true, stdout = "42\n") }

        val config = OrchestratorConfig(stateCompactThresholdChars = 250, maxInferenceCalls = 16)
        val outcome = AgentOrchestrator(llm, sandbox, config).run("Long workflow")
        assertTrue(outcome.completed)
        assertTrue(llm.requests.any { it.role == AgentRole.COMPACTOR })
    }

    @Test fun backgroundInterruptionSavesCheckpointAndResumeCompletesRemainingSteps() = runTest {
        var failOnStep2 = true
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf("title" to "Step 1", "instructions" to "First", "check" to "1"),
                                    mapOf("title" to "Step 2", "instructions" to "Second", "check" to "2"),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    val p = req.history.last().text
                    if (failOnStep2 && p.contains("Current Step [2]")) {
                        throw NanoException(NanoException.Kind.BACKGROUND, "Nano only runs while NanoChat is on screen.")
                    }
                    AgentLlmResponse(toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "print('ok')"))))
                }
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "ok"))),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Resumed and completed!")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { CodeExecutionResult(ok = true, stdout = "ok\n") }

        val orchestrator = AgentOrchestrator(llm, sandbox)
        val paused = orchestrator.run("Two-step job", conversationId = 99L)
        assertFalse(paused.completed)
        assertNotNull(paused.checkpoint)
        assertEquals(1, paused.checkpoint!!.nextStepIndex)

        failOnStep2 = false
        val resumed = orchestrator.run("Two-step job", conversationId = 99L, resumeFrom = paused.checkpoint)
        assertTrue(resumed.completed)
        assertNull(resumed.checkpoint)
        assertEquals(2, resumed.stepsPassed)
        assertEquals("Resumed and completed!", resumed.finalText)
    }

    @Test fun cancellationMidRunPersistsCheckpointCallbackAndRethrows() = runTest {
        var savedCp: AgentCheckpoint? = null
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf("steps" to listOf(mapOf("title" to "Step 1", "instructions" to "Work", "check" to "ok"))),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> throw CancellationException("User stopped")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { CodeExecutionResult(ok = true) }

        var caughtCancel = false
        try {
            AgentOrchestrator(llm, sandbox).run(
                userGoal = "Cancel me",
                conversationId = 7L,
                onSaveCheckpoint = { savedCp = it },
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
        assertNotNull(savedCp)
        assertEquals(7L, savedCp!!.conversationId)
        assertEquals(NanoMode.FULL, savedCp!!.mode)
    }

    @Test fun adaptiveThinkingAndToolComputeErrorFallbackToNonThinking() = runTest {
        val executorRequests = mutableListOf<AgentLlmRequest>()
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf("steps" to listOf(mapOf("title" to "Fix math", "instructions" to "Compute", "check" to "ok"))),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    executorRequests += req
                    when (executorRequests.size) {
                        1 -> {
                            assertFalse(req.thinking)
                            assertEquals(1536, req.maxOutputTokens)
                            AgentLlmResponse(toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "1 / 0"))))
                        }
                        2 -> {
                            assertTrue(req.thinking)
                            assertNull(req.maxOutputTokens)
                            throw NanoException(NanoException.Kind.OTHER, "COMPUTE_ERROR: truncated function call")
                        }
                        else -> {
                            assertFalse(req.thinking)
                            assertNull(req.maxOutputTokens)
                            AgentLlmResponse(toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "print(42)"))))
                        }
                    }
                }
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "42"))),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Verified: 42")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { req ->
            if (req.code.contains("1 / 0")) CodeExecutionResult(ok = false, error = "ZeroDivisionError")
            else CodeExecutionResult(ok = true, stdout = "42\n")
        }

        val outcome = AgentOrchestrator(llm, sandbox).run("Compute safely")
        assertTrue(outcome.completed)
        assertEquals(3, executorRequests.size)
        assertEquals("Verified: 42", outcome.finalText)
    }

    @Test fun miniAppPipelineFastFailsBadHtmlThenEmitsMiniAppCardFirst() = runTest {
        var htmlAttempt = 0
        var verifierCount = 0
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf(
                                        "title" to "Verify loan math",
                                        "instructions" to "Compute monthly payment in loan.py",
                                        "check" to "Assert payment",
                                        "needs_code" to true,
                                        "creates_app" to false,
                                    ),
                                    mapOf(
                                        "title" to "Build loan mini-app",
                                        "instructions" to "Create HTML calculator with sliders",
                                        "check" to "Sliders update output",
                                        "creates_app" to true,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    val user = req.history.last().text
                    if (user.contains("Step [1]")) {
                        AgentLlmResponse(
                            toolCalls = listOf(
                                AgentToolCall(
                                    AgentSchemas.TOOL_RUN_STEP_CODE,
                                    mapOf(
                                        "code" to "def payment(p, r, n): return p / n if r == 0 else p * r / (1 - (1 + r) ** -n)",
                                        "save_file" to "loan.py",
                                        "test_code" to "import loan\nassert round(loan.payment(1200, 0, 12), 2) == 100.0\nprint(100.0)",
                                    ),
                                ),
                            ),
                        )
                    } else {
                        htmlAttempt++
                        assertTrue(req.declarations.isEmpty())
                        assertNull(req.maxOutputTokens)
                        assertTrue(user.contains("Verified Reference Code"))
                        if (htmlAttempt == 1) {
                            assertFalse(req.thinking)
                            AgentLlmResponse(
                                text = """
                                    ```html
                                    <!DOCTYPE html><html><head><title>Loan</title></head><body>
                                      <input id="amt" type="range" min="1" max="10" value="5">
                                      <div id="out"></div>
                                      <script>
                                        document.getElementById('missing_id').textContent = 'bad';
                                      </script>
                                    </body></html>
                                    ```
                                """.trimIndent(),
                            )
                        } else {
                            assertTrue(req.thinking)
                            assertTrue(user.contains("missing_id"))
                            AgentLlmResponse(
                                text = """
                                    ```html
                                    <!DOCTYPE html><html><head><title>Loan Calculator</title></head><body>
                                      <input id="amt" type="range" min="1" max="10" value="5">
                                      <div id="out"></div>
                                      <script>
                                        const upd = () => {
                                          document.getElementById('out').textContent = document.getElementById('amt').value;
                                        };
                                        document.getElementById('amt').addEventListener('input', upd);
                                        upd();
                                      </script>
                                    </body></html>
                                    ```
                                """.trimIndent(),
                            )
                        }
                    }
                }
                AgentRole.VERIFIER -> {
                    verifierCount++
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_VERDICT,
                                mapOf("passed" to true, "summary" to "Verified"),
                            ),
                        ),
                    )
                }
                AgentRole.SYNTHESIZER -> {
                    val user = req.history.last().text
                    assertTrue(user.contains("interactive HTML mini-app"))
                    assertFalse(user.contains("<input id=\"amt\""))
                    AgentLlmResponse(text = "Your interactive Loan Calculator is ready below.")
                }
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox {
            CodeExecutionResult(ok = true, stdout = "100.0\n", durationMs = 5L)
        }

        val outcome = AgentOrchestrator(llm, sandbox).run("Build a loan calculator mini-app")
        assertTrue(outcome.completed)
        assertEquals(2, outcome.stepsPassed)
        assertEquals(2, verifierCount) // once for Python step, once for valid mini-app (bad attempt fast-failed!)
        assertEquals(ActionCardKind.MINI_APP, outcome.actionCards[0].kind)
        assertEquals("Loan Calculator", outcome.actionCards[0].title)
        assertEquals("true", outcome.actionCards[0].params["verified"])
        assertEquals(ActionCardKind.AGENT_TRACE, outcome.actionCards[1].kind)
        assertEquals(ActionCardKind.CODE_RUN, outcome.actionCards[2].kind)
    }

    @Test fun pythonStepWritingAppHtmlEmitsMiniAppCard() = runTest {
        val html = "<!DOCTYPE html><html><head><title>Tip Split</title></head><body><input id=\"bill\" type=\"range\"><div id=\"res\"></div><script>document.getElementById('bill').oninput=()=>{document.getElementById('res').textContent='1'}</script></body></html>"
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf("steps" to listOf(mapOf("title" to "Generate app", "instructions" to "Write app.html", "check" to "Saved"))),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "write_file('app.html', '...')"))),
                )
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "Saved app.html"))),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Built Tip Split.")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox {
            CodeExecutionResult(ok = true, writtenFiles = mapOf("app.html" to html), durationMs = 6L)
        }

        val outcome = AgentOrchestrator(llm, sandbox).run("Write tip splitter")
        assertTrue(outcome.completed)
        assertEquals(ActionCardKind.MINI_APP, outcome.actionCards.first().kind)
        assertEquals("Tip Split", outcome.actionCards.first().title)
    }

    @Test fun miniAppRuntimeVerifierFastFailsJsErrorsBeforeLlmVerifier() = runTest {
        var execAttempt = 0
        var verifierCount = 0
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf(
                                        "title" to "Build widget",
                                        "instructions" to "Create interactive HTML widget",
                                        "check" to "No JS runtime errors",
                                        "creates_app" to true,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    execAttempt++
                    val prompt = req.history.last().text
                    if (execAttempt == 1) {
                        assertFalse(req.thinking)
                        AgentLlmResponse(
                            text = """
                                ```html
                                <!DOCTYPE html><html><head><title>Widget</title></head><body>
                                  <button id="btn">Go</button>
                                  <div id="out"></div>
                                  <script>
                                    document.querySelector('.missing').textContent = 'bad';
                                  </script>
                                </body></html>
                                ```
                            """.trimIndent(),
                        )
                    } else {
                        assertTrue(req.thinking)
                        assertEquals(0, verifierCount)
                        assertTrue(prompt.contains("TypeError: Cannot set properties of null"))
                        AgentLlmResponse(
                            text = """
                                ```html
                                <!DOCTYPE html><html><head><title>Widget</title></head><body>
                                  <button id="btn">Go</button>
                                  <div id="out"></div>
                                  <script>
                                    document.getElementById('btn').addEventListener('click', () => {
                                      document.getElementById('out').textContent = 'ok';
                                    });
                                  </script>
                                </body></html>
                                ```
                            """.trimIndent(),
                        )
                    }
                }
                AgentRole.VERIFIER -> {
                    verifierCount++
                    val prompt = req.history.last().text
                    assertTrue(prompt.contains("Runtime WebView Smoke Test: PASSED (0 JS errors, 3 controls)"))
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_VERDICT,
                                mapOf("passed" to true, "summary" to "Widget passed static and runtime checks."),
                            ),
                        ),
                    )
                }
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Widget is ready.")
                else -> AgentLlmResponse()
            }
        }
        val verifier = FakeMiniAppRuntimeVerifier { idx, _ ->
            if (idx == 0) {
                MiniAppRuntimeCheckResult(
                    ok = false,
                    jsErrors = listOf("TypeError: Cannot set properties of null"),
                )
            } else {
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 3,
                    bodyTextLength = 12,
                )
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null, miniAppVerifier = verifier).run("Build a widget")
        assertTrue(outcome.completed)
        assertEquals(1, outcome.stepsPassed)
        assertEquals(2, execAttempt)
        assertEquals(1, verifierCount)
        assertEquals(2, verifier.verifiedHtml.size)
        assertEquals(ActionCardKind.MINI_APP, outcome.actionCards.first().kind)
        assertEquals("Widget", outcome.actionCards.first().title)
    }

    @Test fun pythonStepWritingSvgFileEmitsSvgChartCard() = runTest {
        val rawSvg = "<svg><title>Sales Chart</title><script>alert(1)</script><rect width='10' height='10'/></svg>"
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf(
                                        "title" to "Plot sales",
                                        "instructions" to "Write sales_chart.svg",
                                        "check" to "SVG saved",
                                        "needs_code" to true,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_RUN_STEP_CODE,
                            mapOf("code" to "write_file('sales_chart.svg', '<svg>...</svg>')"),
                        ),
                    ),
                )
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_VERDICT,
                            mapOf("passed" to true, "summary" to "Saved sales_chart.svg"),
                        ),
                    ),
                )
                AgentRole.SYNTHESIZER -> {
                    val prompt = req.history.last().text
                    assertTrue(prompt.contains("sales_chart.svg (offline SVG chart:"))
                    assertFalse(prompt.contains("<rect"))
                    assertFalse(prompt.contains("<script>alert(1)</script>"))
                    AgentLlmResponse(text = "Here is your sales chart.")
                }
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox {
            CodeExecutionResult(
                ok = true,
                stdout = "saved\n",
                writtenFiles = mapOf("sales_chart.svg" to rawSvg),
                durationMs = 5L,
            )
        }

        val outcome = AgentOrchestrator(llm, sandbox).run("Chart sales")
        assertTrue(outcome.completed)
        val svgCard = outcome.actionCards.firstOrNull { it.kind == ActionCardKind.SVG_CHART }
        assertNotNull(svgCard)
        assertEquals("Sales Chart", svgCard!!.title)
        assertEquals("sales_chart.svg · offline SVG", svgCard.subtitle)
        assertEquals("sales_chart.svg", svgCard.params["filename"])
        val sanitizedSvg = svgCard.params["svg"].orEmpty()
        assertFalse(sanitizedSvg.contains("<script", ignoreCase = true))
        assertFalse(sanitizedSvg.contains("alert(1)"))
        assertTrue(sanitizedSvg.contains("<rect"))
        val traceCard = outcome.actionCards.first { it.kind == ActionCardKind.AGENT_TRACE }
        assertFalse(traceCard.params["files_json"]?.contains("sales_chart.svg") == true)
    }

    @Test fun preSeededAppHtmlIsPassedToPlannerAndExecutorForIterativeEdits() = runTest {
        val padding = "<!-- " + "x".repeat(1_600) + " -->"
        val existingHtml = """
            <!DOCTYPE html><html><head><title>Counter</title></head><body>
              $padding
              <button id="inc">+1</button>
              <div id="count">0</div>
              <script>
                let n = 0;
                document.getElementById('inc').addEventListener('click', () => {
                  document.getElementById('count').textContent = String(++n);
                });
              </script>
            </body></html>
        """.trimIndent()
        var plannerPrompt = ""
        var executorPrompt = ""

        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> {
                    plannerPrompt = req.history.last().text
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_PLAN,
                                mapOf(
                                    "steps" to listOf(
                                        mapOf(
                                            "title" to "Add reset button",
                                            "instructions" to "Update app.html to add a reset button",
                                            "check" to "Reset sets count to 0",
                                            "creates_app" to true,
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                }
                AgentRole.EXECUTOR -> {
                    executorPrompt = req.history.last().text
                    AgentLlmResponse(
                        text = """
                            ```html
                            <!DOCTYPE html><html><head><title>Counter</title></head><body>
                              <button id="inc">+1</button>
                              <button id="reset">Reset</button>
                              <div id="count">0</div>
                              <script>
                                let n = 0;
                                document.getElementById('inc').addEventListener('click', () => {
                                  document.getElementById('count').textContent = String(++n);
                                });
                                document.getElementById('reset').addEventListener('click', () => {
                                  n = 0;
                                  document.getElementById('count').textContent = '0';
                                });
                              </script>
                            </body></html>
                            ```
                        """.trimIndent(),
                    )
                }
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_VERDICT,
                            mapOf("passed" to true, "summary" to "Reset button added."),
                        ),
                    ),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Updated Counter with a reset button.")
                else -> AgentLlmResponse()
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null).run(
            userGoal = "Add a reset button to the counter app",
            initialFiles = mapOf("app.html" to existingHtml),
        )
        assertTrue(outcome.completed)
        assertEquals(1, outcome.stepsPassed)
        assertTrue(plannerPrompt.contains("existing HTML mini-app"))
        assertTrue(plannerPrompt.contains("app.html"))
        assertTrue(executorPrompt.contains("Current app.html"))
        assertTrue(executorPrompt.contains("document.getElementById('inc').addEventListener"))
        val miniAppCard = outcome.actionCards.first { it.kind == ActionCardKind.MINI_APP }
        assertTrue(miniAppCard.params["html"]?.contains("reset") == true)
    }

    @Test fun largeMiniAppHtmlIsNotTruncatedForExecutorOrVerifier() = runTest {
        val cssPad = ".pad_rule { margin: 2px; padding: 2px; border: 1px solid #333; }\n".repeat(100)
        val endScriptMarker = "/*END_SCRIPT_COLLISION_MARKER*/"
        val existingHtml = """
            <!DOCTYPE html><html><head><title>Platformer</title><style>
            $cssPad
            </style></head><body>
              <canvas id="gameCanvas" width="600" height="320"></canvas>
              <button id="leftBtn">Left</button>
              <script>
                const canvas = document.getElementById('gameCanvas');
                document.getElementById('leftBtn').addEventListener('pointerdown', () => {});
                function update() { $endScriptMarker return true; }
                update();
              </script>
            </body></html>
        """.trimIndent()
        assertTrue("Expected test HTML > 6000 chars, got ${existingHtml.length}", existingHtml.length > 6_000)

        var executorPrompt = ""
        var verifierPrompt = ""
        var verifierSystemPrompt = ""

        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf(
                                        "title" to "Add touch controls",
                                        "instructions" to "Update app.html with touch buttons",
                                        "check" to "Buttons move player",
                                        "creates_app" to true,
                                        "needs_code" to false,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    executorPrompt = req.history.last().text
                    AgentLlmResponse(text = "```html\n${existingHtml.replace("return true;", "return 1;")}\n```")
                }
                AgentRole.VERIFIER -> {
                    verifierPrompt = req.history.last().text
                    verifierSystemPrompt = req.systemPrompt
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_VERDICT,
                                mapOf("passed" to true, "summary" to "Full script verified."),
                            ),
                        ),
                    )
                }
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Touch controls added cleanly.")
                else -> AgentLlmResponse()
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null).run(
            userGoal = "Add touch buttons",
            initialFiles = mapOf("app.html" to existingHtml),
        )
        assertTrue(outcome.completed)
        assertTrue(executorPrompt.contains(endScriptMarker))
        assertTrue(verifierPrompt.contains(endScriptMarker))
        assertEquals(AgentSchemas.VERIFIER_MINI_APP_SYSTEM_PROMPT, verifierSystemPrompt)
    }

    @Test fun plannerMultipleCreatesAppStepsCollapseIntoSingleMiniAppStep() = runTest {
        var execCount = 0
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf("title" to "Build HTML scaffold", "instructions" to "Canvas HTML", "check" to "Canvas exists", "creates_app" to true),
                                    mapOf("title" to "Add physics loop", "instructions" to "Gravity HTML", "check" to "Moves", "creates_app" to true),
                                    mapOf("title" to "Add jump controls", "instructions" to "Jump HTML", "check" to "Jumps", "creates_app" to true),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    execCount++
                    AgentLlmResponse(
                        text = """
                            ```html
                            <!DOCTYPE html><html><head><title>Platformer</title></head><body>
                              <canvas id="c" width="320" height="200"></canvas>
                              <button id="jumpBtn">Jump</button>
                              <script>
                                const c = document.getElementById('c');
                                document.getElementById('jumpBtn').addEventListener('pointerdown', () => {});
                              </script>
                            </body></html>
                            ```
                        """.trimIndent(),
                    )
                }
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "Merged app verified."))),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Built complete platformer.")
                else -> AgentLlmResponse()
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null).run("Build platformer demo")
        assertTrue(outcome.completed)
        assertEquals(1, execCount)
        assertEquals(1, outcome.stepsPassed)
        assertEquals(1, outcome.totalLeafSteps)
        assertEquals(ActionCardKind.MINI_APP, outcome.actionCards.first().kind)
    }

    @Test fun splittingMiniAppStepKeepsHtmlSubStepsOutOfPythonSandbox() = runTest {
        var execAttempt = 0
        var subExecCount = 0
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf(
                                        "title" to "Build playable app",
                                        "instructions" to "Create interactive HTML game",
                                        "check" to "Works",
                                        "creates_app" to true,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.SUB_ORCHESTRATOR -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    // Omitted creates_app and defaulted needs_code; still HTML-only so must NOT hit Python!
                                    mapOf("title" to "Fix HTML button DOM ids", "instructions" to "Fix app.html ids", "check" to "Valid HTML"),
                                    mapOf("title" to "Wire button JS logic", "instructions" to "Wire app.html buttons", "check" to "Buttons work"),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    execAttempt++
                    assertTrue(req.declarations.isEmpty())
                    val html = if (execAttempt <= 2) {
                        // Missing DOM id triggers fast-fail so step 1 splits
                        "<!DOCTYPE html><html><head><title>App</title></head><body><button id=\"b\">Go</button><script>document.getElementById('missing')</script></body></html>"
                    } else {
                        subExecCount++
                        "<!DOCTYPE html><html><head><title>App</title></head><body><button id=\"b\">Go</button><script>document.getElementById('b').addEventListener('pointerdown',()=>{})</script></body></html>"
                    }
                    AgentLlmResponse(text = "```html\n$html\n```")
                }
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "Sub-step passed."))),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Recovered app.")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox {
            error("Python sandbox must never be invoked for HTML mini-app sub-steps")
        }

        val outcome = AgentOrchestrator(
            llm = llm,
            sandbox = sandbox,
            config = OrchestratorConfig(maxRetriesPerStep = 1, maxStepSplits = 1, maxInferenceCalls = 14),
        ).run("Build HTML app")
        assertTrue(outcome.completed)
        assertEquals(0, sandbox.requests.size)
        assertEquals(2, subExecCount)
        assertEquals(2, outcome.stepsPassed)
    }

    @Test fun synthesizerForMiniAppCapsTokensAppliesUserStyleAndStripsLeakedHtml() = runTest {
        var capturedSynthReq: AgentLlmRequest? = null
        val streamedUpdates = mutableListOf<String>()

        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf("title" to "Build counter", "instructions" to "HTML counter", "check" to "Increments", "creates_app" to true),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> AgentLlmResponse(
                    text = """
                        ```html
                        <!DOCTYPE html><html><head><title>Counter</title></head><body>
                          <button id="inc">+1</button><span id="v">0</span>
                          <script>document.getElementById('inc').onclick=()=>{document.getElementById('v').textContent='1'}</script>
                        </body></html>
                        ```
                    """.trimIndent(),
                )
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "Works."))),
                )
                AgentRole.SYNTHESIZER -> {
                    capturedSynthReq = req
                    AgentLlmResponse(
                        text = "Built Counter app. Tap +1 to increment.\n```html\n<!DOCTYPE html><html><body>leaked",
                    )
                }
                else -> AgentLlmResponse()
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null).run(
            userGoal = "Build counter",
            userStylePrompt = "Write in plain direct prose.",
            onUpdate = { upd ->
                if (upd.streamedText.isNotBlank()) streamedUpdates += upd.streamedText
            },
        )
        assertTrue(outcome.completed)
        val synthReq = requireNotNull(capturedSynthReq)
        assertEquals(448, synthReq.maxOutputTokens)
        assertTrue(synthReq.systemPrompt.contains("Write in plain direct prose."))
        assertTrue(synthReq.systemPrompt.contains("Do NOT output any HTML"))
        assertEquals("Built Counter app. Tap +1 to increment.", outcome.finalText)
        assertTrue(streamedUpdates.none { it.contains("<!DOCTYPE", ignoreCase = true) })
    }

    @Test fun incrementalCheckpointSavedBetweenStepsAndDurationRecordedInTrace() = runTest {
        val savedCheckpoints = mutableListOf<AgentCheckpoint>()
        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf("title" to "Step 1", "instructions" to "One", "check" to "ok", "needs_code" to true),
                                    mapOf("title" to "Step 2", "instructions" to "Two", "check" to "ok", "needs_code" to true),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_RUN_STEP_CODE, mapOf("code" to "print(1)"))),
                )
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "ok"))),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Done.")
                else -> AgentLlmResponse()
            }
        }
        val sandbox = FakeSandbox { CodeExecutionResult(ok = true, stdout = "1\n") }

        val outcome = AgentOrchestrator(llm, sandbox).run(
            userGoal = "Two steps",
            conversationId = 55L,
            onSaveCheckpoint = { savedCheckpoints += it },
        )
        assertTrue(outcome.completed)
        assertEquals(1, savedCheckpoints.size)
        assertEquals(1, savedCheckpoints.first().nextStepIndex)
        assertEquals(1, savedCheckpoints.first().traces.size)
        val traceCard = outcome.actionCards.first { it.kind == ActionCardKind.AGENT_TRACE }
        assertTrue(traceCard.params["steps_json"]?.contains("\"duration_ms\"") == true)
    }

    @Test fun miniAppExecutorReceivesRetrievedRagRecipesAndErrorGotchasOnRetry() = runTest {
        var plannerPrompt = ""
        val execPrompts = mutableListOf<String>()
        var verifierCount = 0

        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> {
                    plannerPrompt = req.history.last().text
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_PLAN,
                                mapOf(
                                    "steps" to listOf(
                                        mapOf(
                                            "title" to "Build Snake game",
                                            "instructions" to "Create Snake game with D-pad and score",
                                            "check" to "Playable",
                                            "creates_app" to true,
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                }
                AgentRole.EXECUTOR -> {
                    execPrompts += req.history.last().text
                    if (execPrompts.size == 1) {
                        AgentLlmResponse(
                            text = """
                                ```html
                                <!DOCTYPE html><html><head><title>Snake</title></head><body>
                                  <canvas id="c" width="320" height="320"></canvas>
                                  <button id="r">Restart</button>
                                  <script>
                                    const g = NanoKit.canvas('c', 320, 320);
                                    document.getElementById('r').onclick = () => alert('Game Over');
                                  </script>
                                </body></html>
                                ```
                            """.trimIndent(),
                        )
                    } else {
                        AgentLlmResponse(
                            text = """
                                ```html
                                <!DOCTYPE html><html><head><title>Snake</title></head><body>
                                  <div id="msg" class="nk-msg">Ready</div>
                                  <canvas id="c" width="320" height="320"></canvas>
                                  <div id="pad"></div>
                                  <script>
                                    const g = NanoKit.canvas('c', 320, 320);
                                    NanoKit.controls('pad', 'dpad');
                                    g.clear('#111827');
                                    g.rect(20, 20, 20, 20, '#22c55e');
                                  </script>
                                </body></html>
                                ```
                            """.trimIndent(),
                        )
                    }
                }
                AgentRole.VERIFIER -> {
                    verifierCount++
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "Snake works")),
                        ),
                    )
                }
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Built Snake game.")
                else -> AgentLlmResponse()
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null).run("Build a playable Snake game with D-pad controls")
        assertTrue(outcome.completed)
        assertEquals(1, verifierCount)
        assertEquals(2, execPrompts.size)
        assertTrue(plannerPrompt.contains("Offline NanoKit runtime is preloaded"))
        assertTrue(execPrompts[0].contains("Reference Kit & Blueprint"))
        assertTrue(execPrompts[0].contains("Grid Arcade Blueprint"))
        assertTrue(execPrompts[0].contains("NanoKit.controls"))
        assertTrue(execPrompts[1].contains("Previous Failed Draft"))
        assertTrue(execPrompts[1].contains("alert('Game Over')"))
        assertTrue(execPrompts[1].contains("Fix Gotchas:"))
        assertTrue(execPrompts[1].contains("NanoKit.store"))
    }

    @Test fun monochromeCanvasRuntimeCheckFastFailsBeforeLlmVerifier() = runTest {
        var attempt = 0
        var verifierCount = 0
        val execPrompts = mutableListOf<String>()

        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf(
                                        "title" to "Build canvas game",
                                        "instructions" to "Draw colored game scene",
                                        "check" to "Canvas renders game",
                                        "creates_app" to true,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    attempt++
                    execPrompts += req.history.last().text
                    AgentLlmResponse(
                        text = """
                            ```html
                            <!DOCTYPE html><html><head><title>Breakout</title></head><body>
                              <canvas id="c" width="320" height="240"></canvas>
                              <script>
                                const g = NanoKit.canvas('c', 320, 240);
                                g.clear('#111827');
                                g.rect(100, 200, 60, 10, '#38bdf8');
                              </script>
                            </body></html>
                            ```
                        """.trimIndent(),
                    )
                }
                AgentRole.VERIFIER -> {
                    verifierCount++
                    val vPrompt = req.history.last().text
                    assertTrue(vPrompt.contains("canvasColors=4"))
                    assertTrue(vPrompt.contains("canvasChanged=true"))
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(AgentSchemas.TOOL_SUBMIT_VERDICT, mapOf("passed" to true, "summary" to "Rendered clearly")),
                        ),
                    )
                }
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Built Breakout.")
                else -> AgentLlmResponse()
            }
        }

        val verifier = FakeMiniAppRuntimeVerifier { idx, _ ->
            if (idx == 0) {
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 1,
                    canvasCount = 1,
                    canvasUniqueColors = 1,
                    canvasChanged = false,
                    warnings = listOf("Canvas appears blank or single solid color (1 color)."),
                )
            } else {
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 1,
                    canvasCount = 1,
                    canvasUniqueColors = 4,
                    canvasChanged = true,
                )
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null, miniAppVerifier = verifier).run("Build Breakout")
        assertTrue(outcome.completed)
        assertEquals(2, attempt)
        assertEquals(1, verifierCount)
        assertTrue(execPrompts[1].contains("single-solid-color canvas"))
        assertTrue(execPrompts[1].contains("Fix Gotchas:"))
        assertTrue(execPrompts[1].contains("Draw >=2 distinct colors"))
    }

    @Test fun miniAppAttempt1NoReactivityFastFailsBeforeVerifierAndPassesAttempt2() = runTest {
        var attempt = 0
        var verifierCount = 0
        val execPrompts = mutableListOf<String>()
        val validHtml = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Pixel Pad</title></head>
            <body>
            <canvas id="c" width="320" height="320"></canvas>
            <button id="drawBtn">Draw</button>
            <script>
            const g = NanoKit.canvas('c', 320, 320);
            g.clear('#1e293b');
            g.rect(20, 20, 80, 80, '#38bdf8');
            document.getElementById('drawBtn').addEventListener('click', () => g.rect(40, 40, 40, 40, '#facc15'));
            </script>
            </body></html>
            ```
        """.trimIndent()

        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "goal" to "Build a Pixel Pad",
                                "steps" to listOf(
                                    mapOf(
                                        "title" to "Build Pixel Pad",
                                        "instructions" to "Render interactive pixel canvas",
                                        "check" to "Canvas updates on interaction",
                                        "needs_code" to false,
                                        "creates_app" to true,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    attempt++
                    execPrompts += req.history.last().text
                    AgentLlmResponse(text = validHtml)
                }
                AgentRole.VERIFIER -> {
                    verifierCount++
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_VERDICT,
                                mapOf("passed" to true, "summary" to "Canvas reactive on retry."),
                            ),
                        ),
                    )
                }
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Pixel Pad ready.")
                else -> AgentLlmResponse()
            }
        }

        val verifier = FakeMiniAppRuntimeVerifier { idx, _ ->
            if (idx == 0) {
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 2,
                    canvasCount = 1,
                    canvasUniqueColors = 2,
                    canvasChanged = false,
                    domChanged = false,
                    warnings = listOf("Exercising controls produced no visible DOM or canvas change."),
                )
            } else {
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 2,
                    canvasCount = 1,
                    canvasUniqueColors = 3,
                    canvasChanged = true,
                    domChanged = false,
                )
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null, miniAppVerifier = verifier).run("Make a pixel pad")
        assertTrue(outcome.completed)
        assertEquals(2, attempt)
        assertEquals(1, verifierCount)
        assertTrue(execPrompts[1].contains("no visible DOM or canvas change"))
        assertTrue(execPrompts[1].contains("Fix Gotchas:"))
    }

    @Test fun iterativeEditCommentOnlyNoOpFastFailsAndPassesVerifierWithDiff() = runTest {
        val beforeHtml = """
            <!DOCTYPE html>
            <html><head><title>Platformer</title></head>
            <body>
            <canvas id="c" width="320" height="200"></canvas>
            <button id="jumpBtn">Jump</button>
            <script>
            let vy = 0;
            function tryJump() { vy = 0; }
            document.getElementById('jumpBtn').addEventListener('click', tryJump);
            </script>
            </body></html>
        """.trimIndent()
        val commentOnlyHtml = beforeHtml.replace(
            "function tryJump() { vy = 0; }",
            "// FIX: pretend jump fixed\nfunction tryJump() { vy = 0; }",
        )
        val realFixHtml = beforeHtml.replace(
            "function tryJump() { vy = 0; }",
            "function tryJump() { vy = -8; }",
        )

        var execAttempt = 0
        var verifierCount = 0
        val execPrompts = mutableListOf<String>()
        var verifierPrompt = ""

        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf(
                                        "title" to "Fix jump logic",
                                        "instructions" to "Make jump apply upward velocity",
                                        "check" to "tryJump sets negative vy",
                                        "creates_app" to true,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    execAttempt++
                    execPrompts += req.history.last().text
                    val replyHtml = if (execAttempt == 1) commentOnlyHtml else realFixHtml
                    AgentLlmResponse(text = "```html\n$replyHtml\n```")
                }
                AgentRole.VERIFIER -> {
                    verifierCount++
                    verifierPrompt = req.history.last().text
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_VERDICT,
                                mapOf("passed" to true, "summary" to "tryJump now sets vy = -8."),
                            ),
                        ),
                    )
                }
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Jump logic fixed.")
                else -> AgentLlmResponse()
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null).run(
            userGoal = "Fix jump logic in app.html",
            initialFiles = mapOf("app.html" to beforeHtml),
        )
        assertTrue(outcome.completed)
        assertEquals(2, execAttempt)
        assertEquals(1, verifierCount)
        assertTrue(execPrompts[1].contains("NO executable code changes"))
        assertTrue(verifierPrompt.contains("Edit Diff vs Previous app.html:"))
        assertTrue(verifierPrompt.contains("function tryJump() { vy = -8; }"))
    }

    @Test fun iterativeBugFixEnablesThinkingOnAttempt1AndRewriteSkipsPreserveGotcha() = runTest {
        val beforeHtml = """
            <!DOCTYPE html><html><head><title>Platformer</title></head><body>
            <button id="jumpBtn">Jump</button>
            <script>document.getElementById('jumpBtn').addEventListener('click', () => {});</script>
            </body></html>
        """.trimIndent()
        val fixedHtml = beforeHtml.replace("() => {}", "() => { window.__jumped = true; }")

        val seenThinking = mutableListOf<Boolean>()
        val seenExecPrompts = mutableListOf<String>()

        suspend fun runCase(goal: String) {
            val llm = ScriptedLlm { _, req ->
                when (req.role) {
                    AgentRole.PLANNER -> AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_PLAN,
                                mapOf(
                                    "steps" to listOf(
                                        mapOf(
                                            "title" to "Fix platformer movement",
                                            "instructions" to goal,
                                            "check" to "Jump updates state",
                                            "creates_app" to true,
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                    AgentRole.EXECUTOR -> {
                        seenThinking += req.thinking
                        seenExecPrompts += req.history.last().text
                        AgentLlmResponse(text = "```html\n$fixedHtml\n```")
                    }
                    AgentRole.VERIFIER -> AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_VERDICT,
                                mapOf("passed" to true, "summary" to "Updated jump handler."),
                            ),
                        ),
                    )
                    AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Done.")
                    else -> AgentLlmResponse()
                }
            }
            val out = AgentOrchestrator(llm, sandbox = null).run(
                userGoal = goal,
                initialFiles = mapOf("app.html" to beforeHtml),
            )
            assertTrue(out.completed)
        }

        runCase("Jump is not working")
        assertTrue("Expected thinking=true on attempt 1 for bug-fix edit", seenThinking[0])
        assertTrue("Expected preserve-IDs gotcha on normal bug fix", seenExecPrompts[0].contains("Preserve all working HTML IDs"))

        seenThinking.clear()
        seenExecPrompts.clear()
        runCase("remake the movement logic, start from scratch.")
        assertTrue("Expected thinking=true on rewrite from scratch", seenThinking[0])
        assertFalse(
            "Did not expect gotcha_iterative_edit anchoring on rewrite from scratch",
            seenExecPrompts[0].contains("Preserve all working HTML IDs"),
        )
        assertTrue(seenExecPrompts[0].contains("REMAKE/REWRITE from scratch"))
    }

    @Test fun bugFixPhrasingEnablesThinkingOnExecutorAndVerifierWithoutMaxTokenCap() = runTest {
        val beforeHtml = """
            <!DOCTYPE html><html><head><title>Calc</title></head><body>
            <div id="display">0</div>
            <button id="clear">C</button>
            <script>document.getElementById('clear').onclick = () => { document.getElementById('display').textContent = 'clear'; };</script>
            </body></html>
        """.trimIndent()
        val fixedHtml = beforeHtml.replace("textContent = 'clear'", "textContent = '0'")

        val prompts = listOf(
            "the clear function does not work and I am getting errors when I attempt arithmetic.",
            "here are some screenshots of the problems the app has",
        )
        for (goal in prompts) {
            var execThinking: Boolean? = null
            var verifyThinking: Boolean? = null
            var verifyMaxTokens: Int? = 999
            val llm = ScriptedLlm { _, req ->
                when (req.role) {
                    AgentRole.PLANNER -> AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_PLAN,
                                mapOf(
                                    "steps" to listOf(
                                        mapOf(
                                            "title" to "Fix calculator bugs",
                                            "instructions" to goal,
                                            "check" to "Clear resets display to 0",
                                            "creates_app" to true,
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                    AgentRole.EXECUTOR -> {
                        execThinking = req.thinking
                        AgentLlmResponse(text = "```html\n$fixedHtml\n```")
                    }
                    AgentRole.VERIFIER -> {
                        verifyThinking = req.thinking
                        verifyMaxTokens = req.maxOutputTokens
                        AgentLlmResponse(
                            toolCalls = listOf(
                                AgentToolCall(
                                    AgentSchemas.TOOL_SUBMIT_VERDICT,
                                    mapOf("passed" to true, "summary" to "Clear handler fixed."),
                                ),
                            ),
                        )
                    }
                    AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Fixed clear.")
                    else -> AgentLlmResponse()
                }
            }
            val outcome = AgentOrchestrator(llm, sandbox = null).run(
                userGoal = goal,
                initialFiles = mapOf("app.html" to beforeHtml),
            )
            assertTrue(outcome.completed)
            assertEquals("Expected attempt-1 Executor thinking=true for: $goal", true, execThinking)
            assertEquals("Expected Verifier thinking=true for: $goal", true, verifyThinking)
            assertNull("Expected Verifier maxOutputTokens=null when thinking=true for: $goal", verifyMaxTokens)
        }
    }

    @Test fun userImagesForwardToPlannerExecutorVerifierAndDegradeGracefullyOnTooLong() = runTest {
        val beforeHtml = """
            <!DOCTYPE html><html><head><title>Calc</title></head><body>
            <div id="display">0</div><button id="c">C</button>
            <script>document.getElementById('c').onclick = () => { document.getElementById('display').textContent = 'bad'; };</script>
            </body></html>
        """.trimIndent()
        val fixedHtml = beforeHtml.replace("textContent = 'bad'", "textContent = '0'")
        val imgs = listOf("/tmp/s1.jpg", "/tmp/s2.jpg", "/tmp/s3.jpg", "/tmp/s4.jpg")
        val seenByRole = LinkedHashMap<AgentRole, MutableList<List<String>>>()
        var threwForImageOnce = false
        var fallbackExecutorText = ""

        val llm = ScriptedLlm { _, req ->
            seenByRole.getOrPut(req.role) { mutableListOf() }.add(req.history.last().images)
            when (req.role) {
                AgentRole.PLANNER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_PLAN,
                            mapOf(
                                "steps" to listOf(
                                    mapOf(
                                        "title" to "Inspect screenshot and fix",
                                        "instructions" to "Fix clear button shown in screenshot",
                                        "check" to "Button sets 0",
                                        "creates_app" to true,
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                AgentRole.EXECUTOR -> {
                    if (!threwForImageOnce && req.history.last().images.isNotEmpty()) {
                        threwForImageOnce = true
                        throw NanoException(NanoException.Kind.TOO_LARGE, "Image batch too large")
                    }
                    fallbackExecutorText = req.history.last().text
                    AgentLlmResponse(text = "```html\n$fixedHtml\n```")
                }
                AgentRole.VERIFIER -> AgentLlmResponse(
                    toolCalls = listOf(
                        AgentToolCall(
                            AgentSchemas.TOOL_SUBMIT_VERDICT,
                            mapOf("passed" to true, "summary" to "Fixed per screenshot."),
                        ),
                    ),
                )
                AgentRole.SYNTHESIZER -> AgentLlmResponse(text = "Fixed clear behavior.")
                else -> AgentLlmResponse()
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null).run(
            userGoal = "Screenshot bug fix",
            initialFiles = mapOf("app.html" to beforeHtml),
            userImages = imgs,
        )
        assertTrue(outcome.completed)
        val expectedCap = imgs.take(3)
        assertEquals(listOf(expectedCap), seenByRole[AgentRole.PLANNER])
        assertEquals(listOf(expectedCap, emptyList()), seenByRole[AgentRole.EXECUTOR])
        assertEquals(listOf(expectedCap), seenByRole[AgentRole.VERIFIER])
        assertEquals(listOf(emptyList<String>()), seenByRole[AgentRole.SYNTHESIZER])
        assertTrue(fallbackExecutorText.contains("[Attached image(s) omitted due to model/token limit]"))
    }

    @Test fun miniAppAttempt1UiErrorTextFastFailsBeforeVerifierAndPassesAttempt2() = runTest {
        var attempt = 0
        var verifierCount = 0
        val execPrompts = mutableListOf<String>()
        var plannerPrompt = ""
        var verifierPrompt = ""
        var synthPrompt = ""
        val validHtml = """
            ```html
            <!DOCTYPE html>
            <html><head><title>Tip Calc</title></head>
            <body>
            <input id="bill" type="number" value="50">
            <div id="out">10</div>
            <script>
            document.getElementById('bill').addEventListener('input', () => {
              const v = parseFloat(document.getElementById('bill').value) || 0;
              document.getElementById('out').textContent = (v * 0.2).toFixed(2);
            });
            </script>
            </body></html>
            ```
        """.trimIndent()

        val llm = ScriptedLlm { _, req ->
            when (req.role) {
                AgentRole.PLANNER -> {
                    plannerPrompt = req.history.last().text
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_PLAN,
                                mapOf(
                                    "goal" to "Build a tip calculator",
                                    "steps" to listOf(
                                        mapOf(
                                            "title" to "Build tip calculator",
                                            "instructions" to "Render interactive tip calculator",
                                            "check" to "Output never displays NaN or undefined",
                                            "needs_code" to false,
                                            "creates_app" to true,
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                }
                AgentRole.EXECUTOR -> {
                    attempt++
                    execPrompts += req.history.last().text
                    AgentLlmResponse(text = validHtml)
                }
                AgentRole.VERIFIER -> {
                    verifierCount++
                    verifierPrompt = req.history.last().text
                    AgentLlmResponse(
                        toolCalls = listOf(
                            AgentToolCall(
                                AgentSchemas.TOOL_SUBMIT_VERDICT,
                                mapOf("passed" to true, "summary" to "No NaN or undefined displayed."),
                            ),
                        ),
                    )
                }
                AgentRole.SYNTHESIZER -> {
                    synthPrompt = req.history.last().text
                    AgentLlmResponse(text = "Tip calculator ready.")
                }
                else -> AgentLlmResponse()
            }
        }

        val verifier = FakeMiniAppRuntimeVerifier { idx, _ ->
            if (idx == 0) {
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 1,
                    domChanged = true,
                    warnings = listOf("UI displayed runtime error text: 'NaN'"),
                )
            } else {
                MiniAppRuntimeCheckResult(
                    ok = true,
                    interactiveCount = 1,
                    domChanged = true,
                )
            }
        }

        val outcome = AgentOrchestrator(llm, sandbox = null, miniAppVerifier = verifier).run("Build a tip calculator")
        assertTrue(outcome.completed)
        assertEquals(2, attempt)
        assertEquals(1, verifierCount)
        assertTrue(execPrompts[1].contains("UI displayed runtime error text: 'NaN'"))
        assertTrue(execPrompts[1].contains("Previous Failed Draft"))
        assertTrue(plannerPrompt.contains("## Goal"))
        assertTrue(execPrompts[0].contains("## Goal"))
        assertTrue(execPrompts[0].contains("## Instructions"))
        assertTrue(execPrompts[1].contains("## Previous Attempt Feedback"))
        assertTrue(verifierPrompt.contains("## Runtime Checks"))
        assertTrue(synthPrompt.contains("## Verified Results"))
    }
}
