package dev.nanochat.data

import dev.nanochat.ai.WebSource
import org.json.JSONArray
import org.json.JSONObject

/** Web sources are stored on the reply message as a JSON array. */
object SourcesJson {
    fun encode(sources: List<WebSource>): String? =
        if (sources.isEmpty()) null
        else JSONArray(sources.map { JSONObject().put("t", it.title).put("u", it.url) }).toString()

    fun decode(json: String?): List<WebSource> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val a = JSONArray(json)
            (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let { o -> WebSource(o.optString("t"), o.optString("u")) } }
        }.getOrDefault(emptyList())
    }
}
