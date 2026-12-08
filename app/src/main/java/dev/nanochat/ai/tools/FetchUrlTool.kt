package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import dev.nanochat.ai.WebSource
import kotlinx.coroutines.CancellationException
import java.net.URI

/** Fetches and extracts readable text from a public HTTP/HTTPS webpage URL. */
class FetchUrlTool(
    private val fetcher: suspend (String) -> FetchedPage = WebPageFetcher::fetch,
) : NanoTool {

    override val declaration = FunctionDeclaration(
        NAME,
        "Fetch and read the text content of a specific public http or https webpage URL.",
        FunctionSchema(
            FunctionType.OBJECT,
            null,
            mapOf(
                "url" to FunctionSchema(
                    FunctionType.STRING,
                    "The full http:// or https:// URL to fetch and read",
                ),
            ),
            listOf("url"),
        ),
    )

    override val guidanceLine: String =
        "Call $NAME when the user shares a specific http/https URL or asks to read or summarize a webpage."

    override fun activityLabel(args: Map<String, FunctionArgValue>): String {
        val raw = args.stringArg("url")?.trim().orEmpty()
        val host = runCatching { URI(raw).host }.getOrNull()?.takeIf { it.isNotBlank() }
        return if (host != null) "Reading $host" else "Reading webpage"
    }

    override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
        val url = args.stringArg("url")?.trim()
        if (url.isNullOrEmpty()) {
            return ToolOutput(mapOf("error" to "Missing required parameter 'url'."))
        }
        return try {
            val page = fetcher(url)
            ToolOutput(
                result = mapOf(
                    "title" to page.title,
                    "url" to page.url,
                    "content" to page.content,
                ),
                sources = listOf(WebSource(title = page.title, url = page.url, snippet = page.content.take(SNIPPET_CHARS))),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolOutput(
                mapOf(
                    "error" to (e.message ?: "Failed to fetch URL."),
                    "url" to url,
                ),
            )
        }
    }

    companion object {
        const val NAME = "fetchUrl"
        private const val SNIPPET_CHARS = 300
    }
}
