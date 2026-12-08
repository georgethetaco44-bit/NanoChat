package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.sandbox.OutputScraper
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonToolTest {
    @Test fun rejectsMissingOrOversizedCode() = runTest {
        val sandbox = FakeCodeSandbox(CodeExecutionResult(ok = true))
        val tool = PythonTool(sandbox)
        assertEquals("runPython", PythonTool.NAME)
        assertEquals("runPython", tool.declaration.name)
        assertTrue(tool.guidanceLine.contains("runPython"))

        val missing = tool.execute(emptyMap())
        assertTrue(missing.result["error"].toString().contains("Missing required parameter 'code'"))
        assertTrue(missing.actionCards.isEmpty())

        val tooLong = tool.execute(
            mapOf("code" to FunctionArgValue.StringValue("a".repeat(PythonTool.MAX_CODE_CHARS + 1))),
        )
        assertTrue(tooLong.result["error"].toString().contains("maximum length"))
        assertTrue(tooLong.actionCards.isEmpty())
    }

    @Test fun formatsSuccessResultAndCodeRunCard() = runTest {
        val sandbox = FakeCodeSandbox(
            CodeExecutionResult(
                ok = true,
                stdout = "primes=168\n",
                result = "76127",
                durationMs = 34,
            ),
        )
        val tool = PythonTool(sandbox)
        val output = tool.execute(mapOf("code" to FunctionArgValue.StringValue("print('primes=168')\n76127")))

        assertEquals(true, output.result["ok"])
        assertEquals(34L, output.result["duration_ms"])
        assertEquals("primes=168\n", output.result["stdout"])
        assertEquals("76127", output.result["result"])
        assertNull(output.result["error"])

        val card = output.actionCards.single()
        assertEquals(ActionCardKind.CODE_RUN, card.kind)
        assertEquals("Python · 34 ms", card.title)
        assertEquals("true", card.params["ok"])
        assertEquals("34", card.params["duration_ms"])
        assertTrue(card.params["output"].orEmpty().contains("primes=168"))
    }

    @Test fun formatsTimeoutAndDistilledOversizedOutput() = runTest {
        val timeoutSandbox = FakeCodeSandbox(
            CodeExecutionResult(
                ok = false,
                timedOut = true,
                error = "Python execution timed out and the sandbox process was reset.",
                durationMs = 8_012,
            ),
        )
        val timeoutOut = PythonTool(timeoutSandbox).execute(
            mapOf("code" to FunctionArgValue.StringValue("while True: pass")),
        )
        assertEquals(false, timeoutOut.result["ok"])
        assertEquals(true, timeoutOut.result["timed_out"])
        assertEquals("Python timed out", timeoutOut.actionCards.single().title)
        assertEquals("false", timeoutOut.actionCards.single().params["ok"])

        val noisySandbox = FakeCodeSandbox(
            CodeExecutionResult(
                ok = true,
                stdout = "row\n".repeat(1_000),
                durationMs = 50,
            ),
        )
        val scraper = OutputScraper { _, _ -> "1000 rows printed; final value verified." }
        val distilledOut = PythonTool(noisySandbox, scraper).execute(
            mapOf("code" to FunctionArgValue.StringValue("for _ in range(1000): print('row')")),
        )
        assertEquals(true, distilledOut.result["distilled"])
        assertEquals("1000 rows printed; final value verified.", distilledOut.result["output_summary"])
        val card = distilledOut.actionCards.single()
        assertEquals("true", card.params["distilled"])
        assertFalse(card.params["output"].isNullOrBlank())
    }

    private class FakeCodeSandbox(private val reply: CodeExecutionResult) : CodeSandbox {
        override suspend fun execute(request: CodeExecutionRequest): CodeExecutionResult = reply
    }
}
