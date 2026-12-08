package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.sandbox.OutputScraper

/** Executes sandboxed Python 3 code in an isolated process via [CodeSandbox]. */
class PythonTool(
    private val sandbox: CodeSandbox,
    private val outputScraper: OutputScraper = OutputScraper(),
    private val timeoutMs: Long = CodeExecutionRequest.DEFAULT_TIMEOUT_MS,
) : NanoTool {

    override val declaration = FunctionDeclaration(
        NAME,
        "Execute Python 3 code in an isolated sandbox without network or filesystem access. Use print() or end with an expression to return values. Standard library modules (math, statistics, decimal, fractions, itertools, collections, re, json, csv, datetime, random, etc.) are available.",
        FunctionSchema(
            FunctionType.OBJECT,
            null,
            mapOf(
                "code" to FunctionSchema(
                    FunctionType.STRING,
                    "Python 3 source code to run in the sandbox.",
                ),
            ),
            listOf("code"),
        ),
    )

    override val guidanceLine: String =
        "Call $NAME to execute sandboxed Python 3 code for multi-step math, algorithms, statistics, data or text processing, and verifying exact results. Use print() or end with an expression; standard library modules like math, statistics, decimal, fractions, itertools, collections, re, json, csv, datetime, and random are available."

    override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Running Python"

    override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
        val code = args.stringArg("code")?.trim()
        if (code.isNullOrEmpty()) {
            return ToolOutput(mapOf("error" to "Missing required parameter 'code'."))
        }
        if (code.length > MAX_CODE_CHARS) {
            return ToolOutput(
                mapOf(
                    "error" to "Code exceeds maximum length of $MAX_CODE_CHARS characters.",
                ),
            )
        }

        val execResult = sandbox.execute(
            CodeExecutionRequest(
                code = code,
                timeoutMs = timeoutMs,
            ),
        )
        val scraped = outputScraper.process(code, execResult)

        val resultMap = buildMap<String, Any> {
            put("ok", execResult.ok)
            put("duration_ms", execResult.durationMs)
            if (scraped.scrapedByModel) {
                put("output_summary", scraped.text)
                put("distilled", true)
                if (execResult.timedOut) put("timed_out", true)
                if (!execResult.error.isNullOrBlank()) {
                    put("error", PromptFormat.clamp(execResult.error, MAX_ERROR_FIELD_CHARS).first)
                }
            } else {
                if (execResult.stdout.isNotEmpty()) {
                    val out = if (execResult.stdout.length > OutputScraper.FALLBACK_MAX_CHARS) {
                        PromptFormat.clamp(execResult.stdout, OutputScraper.FALLBACK_MAX_CHARS).first
                    } else {
                        execResult.stdout
                    }
                    put("stdout", out)
                }
                if (!execResult.result.isNullOrBlank()) {
                    put("result", PromptFormat.clamp(execResult.result, OutputScraper.FALLBACK_MAX_CHARS).first)
                }
                if (execResult.stderr.isNotEmpty()) {
                    put("stderr", PromptFormat.clamp(execResult.stderr, OutputScraper.FALLBACK_MAX_CHARS).first)
                }
                if (!execResult.error.isNullOrBlank()) {
                    put("error", PromptFormat.clamp(execResult.error, OutputScraper.FALLBACK_MAX_CHARS).first)
                }
                if (execResult.timedOut) put("timed_out", true)
                if (scraped.truncated) put("truncated", true)
            }
        }

        val card = buildCodeRunCard(code, execResult, scraped)
        return ToolOutput(
            result = resultMap,
            actionCards = listOf(card),
        )
    }

    private fun buildCodeRunCard(
        code: String,
        execResult: dev.nanochat.ai.sandbox.CodeExecutionResult,
        scraped: dev.nanochat.ai.sandbox.ScrapedOutput,
    ): ActionCard {
        val title = when {
            execResult.timedOut -> "Python timed out"
            execResult.ok -> "Python \u00b7 ${execResult.durationMs} ms"
            else -> "Python error \u00b7 ${execResult.durationMs} ms"
        }
        val previewSource = when {
            !execResult.error.isNullOrBlank() -> execResult.error
            scraped.text.isNotBlank() -> scraped.text
            else -> code
        }
        val subtitle = previewSource
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
            .take(120)

        val params = buildMap<String, String> {
            put("code", PromptFormat.clamp(code, MAX_CARD_PARAM_CHARS).first)
            if (scraped.text.isNotBlank()) {
                put("output", PromptFormat.clamp(scraped.text, MAX_CARD_PARAM_CHARS).first)
            }
            if (!execResult.error.isNullOrBlank()) {
                put("error", PromptFormat.clamp(execResult.error, MAX_CARD_PARAM_CHARS).first)
            }
            put("ok", execResult.ok.toString())
            put("duration_ms", execResult.durationMs.toString())
            if (scraped.scrapedByModel) {
                put("distilled", "true")
            }
        }

        return ActionCard(
            kind = ActionCardKind.CODE_RUN,
            title = title,
            subtitle = subtitle,
            params = params,
        )
    }

    companion object {
        const val NAME = "runPython"
        const val MAX_CODE_CHARS = 16_000
        private const val MAX_ERROR_FIELD_CHARS = 800
        private const val MAX_CARD_PARAM_CHARS = 4_000
    }
}
