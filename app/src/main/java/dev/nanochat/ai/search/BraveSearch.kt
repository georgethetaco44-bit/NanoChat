package dev.nanochat.ai.search

import dev.nanochat.ai.WebSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Brave Search API (https://api.search.brave.com). */
class BraveSearch(private val apiKey: String) : WebSearch {
    override suspend fun search(query: String): List<WebSource> = withContext(Dispatchers.IO) {
        val url = URL("$ENDPOINT?q=${URLEncoder.encode(query, "UTF-8")}&count=$COUNT&extra_snippets=true&safesearch=moderate")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Subscription-Token", apiKey)
        }
        try {
            when (val code = conn.responseCode) {
                200 -> parse(conn.inputStream.bufferedReader().use { it.readText() })
                401, 403, 422 -> throw SearchException(SearchException.Kind.AUTH, "Brave rejected the API key (HTTP $code). Check it in Settings.")
                429 -> throw SearchException(SearchException.Kind.QUOTA, "Brave search rate limit or monthly quota reached.")
                else -> throw SearchException(SearchException.Kind.NETWORK, "Search failed (HTTP $code).")
            }
        } catch (e: IOException) {
            throw SearchException(SearchException.Kind.NETWORK, "Couldn't reach the search service: ${e.message ?: "offline"}")
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val ENDPOINT = "https://api.search.brave.com/res/v1/web/search"
        private const val COUNT = 5

        private val HTML_TAG = Regex("<[^>]*>")
        private val NUMERIC_ENTITY = Regex("&#([xX][0-9a-fA-F]+|\\d+);")
        private val WHITESPACE = Regex("\\s+")

        /** Parses a Brave web-search response. */
        fun parse(json: String): List<WebSource> {
            val root = try {
                JSONObject(json)
            } catch (_: JSONException) {
                throw SearchException(SearchException.Kind.NETWORK, "Unexpected response from search service.")
            }
            val results = root.optJSONObject("web")?.optJSONArray("results") ?: return emptyList()
            return buildList {
                for (i in 0 until results.length()) {
                    val r = results.optJSONObject(i) ?: continue
                    val url = r.optString("url")
                    if (url.isBlank()) continue
                    val extras = r.optJSONArray("extra_snippets")
                    val snippet = buildList {
                        add(r.optString("description"))
                        if (extras != null) for (j in 0 until minOf(extras.length(), 2)) add(extras.optString(j))
                    }.map(::stripHtml).filter { it.isNotBlank() }.joinToString(" ")
                    add(WebSource(stripHtml(r.optString("title")).ifBlank { url }, url, snippet))
                }
            }
        }

        fun stripHtml(s: String): String {
            val noTags = HTML_TAG.replace(s, "")
            val decodedNumeric = NUMERIC_ENTITY.replace(noTags) { m ->
                val raw = m.groupValues[1]
                val cp = if (raw.startsWith('x') || raw.startsWith('X')) {
                    raw.substring(1).toIntOrNull(16)
                } else {
                    raw.toIntOrNull(10)
                }
                if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
            }
            return decodedNumeric
                .replace("&nbsp;", " ")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&")
                .replace(WHITESPACE, " ")
                .trim()
        }
    }
}
