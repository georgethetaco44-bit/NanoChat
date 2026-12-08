package dev.nanochat.data

import java.util.Locale

private val WHITESPACE = Regex("\\s+")

/**
 * Converts arbitrary user input into a safe SQLite FTS4 MATCH expression using prefix terms.
 * Strips all FTS4 syntax/punctuation (", *, -, +, (, ), :, ^, \, etc.) and lowercases tokens
 * so keywords like AND/OR/NOT/NEAR cannot trigger SQLiteException. Returns null if no tokens remain.
 */
internal fun buildFtsMatchQuery(raw: String): String? {
    val cleaned = buildString(raw.length) {
        for (ch in raw) {
            append(if (ch.isLetterOrDigit() || ch == '_') ch else ' ')
        }
    }
    val tokens = cleaned.trim()
        .split(WHITESPACE)
        .filter { it.isNotEmpty() }
        .map { "${it.lowercase(Locale.ROOT)}*" }
    return tokens.takeIf { it.isNotEmpty() }?.joinToString(" ")
}

/** Escapes \, %, _ (in that order) for SQLite `LIKE :likeQuery ESCAPE '\'` and wraps with `%`. */
internal fun escapeLikeQuery(raw: String): String {
    val escaped = raw
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
    return "%$escaped%"
}
