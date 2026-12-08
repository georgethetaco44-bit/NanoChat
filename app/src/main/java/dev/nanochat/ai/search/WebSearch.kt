package dev.nanochat.ai.search

import dev.nanochat.ai.WebSource

/** A web search backend. [search] throws [SearchException] on failure. */
interface WebSearch {
    suspend fun search(query: String): List<WebSource>
}

class SearchException(val kind: Kind, message: String) : Exception(message) {
    /** AUTH and QUOTA are shown to the user; NETWORK is reported to the model so it can still answer. */
    enum class Kind { AUTH, QUOTA, NETWORK }
}
