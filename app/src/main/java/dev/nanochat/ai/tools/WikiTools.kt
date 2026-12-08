package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.wiki.WikiSearchEngine
import kotlinx.coroutines.CancellationException

/** Searches the offline English Wikipedia SQLite FTS5 knowledge base via native tool calling. */
class WikiSearchTool(
    private val wiki: WikiSearchEngine,
) : NanoTool {

    override val declaration = FunctionDeclaration(
        NAME,
        "Search the offline English Wikipedia encyclopedia by keywords or topic. Returns matching article titles, snippets, and section headings.",
        FunctionSchema(
            FunctionType.OBJECT,
            null,
            mapOf(
                "query" to FunctionSchema(
                    FunctionType.STRING,
                    "Search keywords, topic, or entity name to look up in Wikipedia",
                ),
                "limit" to FunctionSchema(
                    FunctionType.INTEGER,
                    "Optional maximum number of results to return (1 to 8, default 5)",
                ),
            ),
            listOf("query"),
        ),
    )

    override val guidanceLine: String =
        "Call $NAME to search the offline English Wikipedia encyclopedia for factual, historical, scientific, biographical, or geographic questions. Results are numbered; cite them like [1]."

    override fun activityLabel(args: Map<String, FunctionArgValue>): String {
        val q = args.stringArg("query")?.trim().orEmpty()
        return if (q.isNotEmpty()) "Searching offline Wikipedia for \u201c$q\u201d" else "Searching offline Wikipedia"
    }

    override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
        val q = args.stringArg("query")?.trim().orEmpty()
        if (q.isEmpty()) {
            return ToolOutput(mapOf("error" to "Missing required parameter 'query'."))
        }
        val limit = (args.intArg("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        return try {
            val hits = wiki.search(q, limit)
            if (hits.isEmpty()) {
                return ToolOutput(
                    result = mapOf(
                        "results" to emptyList<Any>(),
                        "note" to "No matching articles found in the offline Wikipedia database.",
                    ),
                    searchQuery = q,
                )
            }
            val resultItems = hits.mapIndexed { index, hit ->
                buildMap<String, Any> {
                    put("title", "[${index + 1}] ${hit.title}")
                    put("article_title", hit.title)
                    put("url", hit.url)
                    put("snippet", hit.snippet)
                    put("sections", hit.sections.take(MAX_SECTIONS_IN_HIT))
                    put("word_count", hit.wordCount)
                    hit.matchedRedirect?.let { put("matched_redirect", it) }
                }
            }
            val sources = hits.map { hit ->
                WebSource(title = hit.title, url = hit.url, snippet = hit.snippet)
            }
            ToolOutput(
                result = mapOf("results" to resultItems),
                sources = sources,
                searchQuery = q,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolOutput(
                result = mapOf("error" to (e.message ?: "Offline Wikipedia search failed.")),
                searchQuery = q,
            )
        }
    }

    companion object {
        const val NAME = "searchWikipedia"
        const val DEFAULT_LIMIT = 5
        const val MAX_LIMIT = 8
        private const val MAX_SECTIONS_IN_HIT = 10
    }
}

/** Reads the full text or a specific section of an offline Wikipedia article. */
class WikiReadArticleTool(
    private val wiki: WikiSearchEngine,
    private val maxChars: Int = FULL_MAX_CHARS,
) : NanoTool {

    override val declaration = FunctionDeclaration(
        NAME,
        "Read the full text, lead summary, or a specific section of an offline English Wikipedia article by title.",
        FunctionSchema(
            FunctionType.OBJECT,
            null,
            mapOf(
                "title" to FunctionSchema(
                    FunctionType.STRING,
                    "Exact or approximate Wikipedia article title to read",
                ),
                "section" to FunctionSchema(
                    FunctionType.STRING,
                    "Optional section heading to read (e.g. 'lead', 'History', 'Early life'). Omit to read from the beginning.",
                ),
                "offset" to FunctionSchema(
                    FunctionType.INTEGER,
                    "Optional character offset to continue reading a long article when has_more is true",
                ),
            ),
            listOf("title"),
        ),
    )

    override val guidanceLine: String =
        "Call $NAME to read the full text or a specific section of an offline Wikipedia article after finding it with ${WikiSearchTool.NAME} (or when you know the exact title)."

    override fun activityLabel(args: Map<String, FunctionArgValue>): String {
        val title = args.stringArg("title")?.trim().orEmpty()
        val section = args.stringArg("section")?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            title.isNotEmpty() && section != null -> "Reading Wikipedia: $title ($section)"
            title.isNotEmpty() -> "Reading Wikipedia: $title"
            else -> "Reading Wikipedia article"
        }
    }

    override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
        val title = args.stringArg("title")?.trim().orEmpty()
        if (title.isEmpty()) {
            return ToolOutput(mapOf("error" to "Missing required parameter 'title'."))
        }
        val section = args.stringArg("section")?.trim()?.takeIf { it.isNotEmpty() }
        val offset = (args.intArg("offset") ?: 0).coerceAtLeast(0)

        return try {
            val page = wiki.readArticle(
                title = title,
                section = section,
                offsetChars = offset,
                maxChars = maxChars,
            )
            if (page == null) {
                val suggestions = wiki.search(title, limit = 3).map { it.title }
                return ToolOutput(
                    result = buildMap {
                        put("error", "Article '$title' was not found in the offline Wikipedia database.")
                        if (suggestions.isNotEmpty()) {
                            put("suggestions", suggestions)
                        }
                    },
                )
            }
            if (!page.sectionFound) {
                return ToolOutput(
                    result = mapOf(
                        "error" to "Section '${section ?: page.section}' was not found in '${page.title}'.",
                        "title" to page.title,
                        "available_sections" to page.sections,
                    ),
                )
            }

            val resultMap = buildMap<String, Any> {
                put("title", page.title)
                put("url", page.url)
                put("section", page.section)
                put("available_sections", page.sections)
                put("content", page.content)
                put("has_more", page.hasMore)
                page.nextOffset?.let { put("next_offset", it) }
                put("word_count", page.wordCount)
                page.resolvedFromRedirect?.let { put("resolved_from", it) }
            }
            ToolOutput(
                result = resultMap,
                sources = listOf(
                    WebSource(
                        title = page.title,
                        url = page.url,
                        snippet = page.content.take(SNIPPET_CHARS),
                    ),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolOutput(
                result = mapOf(
                    "error" to (e.message ?: "Failed to read Wikipedia article."),
                    "title" to title,
                ),
            )
        }
    }

    companion object {
        const val NAME = "readWikipediaArticle"
        const val FAST_MAX_CHARS = 4_500
        const val FULL_MAX_CHARS = 10_000
        private const val SNIPPET_CHARS = 300
    }
}
