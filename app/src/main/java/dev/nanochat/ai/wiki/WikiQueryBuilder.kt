package dev.nanochat.ai.wiki

import java.util.Locale

/** Planned FTS5 MATCH queries and extracted content keywords for a user search query. */
data class WikiQueryPlan(
    val strictAndQuery: String?,
    val contentAndQuery: String?,
    val relaxedOrQuery: String?,
    val titlePrefixQuery: String?,
    val keywords: List<String>,
)

/** Safe FTS5 query planner that strips operator syntax and handles stopword/OR fallbacks. */
object WikiQueryBuilder {
    private val QUOTED_PHRASE = Regex("\"([^\"]+)\"")
    private val WHITESPACE = Regex("\\s+")
    private const val MAX_OR_TOKENS = 10

    private val STOPWORDS = setOf(
        "a", "an", "and", "are", "as", "at", "be", "been", "being", "by", "can",
        "could", "did", "do", "does", "for", "from", "had", "has", "have", "he",
        "her", "hers", "him", "his", "how", "i", "if", "in", "into", "is", "it",
        "its", "may", "me", "might", "more", "most", "much", "must", "my", "no",
        "not", "of", "on", "or", "other", "our", "out", "over", "she", "should",
        "so", "some", "such", "than", "that", "the", "their", "them", "then",
        "there", "these", "they", "this", "those", "through", "to", "too", "under",
        "up", "very", "was", "we", "were", "what", "when", "where", "which", "who",
        "whom", "why", "will", "with", "would", "you", "your",
    )

    fun buildQueryPlan(rawQuery: String): WikiQueryPlan {
        val phrases = mutableListOf<List<String>>()
        val remainder = StringBuilder(rawQuery.length)
        var lastEnd = 0
        for (match in QUOTED_PHRASE.findAll(rawQuery)) {
            if (match.range.first > lastEnd) {
                remainder.append(rawQuery, lastEnd, match.range.first).append(' ')
            }
            val phraseTokens = tokenize(match.groupValues[1])
            if (phraseTokens.size >= 2) {
                phrases += phraseTokens
            } else if (phraseTokens.size == 1) {
                remainder.append(phraseTokens[0]).append(' ')
            }
            lastEnd = match.range.last + 1
        }
        if (lastEnd < rawQuery.length) {
            remainder.append(rawQuery, lastEnd, rawQuery.length)
        }

        val looseTokens = tokenize(remainder.toString())
        val allTerms = mutableListOf<String>()
        for (phrase in phrases) {
            allTerms += "\"${phrase.joinToString(" ")}\""
        }
        for (tok in looseTokens) {
            allTerms += "\"$tok\""
        }

        val strictAndQuery = allTerms.takeIf { it.isNotEmpty() }?.joinToString(" ")

        val contentTokens = (phrases.flatten() + looseTokens)
            .filter { it !in STOPWORDS }
            .distinct()

        val contentTerms = mutableListOf<String>()
        for (phrase in phrases) {
            contentTerms += "\"${phrase.joinToString(" ")}\""
        }
        for (tok in looseTokens) {
            if (tok !in STOPWORDS) {
                contentTerms += "\"$tok\""
            }
        }
        val contentAndQuery = contentTerms
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" ")
            ?.takeIf { it != strictAndQuery }

        val relaxedOrQuery = contentTokens
            .take(MAX_OR_TOKENS)
            .takeIf { it.size >= 2 }
            ?.joinToString(" OR ") { "\"$it\"" }

        val titleTokens = (contentTokens.ifEmpty { looseTokens }).distinct().take(MAX_OR_TOKENS)
        val titlePrefixQuery = titleTokens
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" ", prefix = "title : (", postfix = ")") { "\"$it\"" }

        val keywords = if (contentTokens.isNotEmpty()) contentTokens else looseTokens.distinct()

        return WikiQueryPlan(
            strictAndQuery = strictAndQuery,
            contentAndQuery = contentAndQuery,
            relaxedOrQuery = relaxedOrQuery,
            titlePrefixQuery = titlePrefixQuery,
            keywords = keywords,
        )
    }

    internal fun tokenize(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                append(if (ch.isLetterOrDigit()) ch.lowercaseChar() else ' ')
            }
        }
        return cleaned.trim()
            .split(WHITESPACE)
            .filter { it.isNotEmpty() }
            .map { it.lowercase(Locale.ROOT) }
    }
}
