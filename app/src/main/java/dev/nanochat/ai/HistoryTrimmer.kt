package dev.nanochat.ai

/**
 * AICore is stateless and Nano's context window is small (~4K tokens), so every request
 * resends the conversation. This keeps the newest turns that fit in [budget].
 */
object HistoryTrimmer {
    /** Rough chars-per-token used to skip obviously-too-long prefixes without IPC calls. */
    private const val CHARS_PER_TOKEN = 3.5

    suspend fun trim(
        turns: List<Turn>,
        budget: Int,
        countTokens: suspend (List<Turn>) -> Int,
    ): List<Turn> {
        if (turns.isEmpty()) return turns
        var start = 0
        // Cheap pass: drop turns while the estimate is far over budget.
        while (start < turns.lastIndex && estimate(turns, start) > budget * 1.5) start++
        // Precise pass using the model's tokenizer.
        while (start < turns.lastIndex && countTokens(turns.subList(start, turns.size)) > budget) start++
        // History must start with a user turn.
        while (start < turns.lastIndex && turns[start].role != Role.USER) start++
        return turns.subList(start, turns.size)
    }

    private fun estimate(turns: List<Turn>, from: Int): Double {
        var chars = 0.0
        for (i in from until turns.size) chars += turns[i].text.length + turns[i].images.size * IMAGE_TOKENS * CHARS_PER_TOKEN
        return chars / CHARS_PER_TOKEN
    }
}
