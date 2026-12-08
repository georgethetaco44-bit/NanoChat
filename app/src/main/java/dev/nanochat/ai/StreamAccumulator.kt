package dev.nanochat.ai

/**
 * Builds the reply from AICore's streamed chunks. Observed on Pixel 11 Pro (nano-v4, genai-prompt beta5):
 * - text and thoughtProcess chunks are deltas;
 * - the first thought chunk starts with a raw "thought" marker token;
 * - the final chunk (finishReason set) repeats the whole thought text as an aggregate.
 */
class StreamAccumulator {
    private val text = StringBuilder()
    private val thoughts = StringBuilder()

    fun add(textPiece: String, thoughtPiece: String, isFinal: Boolean) {
        if (textPiece.isNotEmpty()) text.append(textPiece)
        mergeThought(thoughtPiece, isFinal)
    }

    val currentText: String get() = text.toString()
    val currentThoughts: String get() = thoughts.toString().replaceFirst(MARKER, "")

    private fun mergeThought(piece: String, isFinal: Boolean) {
        if (piece.isEmpty()) return
        val current = currentThoughts
        val cleanPiece = piece.replaceFirst(MARKER, "")
        // A final thought chunk that repeats or extends everything so far is an aggregate, not a delta.
        if (isFinal && current.isNotEmpty() && (
                cleanPiece.trim() == current.trim() ||
                (current.trim().isNotEmpty() && cleanPiece.trimStart().startsWith(current.trim())) ||
                (current.length >= 16 && cleanPiece.length >= current.length * 0.8)
            )
        ) {
            thoughts.setLength(0)
        }
        thoughts.append(piece)
    }

    private companion object {
        val MARKER = Regex("^\\s*thought\\b\\s*")
    }
}
