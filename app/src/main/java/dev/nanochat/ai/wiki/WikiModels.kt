package dev.nanochat.ai.wiki

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

private val COLLAPSE_WHITESPACE = Regex("\\s+")

/** Metadata read from an installed offline Wikipedia SQLite database. */
data class WikiDbInfo(
    val fileName: String,
    val fileSizeBytes: Long,
    val schemaVersion: Int,
    val articleCount: Long,
    val redirectCount: Long,
    val builtAt: String,
    val sourceDump: String,
    val ftsDetail: String,
)

/** A search result hit returned by [WikiSearchEngine.search]. */
data class WikiSearchHit(
    val articleId: Long,
    val title: String,
    val url: String,
    val snippet: String,
    val sections: List<String>,
    val wordCount: Int,
    val popularity: Double,
    val score: Double,
    val matchedRedirect: String? = null,
)

/** An article slice returned by [WikiSearchEngine.readArticle]. */
data class WikiArticlePage(
    val title: String,
    val url: String,
    val section: String,
    val sectionFound: Boolean,
    val sections: List<String>,
    val content: String,
    val totalChars: Int,
    val offsetChars: Int,
    val hasMore: Boolean,
    val nextOffset: Int?,
    val wordCount: Int,
    val resolvedFromRedirect: String? = null,
)

/** Installation state of the offline Wikipedia database. */
sealed interface WikiStatus {
    data object NotInstalled : WikiStatus
    data class Importing(val bytesCopied: Long, val totalBytes: Long) : WikiStatus
    data class Ready(val info: WikiDbInfo) : WikiStatus
    data class Invalid(val message: String) : WikiStatus
}

/** Contract for querying and reading an offline Wikipedia knowledge base. */
interface WikiSearchEngine {
    val isAvailable: Boolean
    suspend fun search(query: String, limit: Int = 5): List<WikiSearchHit>
    suspend fun readArticle(
        title: String,
        section: String? = null,
        offsetChars: Int = 0,
        maxChars: Int = 8_000,
    ): WikiArticlePage?
}

/** Builds a canonical English Wikipedia URL for [title]. */
fun wikiArticleUrl(title: String): String {
    val underscored = title.trim().replace(' ', '_')
    val encoded = URLEncoder.encode(underscored, StandardCharsets.UTF_8.name())
        .replace("%2F", "/")
    return "https://en.wikipedia.org/wiki/$encoded"
}

/** Normalizes an article or redirect title for exact index lookup. */
fun normalizeWikiTitle(raw: String): String =
    raw.trim()
        .replace('_', ' ')
        .replace(COLLAPSE_WHITESPACE, " ")
        .lowercase(Locale.ROOT)
