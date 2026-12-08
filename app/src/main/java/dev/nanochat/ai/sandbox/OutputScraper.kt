package dev.nanochat.ai.sandbox

import dev.nanochat.ai.PromptFormat
import kotlinx.coroutines.CancellationException

data class ScrapedOutput(
    val text: String,
    val scrapedByModel: Boolean,
    val truncated: Boolean,
)

/**
 * Conditional sequential Nano subagent that distills oversized stdout/stderr into the essential
 * results, errors, and tracebacks before returning tool output to the main conversation turn.
 */
class OutputScraper(
    private val runNano: (suspend (systemPrompt: String, userPrompt: String) -> String?)? = null,
) {
    suspend fun process(code: String, result: CodeExecutionResult): ScrapedOutput {
        val raw = formatCombinedOutput(result)
        if (raw.isEmpty()) {
            return ScrapedOutput(text = "", scrapedByModel = false, truncated = result.truncated)
        }
        if (raw.length <= RAW_PASSTHROUGH_CHARS) {
            return ScrapedOutput(text = raw, scrapedByModel = false, truncated = result.truncated)
        }

        val preReduced = deterministicPreReduce(raw, MODEL_INPUT_MAX_CHARS)
        if (runNano != null) {
            val summary = try {
                runNano(SCRAPER_SYSTEM_PROMPT, buildUserPrompt(code, result, preReduced))
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (summary != null) {
                val (clamped, _) = PromptFormat.clamp(summary, FALLBACK_MAX_CHARS)
                if (clamped.isNotEmpty()) {
                    return ScrapedOutput(text = clamped, scrapedByModel = true, truncated = true)
                }
            }
        }

        return ScrapedOutput(
            text = deterministicPreReduce(raw, FALLBACK_MAX_CHARS),
            scrapedByModel = false,
            truncated = true,
        )
    }

    companion object {
        const val RAW_PASSTHROUGH_CHARS = 1_500
        const val MODEL_INPUT_MAX_CHARS = 10_000
        const val FALLBACK_MAX_CHARS = 1_800

        internal const val SCRAPER_SYSTEM_PROMPT =
            "You extract the essential output from a Python sandbox run for another assistant turn. " +
                "Keep exact final values, key counts/tables, and any exceptions, line numbers, or error messages. " +
                "Omit repetitive progress logs and filler. Reply concisely in plain text or short bullets."

        internal fun formatCombinedOutput(result: CodeExecutionResult): String {
            val sections = ArrayList<String>(4)
            if (result.stdout.isNotBlank()) {
                sections += result.stdout.trimEnd()
            }
            if (!result.result.isNullOrBlank()) {
                sections += "Result: ${result.result}"
            }
            if (result.stderr.isNotBlank()) {
                sections += "Stderr:\n${result.stderr.trimEnd()}"
            }
            if (!result.error.isNullOrBlank()) {
                sections += "Error:\n${result.error.trimEnd()}"
            }
            return sections.joinToString("\n\n")
        }

        internal fun buildUserPrompt(
            code: String,
            result: CodeExecutionResult,
            preReducedOutput: String,
        ): String {
            val (clampedCode, _) = PromptFormat.clamp(code.trim(), 1_200)
            return buildString {
                append("Code:\n```python\n")
                append(clampedCode)
                append("\n```\n\n")
                append("Status: ")
                append(
                    when {
                        result.timedOut -> "TIMED_OUT"
                        result.ok -> "OK"
                        else -> "ERROR"
                    },
                )
                append(" (${result.durationMs} ms)\n\n")
                append("Execution output:\n")
                append(preReducedOutput)
            }
        }

        internal fun deterministicPreReduce(raw: String, maxChars: Int): String {
            if (maxChars <= 0) return ""
            if (raw.length <= maxChars) return raw
            if (maxChars < 120) return raw.take(maxChars)

            val headBudget = (maxChars * 0.40).toInt().coerceAtLeast(32)
            val tailBudget = (maxChars * 0.40).toInt().coerceAtLeast(32)
            val errorBudget = (maxChars - headBudget - tailBudget - 64).coerceAtLeast(0)

            val head = PromptFormat.clamp(raw, headBudget).first
            val tailStart = (raw.length - tailBudget).coerceAtLeast(head.length)
            val rawTail = raw.substring(tailStart)
            val tailNewline = rawTail.indexOf('\n')
            val tail = if (tailNewline in 1 until (rawTail.length / 3)) {
                rawTail.substring(tailNewline + 1).trimStart()
            } else {
                rawTail
            }

            val middle = if (tailStart > head.length) raw.substring(head.length, tailStart) else ""
            val errorLines = if (errorBudget > 0 && middle.isNotEmpty()) {
                extractErrorLines(middle, errorBudget)
            } else {
                ""
            }

            val combined = buildString {
                append(head)
                if (errorLines.isNotEmpty()) {
                    append("\n\n[... error lines extracted ...]\n")
                    append(errorLines)
                    append("\n[... tail ...]\n")
                } else {
                    append("\n\n[... truncated ${raw.length - head.length - tail.length} chars ...]\n\n")
                }
                append(tail)
            }
            return if (combined.length <= maxChars) combined else PromptFormat.clamp(combined, maxChars).first
        }

        private val TRACEBACK_FILE_LINE = Regex("""(?i)file\s+"[^"]+",\s+line\s+\d+""")

        private fun extractErrorLines(middle: String, maxChars: Int): String {
            val keywords = listOf("error", "exception", "traceback", "failed", "warning")
            val matches = middle.lineSequence()
                .filter { line ->
                    val lower = line.lowercase()
                    keywords.any { it in lower } || TRACEBACK_FILE_LINE.containsMatchIn(line)
                }
                .toList()
            if (matches.isEmpty()) return ""
            val joined = matches.joinToString("\n")
            return PromptFormat.clamp(joined, maxChars).first
        }
    }
}
