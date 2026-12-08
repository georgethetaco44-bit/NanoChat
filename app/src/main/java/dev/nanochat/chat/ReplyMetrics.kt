package dev.nanochat.chat

import dev.nanochat.ai.PromptFormat
import java.util.Locale

private const val MIN_ELAPSED_MS = 150L
private const val MIN_TOTAL_CHARS = 12

/**
 * Formats an approximate generation throughput badge (e.g. `"28.4 tok/s"`) from visible reply
 * text, optional thinking text, and elapsed generation time, or `null` for too-short samples.
 */
fun formatTokensPerSecond(text: String, thoughts: String?, elapsedMs: Long?): String? {
    if (elapsedMs == null || elapsedMs < MIN_ELAPSED_MS) return null
    val totalChars = text.trim().length + (thoughts?.trim()?.length ?: 0)
    if (totalChars < MIN_TOTAL_CHARS) return null

    val estTokens = totalChars / PromptFormat.CHARS_PER_TOKEN
    val tokPerSec = estTokens / (elapsedMs / 1000.0)
    return "%.1f tok/s".format(Locale.US, tokPerSec)
}
