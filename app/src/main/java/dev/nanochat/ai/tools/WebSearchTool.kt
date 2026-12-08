package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import dev.nanochat.ai.NanoException
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.search.SearchException
import dev.nanochat.ai.search.SearchTool
import dev.nanochat.ai.search.WebSearch

/** Adapts [WebSearch] (e.g. Brave Search) to [NanoTool] using [SearchTool.declaration]. */
class WebSearchTool(
    private val search: WebSearch,
) : NanoTool {

    override val declaration: FunctionDeclaration = SearchTool.declaration

    override val guidanceLine: String = PromptFormat.SEARCH_GUIDANCE

    override fun activityLabel(args: Map<String, FunctionArgValue>): String {
        val q = args.stringArg("query")?.trim().orEmpty()
        return if (q.isNotEmpty()) "Searching the web for \u201c$q\u201d" else "Searching the web"
    }

    override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
        val q = args.stringArg("query")?.trim().orEmpty()
        return try {
            if (q.isEmpty()) throw SearchException(SearchException.Kind.NETWORK, "Empty search query.")
            val found = search.search(q).distinctBy { it.url }
            val result: Map<String, Any> = if (found.isEmpty()) {
                mapOf("results" to emptyList<Any>(), "note" to "No results found.")
            } else {
                mapOf(
                    "results" to found.mapIndexed { index, r ->
                        mapOf(
                            "title" to "[${index + 1}] ${r.title}",
                            "url" to r.url,
                            "snippet" to r.snippet.take(SNIPPET_CHARS),
                        )
                    },
                )
            }
            ToolOutput(
                result = result,
                sources = found,
                searchQuery = q,
            )
        } catch (e: SearchException) {
            if (e.kind != SearchException.Kind.NETWORK) {
                throw NanoException(NanoException.Kind.SEARCH, e.message.orEmpty(), e)
            }
            ToolOutput(
                result = mapOf("error" to "${e.message} Tell the user search is unavailable, then answer from your own knowledge."),
                searchQuery = q.ifEmpty { null },
            )
        }
    }

    companion object {
        const val SNIPPET_CHARS = 450
    }
}
