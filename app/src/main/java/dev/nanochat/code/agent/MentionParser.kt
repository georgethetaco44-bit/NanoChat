package dev.nanochat.code.agent

import java.util.Locale

data class ParsedMention(
    val handle: String,
    val remainingPrompt: String,
)

/**
 * Pure-Kotlin parser for leading `@handle` subagent invocations and live autocomplete queries.
 */
object MentionParser {
    private val LEADING_MENTION_REGEX = Regex(
        """^\s*@([a-zA-Z][a-zA-Z0-9_-]{0,31})\b[\s:,-]*(.*)$""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )

    private val CURSOR_MENTION_REGEX = Regex(
        """(?:^|\s)@([a-zA-Z0-9_-]{0,32})$""",
    )

    /**
     * Parses a leading `@handle` mention when [text] starts with `@` (ignoring leading whitespace).
     * Returns `null` if [text] does not start with a valid `@handle` token.
     */
    fun parseLeadingMention(text: String): ParsedMention? {
        if (text.isBlank()) return null
        val match = LEADING_MENTION_REGEX.matchEntire(text) ?: return null
        val handle = match.groupValues[1].lowercase(Locale.ROOT)
        val remaining = match.groupValues[2].trim()
        return ParsedMention(
            handle = handle,
            remainingPrompt = remaining,
        )
    }

    /**
     * Extracts the active `@...` query fragment at the end of [text] for live autocomplete.
     *
     * Examples:
     * - `"@ex"` -> `"ex"`
     * - `"please check @rev"` -> `"rev"`
     * - `"@"` -> `""`
     * - `""` -> `null`
     * - `"email@example.com"` -> `null`
     */
    fun extractMentionQueryAtCursor(text: String): String? {
        if (text.isEmpty()) return null
        val match = CURSOR_MENTION_REGEX.find(text) ?: return null
        return match.groupValues[1].lowercase(Locale.ROOT)
    }
}
