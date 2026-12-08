package dev.nanochat.appfunctions

import dev.nanochat.ai.NanoException
import dev.nanochat.ai.PromptFormat
import kotlinx.coroutines.CancellationException

/** Raw conversation item supplied to [NanoChatAppFunctionDelegate]. */
data class ConversationSource(
    val conversationId: Long,
    val title: String,
    val preview: String,
    val updatedAt: Long,
)

/** Raw saved mini-app item supplied to [NanoChatAppFunctionDelegate]. */
data class SavedMiniAppSource(
    val id: String,
    val title: String,
    val updatedAt: Long,
)

/** Raw offline Wikipedia search hit supplied to [NanoChatAppFunctionDelegate]. */
data class WikiHitSource(
    val title: String,
    val snippet: String,
)

/** Raw offline Wikipedia article slice supplied to [NanoChatAppFunctionDelegate]. */
data class WikiArticleSource(
    val title: String,
    val content: String,
    val hasMore: Boolean = false,
)

/**
 * Pure Kotlin business logic for NanoChat AppFunctions.
 *
 * Enforces the biometric lock privacy gate on private user data and model chat while keeping
 * offline Wikipedia lookups available, clamps limits/payload sizes, validates blank inputs, and
 * converts unexpected failures into structured responses instead of throwing across Binder IPC.
 */
class NanoChatAppFunctionDelegate(
    private val isBiometricLockEnabled: suspend () -> Boolean,
    private val queryConversations: suspend (query: String, limit: Int) -> List<ConversationSource>,
    private val querySavedMiniApps: suspend (limit: Int) -> List<SavedMiniAppSource>,
    private val ensureWikiAvailable: suspend () -> Boolean,
    private val searchWiki: suspend (query: String, limit: Int) -> List<WikiHitSource>,
    private val readWikiArticle: suspend (title: String, maxChars: Int) -> WikiArticleSource?,
    private val generateReply: suspend (prompt: String) -> String,
) {
    suspend fun searchConversations(query: String, limit: Int = DEFAULT_SEARCH_LIMIT): ConversationSearchResponse {
        when (val lock = checkLockState()) {
            is LockCheck.Locked -> return ConversationSearchResponse(
                locked = true,
                matches = emptyList(),
                message = LOCKED_MESSAGE,
            )
            is LockCheck.Error -> return ConversationSearchResponse(
                locked = false,
                matches = emptyList(),
                message = lock.message,
            )
            LockCheck.Unlocked -> Unit
        }

        val clampedLimit = limit.coerceIn(MIN_LIMIT, MAX_LIMIT)
        val cleanQuery = query.trim()

        return try {
            val matches = queryConversations(cleanQuery, clampedLimit)
                .take(clampedLimit)
                .map { item ->
                    ConversationMatch(
                        conversationId = item.conversationId,
                        title = item.title.trim().ifEmpty { DEFAULT_CONVERSATION_TITLE },
                        preview = clampText(item.preview, MAX_PREVIEW_CHARS),
                        updatedAt = item.updatedAt,
                    )
                }
            val message = when {
                matches.isEmpty() && cleanQuery.isEmpty() -> "No saved conversations found."
                matches.isEmpty() -> "No conversations matched \"$cleanQuery\"."
                cleanQuery.isEmpty() -> "Listed ${matches.size} recent conversation(s)."
                else -> "Found ${matches.size} matching conversation(s)."
            }
            ConversationSearchResponse(
                locked = false,
                matches = matches,
                message = message,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ConversationSearchResponse(
                locked = false,
                matches = emptyList(),
                message = e.message?.takeIf { it.isNotBlank() } ?: "Failed to search conversations.",
            )
        }
    }

    suspend fun listSavedMiniApps(limit: Int = MAX_LIMIT): SavedMiniAppListResponse {
        when (val lock = checkLockState()) {
            is LockCheck.Locked -> return SavedMiniAppListResponse(
                locked = true,
                apps = emptyList(),
                message = LOCKED_MESSAGE,
            )
            is LockCheck.Error -> return SavedMiniAppListResponse(
                locked = false,
                apps = emptyList(),
                message = lock.message,
            )
            LockCheck.Unlocked -> Unit
        }

        val clampedLimit = limit.coerceIn(MIN_LIMIT, MAX_LIMIT)

        return try {
            val apps = querySavedMiniApps(clampedLimit)
                .take(clampedLimit)
                .map { item ->
                    SavedMiniAppSummary(
                        id = item.id.trim(),
                        title = item.title.trim().ifEmpty { DEFAULT_MINI_APP_TITLE },
                        updatedAt = item.updatedAt,
                    )
                }
            val message = if (apps.isEmpty()) {
                "No saved mini-apps found."
            } else {
                "Listed ${apps.size} saved mini-app(s)."
            }
            SavedMiniAppListResponse(
                locked = false,
                apps = apps,
                message = message,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SavedMiniAppListResponse(
                locked = false,
                apps = emptyList(),
                message = e.message?.takeIf { it.isNotBlank() } ?: "Failed to list saved mini-apps.",
            )
        }
    }

    suspend fun searchOfflineWiki(query: String, limit: Int = DEFAULT_SEARCH_LIMIT): WikiSearchResponse {
        val clampedLimit = limit.coerceIn(MIN_LIMIT, MAX_LIMIT)
        val cleanQuery = query.trim()

        return try {
            val available = ensureWikiAvailable()
            if (cleanQuery.isEmpty()) {
                return WikiSearchResponse(
                    available = available,
                    matches = emptyList(),
                    message = "Please provide a non-empty search query for offline Wikipedia.",
                )
            }
            if (!available) {
                return WikiSearchResponse(
                    available = false,
                    matches = emptyList(),
                    message = WIKI_UNAVAILABLE_MESSAGE,
                )
            }
            val matches = searchWiki(cleanQuery, clampedLimit)
                .take(clampedLimit)
                .map { hit ->
                    WikiMatch(
                        title = hit.title.trim(),
                        snippet = clampText(hit.snippet, MAX_SNIPPET_CHARS),
                    )
                }
            val message = if (matches.isEmpty()) {
                "No offline Wikipedia articles matched \"$cleanQuery\"."
            } else {
                "Found ${matches.size} offline Wikipedia article(s)."
            }
            WikiSearchResponse(
                available = true,
                matches = matches,
                message = message,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WikiSearchResponse(
                available = false,
                matches = emptyList(),
                message = e.message?.takeIf { it.isNotBlank() } ?: "Offline Wikipedia search failed.",
            )
        }
    }

    suspend fun readOfflineWikiArticle(title: String): WikiArticleResponse {
        val cleanTitle = title.trim()

        return try {
            val available = ensureWikiAvailable()
            if (cleanTitle.isEmpty()) {
                return WikiArticleResponse(
                    available = available,
                    found = false,
                    title = "",
                    excerpt = "",
                    message = "Please provide a non-empty Wikipedia article title.",
                )
            }
            if (!available) {
                return WikiArticleResponse(
                    available = false,
                    found = false,
                    title = "",
                    excerpt = "",
                    message = WIKI_UNAVAILABLE_MESSAGE,
                )
            }
            val page = readWikiArticle(cleanTitle, MAX_EXCERPT_CHARS)
                ?: return WikiArticleResponse(
                    available = true,
                    found = false,
                    title = cleanTitle,
                    excerpt = "",
                    message = "Article \"$cleanTitle\" was not found in offline Wikipedia.",
                )
            val rawTrimmed = page.content.trim()
            val excerpt = clampText(rawTrimmed, MAX_EXCERPT_CHARS)
            val truncated = page.hasMore || rawTrimmed.length > MAX_EXCERPT_CHARS
            val message = if (truncated) {
                "Loaded excerpt for \"${page.title.trim()}\" (truncated)."
            } else {
                "Loaded excerpt for \"${page.title.trim()}\"."
            }
            WikiArticleResponse(
                available = true,
                found = true,
                title = page.title.trim(),
                excerpt = excerpt,
                message = message,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WikiArticleResponse(
                available = false,
                found = false,
                title = cleanTitle,
                excerpt = "",
                message = e.message?.takeIf { it.isNotBlank() } ?: "Failed to read offline Wikipedia article.",
            )
        }
    }

    suspend fun askNanoChat(prompt: String): AskNanoResponse {
        when (val lock = checkLockState()) {
            is LockCheck.Locked -> return AskNanoResponse(
                locked = true,
                success = false,
                reply = "",
                error = LOCKED_MESSAGE,
            )
            is LockCheck.Error -> return AskNanoResponse(
                locked = false,
                success = false,
                reply = "",
                error = lock.message,
            )
            LockCheck.Unlocked -> Unit
        }

        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) {
            return AskNanoResponse(
                locked = false,
                success = false,
                reply = "",
                error = "Please provide a non-empty prompt for NanoChat.",
            )
        }

        return try {
            val reply = clampText(generateReply(cleanPrompt), MAX_REPLY_CHARS)
            if (reply.isEmpty()) {
                AskNanoResponse(
                    locked = false,
                    success = false,
                    reply = "",
                    error = "NanoChat returned an empty reply.",
                )
            } else {
                AskNanoResponse(
                    locked = false,
                    success = true,
                    reply = reply,
                    error = "",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NanoException) {
            AskNanoResponse(
                locked = false,
                success = false,
                reply = "",
                error = e.message?.takeIf { it.isNotBlank() } ?: "NanoChat inference failed (${e.kind.name}).",
            )
        } catch (e: Exception) {
            AskNanoResponse(
                locked = false,
                success = false,
                reply = "",
                error = e.message?.takeIf { it.isNotBlank() } ?: "NanoChat inference failed.",
            )
        }
    }

    private sealed interface LockCheck {
        data object Unlocked : LockCheck
        data object Locked : LockCheck
        data class Error(val message: String) : LockCheck
    }

    private suspend fun checkLockState(): LockCheck =
        try {
            if (isBiometricLockEnabled()) LockCheck.Locked else LockCheck.Unlocked
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LockCheck.Error(e.message?.takeIf { it.isNotBlank() } ?: "Unable to verify NanoChat lock state.")
        }

    companion object {
        const val LOCKED_MESSAGE = "NanoChat is locked. Unlock NanoChat to access private data or chat."
        const val WIKI_UNAVAILABLE_MESSAGE =
            "Offline Wikipedia database is not installed. Import one in NanoChat Settings."
        const val MIN_LIMIT = 1
        const val MAX_LIMIT = 10
        const val DEFAULT_SEARCH_LIMIT = 5
        const val MAX_PREVIEW_CHARS = 240
        const val MAX_SNIPPET_CHARS = 300
        const val MAX_EXCERPT_CHARS = 2000
        const val MAX_REPLY_CHARS = 2500
        private const val DEFAULT_CONVERSATION_TITLE = "New chat"
        private const val DEFAULT_MINI_APP_TITLE = "Mini App"

        internal fun clampText(raw: String, maxChars: Int): String {
            val trimmed = raw.trim()
            if (trimmed.length <= maxChars) return trimmed
            if (maxChars <= 1) return trimmed.take(maxChars.coerceAtLeast(0))
            val (cut, _) = PromptFormat.clamp(trimmed, maxChars - 1)
            val cleanCut = cut.trimEnd()
            return if (cleanCut.isNotEmpty()) "$cleanCut…" else trimmed.take(maxChars - 1) + "…"
        }
    }
}
