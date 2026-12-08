package dev.nanochat.ai

/** Pure text helpers for building prompts. */
object PromptFormat {
    /** Same rough ratio HistoryTrimmer uses. */
    const val CHARS_PER_TOKEN = 3.5

    class Document(val name: String, val text: String, val truncated: Boolean)

    /** Characters of document text that fit in a prompt for a model whose cap is [historyCap] tokens. */
    fun documentCharBudget(historyCap: Int): Int = (historyCap * 0.6 * CHARS_PER_TOKEN).toInt()

    /** Cuts [text] to at most [maxChars], preferably at a line boundary. Returns the text and whether it was cut. */
    fun clamp(text: String, maxChars: Int): Pair<String, Boolean> {
        if (text.length <= maxChars) return text to false
        val cut = text.lastIndexOf('\n', maxChars)
        val end = if (cut > maxChars * 0.7) cut else maxChars
        return text.substring(0, end).trimEnd() to true
    }

    /**
     * Prefixes [userText] with the attached [docs]. [charBudget] is shared by all of them,
     * so the request still fits the model's window.
     */
    fun withDocuments(userText: String, docs: List<Document>, charBudget: Int): String {
        if (docs.isEmpty()) return userText
        val perDoc = (charBudget / docs.size).coerceAtLeast(500)
        val sb = StringBuilder()
        for (d in docs) {
            val (body, cut) = clamp(d.text, perDoc)
            sb.append("Attached file \"").append(d.name).append('"')
            if (cut || d.truncated) sb.append(" (truncated)")
            sb.append(":\n```\n").append(body).append("\n```\n\n")
        }
        sb.append(userText.ifBlank { "Summarize the attached file." })
        return sb.toString()
    }

    const val SEARCH_GUIDANCE =
        "You can call ${dev.nanochat.ai.search.SearchTool.NAME} for current events, news, weather, prices or anything you may not know. " +
            "Do not search for things you already know. Results are numbered; cite them like [1] when you use them."

    fun systemWithSearch(system: String?): String =
        if (system.isNullOrBlank()) SEARCH_GUIDANCE else system.trim() + "\n\n" + SEARCH_GUIDANCE

    /** Joins [system] (when non-blank) with distinct non-blank tool [guidanceLines]. */
    fun systemWithTools(system: String?, guidanceLines: List<String>): String {
        val guidance = guidanceLines
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")
        val cleanSystem = system?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            cleanSystem == null -> guidance
            guidance.isEmpty() -> cleanSystem
            else -> "$cleanSystem\n\n$guidance"
        }
    }

    private const val TOOL_MARKER = "<ctrl42>"
    private val TOOL_CALL_BLOCK = Regex("<ctrl42>.*?(?:<ctrl43>|$)", setOf(RegexOption.DOT_MATCHES_ALL))
    private val CTRL_TOKEN = Regex("<ctrl\\d+>")

    /** Strips ML Kit's raw tool-call markup from streamed text. Returns "" while it may still be a call. */
    fun visibleText(raw: String, isFinal: Boolean = false): String {
        if (raw.isEmpty()) return ""
        var s = TOOL_CALL_BLOCK.replace(raw, "")
        if (!isFinal) {
            val maxPrefix = minOf(TOOL_MARKER.length - 1, s.length)
            for (len in maxPrefix downTo 1) {
                if (s.endsWith(TOOL_MARKER.substring(0, len))) {
                    s = s.substring(0, s.length - len)
                    break
                }
            }
        }
        s = CTRL_TOKEN.replace(s, "")
        if (s != raw && s.isBlank()) return ""
        return s
    }
}
