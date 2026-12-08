package dev.nanochat.ai.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSchemasTest {
    @Test fun parsePlanFromToolCallAndFencedJsonFallback() {
        val fromTool = AgentSchemas.parsePlan(
            response = AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall(
                        name = AgentSchemas.TOOL_SUBMIT_PLAN,
                        args = mapOf(
                            "steps" to listOf(
                                mapOf(
                                    "title" to "Build primes helper",
                                    "instructions" to "Write sieve in primes.py",
                                    "check" to "Assert count(100) == 25",
                                    "needs_code" to true,
                                ),
                                mapOf(
                                    "title" to "Summarize findings",
                                    "instructions" to "Explain results",
                                    "check" to "Matches output",
                                    "needs_code" to false,
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            maxSteps = 4,
            fallbackGoal = "fallback",
        )
        assertEquals(2, fromTool.size)
        assertEquals("1", fromTool[0].id)
        assertTrue(fromTool[0].needsCode)
        assertEquals("2", fromTool[1].id)
        assertFalse(fromTool[1].needsCode)

        val fromJson = AgentSchemas.parsePlan(
            response = AgentLlmResponse(
                text = """
                    Here is the plan:
                    ```json
                    {
                      "steps": [
                        {"title": "Compute", "instructions": "Run script", "check": "Prints 42", "needs_code": true}
                      ]
                    }
                    ```
                """.trimIndent(),
            ),
            maxSteps = 4,
            fallbackGoal = "fallback",
        )
        assertEquals(1, fromJson.size)
        assertEquals("Compute", fromJson[0].title)
    }

    @Test fun parsePlanFallsBackToSingleStepWhenMalformed() {
        val fallback = AgentSchemas.parsePlan(
            response = AgentLlmResponse(text = "I will just answer directly."),
            maxSteps = 4,
            fallbackGoal = "Compute primes below 100",
        )
        assertEquals(1, fallback.size)
        assertEquals("1", fallback[0].id)
        assertEquals("Compute primes below 100", fallback[0].instructions)
    }

    @Test fun parseExecutorCodeFromToolAndFencedPython() {
        val fromTool = AgentSchemas.parseExecutorCode(
            AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall(
                        AgentSchemas.TOOL_RUN_STEP_CODE,
                        mapOf(
                            "code" to "def sq(x): return x * x",
                            "save_file" to "helpers.py",
                            "test_code" to "import helpers\nassert helpers.sq(4) == 16\nprint(helpers.sq(4))",
                        ),
                    ),
                ),
            ),
        )
        assertNotNull(fromTool)
        assertEquals("helpers.py", fromTool!!.saveFile)
        assertTrue(fromTool.testCode!!.contains("helpers.sq(4)"))

        val fromFence = AgentSchemas.parseExecutorCode(
            AgentLlmResponse(text = "Running:\n```python\nprint(1 + 2)\n```"),
        )
        assertNotNull(fromFence)
        assertEquals("print(1 + 2)", fromFence!!.code)
        assertNull(fromFence.saveFile)
    }

    @Test fun parseVerdictRespectsExecOkGuardAndFallbacks() {
        val cannotAutoPassWhenExecFailed = AgentSchemas.parseVerdict(
            response = AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall(
                        AgentSchemas.TOOL_SUBMIT_VERDICT,
                        mapOf("passed" to true, "summary" to "looks good"),
                    ),
                ),
            ),
            execOk = false,
        )
        assertFalse(cannotAutoPassWhenExecFailed.passed)

        val failText = AgentSchemas.parseVerdict(
            response = AgentLlmResponse(text = "FAIL: Off by one error in loop"),
            execOk = true,
        )
        assertFalse(failText.passed)
        assertTrue(failText.feedback.contains("Off by one"))

        val passText = AgentSchemas.parseVerdict(
            response = AgentLlmResponse(text = "PASS: Output matched 76127"),
            execOk = true,
        )
        assertTrue(passText.passed)
        assertTrue(passText.summary.contains("76127"))
    }

    @Test fun parsePlanHandlesCreatesAppExplicitAndConservativeInference() {
        val fromTool = AgentSchemas.parsePlan(
            response = AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall(
                        name = AgentSchemas.TOOL_SUBMIT_PLAN,
                        args = mapOf(
                            "steps" to listOf(
                                mapOf(
                                    "title" to "Verify loan formula",
                                    "instructions" to "Write Python assertions for monthly payment",
                                    "check" to "Assert payment",
                                    "needs_code" to true,
                                    "creates_app" to false,
                                ),
                                mapOf(
                                    "title" to "Build loan mini-app",
                                    "instructions" to "Create interactive HTML sliders calculator",
                                    "check" to "Sliders update payment live",
                                    "creates_app" to true,
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            maxSteps = 4,
            fallbackGoal = "fallback",
        )
        assertEquals(2, fromTool.size)
        assertFalse(fromTool[0].createsApp)
        assertTrue(fromTool[0].needsCode)
        assertTrue(fromTool[1].createsApp)
        assertFalse(fromTool[1].needsCode)

        val jsonInferredAndExplicitFalse = AgentSchemas.parsePlan(
            response = AgentLlmResponse(
                text = """
                    ```json
                    {
                      "steps": [
                        {"title": "Test HTML parser in Python", "instructions": "Write Python asserts on HTML strings", "check": "Pass", "needs_code": true},
                        {"title": "Build interactive HTML UI", "instructions": "Create slider calculator page", "check": "Renders", "needs_code": false},
                        {"title": "Override stays false", "instructions": "Build HTML mini-app notes only", "check": "Text", "creates_app": false, "needs_code": false},
                        {"title": "Add HTML canvas touch controls", "instructions": "Update HTML game buttons for touch", "check": "Controls work"}
                      ]
                    }
                    ```
                """.trimIndent(),
            ),
            maxSteps = 4,
            fallbackGoal = "fallback",
        )
        assertEquals(4, jsonInferredAndExplicitFalse.size)
        assertFalse(jsonInferredAndExplicitFalse[0].createsApp)
        assertTrue(jsonInferredAndExplicitFalse[0].needsCode)
        assertTrue(jsonInferredAndExplicitFalse[1].createsApp)
        assertFalse(jsonInferredAndExplicitFalse[1].needsCode)
        assertFalse(jsonInferredAndExplicitFalse[2].createsApp)
        assertFalse(jsonInferredAndExplicitFalse[2].needsCode)
        assertTrue(jsonInferredAndExplicitFalse[3].createsApp)
        assertFalse(jsonInferredAndExplicitFalse[3].needsCode)
    }

    @Test fun agentToolsUseCamelCaseNamesAndParsersNormalizeLegacyAliases() {
        assertEquals("submitPlan", AgentSchemas.TOOL_SUBMIT_PLAN)
        assertEquals("runStepCode", AgentSchemas.TOOL_RUN_STEP_CODE)
        assertEquals("submitVerdict", AgentSchemas.TOOL_SUBMIT_VERDICT)
        assertEquals("submitPlan", AgentSchemas.SUBMIT_PLAN_TOOL.name)
        assertEquals("runStepCode", AgentSchemas.RUN_STEP_CODE_TOOL.name)
        assertEquals("submitVerdict", AgentSchemas.SUBMIT_VERDICT_TOOL.name)
        assertTrue(AgentSchemas.PLANNER_SYSTEM_PROMPT.contains("submitPlan"))
        assertTrue(AgentSchemas.SUB_ORCHESTRATOR_SYSTEM_PROMPT.contains("submitPlan"))
        assertTrue(AgentSchemas.EXECUTOR_CODE_SYSTEM_PROMPT.contains("runStepCode"))
        assertTrue(AgentSchemas.VERIFIER_SYSTEM_PROMPT.contains("submitVerdict"))
        assertTrue(AgentSchemas.VERIFIER_MINI_APP_SYSTEM_PROMPT.contains("submitVerdict"))

        val legacyPlan = AgentSchemas.parsePlan(
            response = AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall(
                        name = "submit_plan",
                        args = mapOf(
                            "steps" to listOf(
                                mapOf("title" to "Step A", "instructions" to "Do A", "check" to "A ok"),
                            ),
                        ),
                    ),
                ),
            ),
            maxSteps = 4,
            fallbackGoal = "fallback",
        )
        assertEquals(1, legacyPlan.size)
        assertEquals("Step A", legacyPlan[0].title)

        val pascalPlan = AgentSchemas.parsePlan(
            response = AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall(
                        name = "SubmitPlan",
                        args = mapOf(
                            "steps" to listOf(
                                mapOf("title" to "Step B", "instructions" to "Do B", "check" to "B ok"),
                            ),
                        ),
                    ),
                ),
            ),
            maxSteps = 4,
            fallbackGoal = "fallback",
        )
        assertEquals("Step B", pascalPlan[0].title)

        val legacyCode = AgentSchemas.parseExecutorCode(
            AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall("run_step_code", mapOf("code" to "print(42)")),
                ),
            ),
        )
        assertEquals("print(42)", legacyCode?.code)

        val pascalCode = AgentSchemas.parseExecutorCode(
            AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall("RunStepCode", mapOf("code" to "print(99)")),
                ),
            ),
        )
        assertEquals("print(99)", pascalCode?.code)

        val legacyVerdict = AgentSchemas.parseVerdict(
            AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall("submit_verdict", mapOf("passed" to true, "summary" to "All good")),
                ),
            ),
            execOk = true,
        )
        assertTrue(legacyVerdict.passed)
        assertEquals("All good", legacyVerdict.summary)

        val upperVerdict = AgentSchemas.parseVerdict(
            AgentLlmResponse(
                toolCalls = listOf(
                    AgentToolCall("SUBMIT_VERDICT", mapOf("passed" to false, "summary" to "Failed", "feedback" to "Fix")),
                ),
            ),
            execOk = true,
        )
        assertFalse(upperVerdict.passed)
        assertEquals("Fix", upperVerdict.feedback)
    }
}
