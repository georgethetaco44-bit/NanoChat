package dev.nanochat.appfunctions

import android.annotation.SuppressLint
import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import dev.nanochat.ai.GenerationOptions
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.ai.wiki.WikiStatus
import dev.nanochat.container
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Android AppFunctions service exposing NanoChat search, mini-app listing, offline Wikipedia,
 * and single-turn on-device Q&A to platform-trusted assistants on Android 16+.
 */
@SuppressLint("NewApi")
@AppFunctionServiceEntryPoint(
    serviceName = "NanoChatAppFunctionService",
    appFunctionXmlFileName = "nanochat_app_functions",
)
abstract class NanoChatAppFunctionServiceBase : AppFunctionService() {

    private val delegate: NanoChatAppFunctionDelegate by lazy {
        val appContainer = applicationContext.container
        NanoChatAppFunctionDelegate(
            isBiometricLockEnabled = {
                withContext(Dispatchers.IO) {
                    appContainer.settings.current().biometricLockEnabled
                }
            },
            queryConversations = { cleanQuery, limit ->
                withContext(Dispatchers.IO) {
                    val flow = if (cleanQuery.isBlank()) {
                        appContainer.repo.conversations
                    } else {
                        appContainer.repo.search(cleanQuery)
                    }
                    flow.first().take(limit).map { entity ->
                        ConversationSource(
                            conversationId = entity.id,
                            title = entity.title,
                            preview = entity.preview,
                            updatedAt = entity.updatedAt,
                        )
                    }
                }
            },
            querySavedMiniApps = { limit ->
                withContext(Dispatchers.IO) {
                    appContainer.savedMiniApps.apps.value.take(limit).map { app ->
                        SavedMiniAppSource(
                            id = app.id,
                            title = app.title,
                            updatedAt = app.updatedAt,
                        )
                    }
                }
            },
            ensureWikiAvailable = {
                withContext(Dispatchers.IO) {
                    if (!appContainer.wiki.isAvailable && appContainer.wiki.status.value is WikiStatus.NotInstalled) {
                        appContainer.wiki.refresh()
                    }
                    appContainer.wiki.isAvailable
                }
            },
            searchWiki = { cleanQuery, limit ->
                withContext(Dispatchers.IO) {
                    appContainer.wiki.search(cleanQuery, limit).map { hit ->
                        WikiHitSource(
                            title = hit.title,
                            snippet = hit.snippet,
                        )
                    }
                }
            },
            readWikiArticle = { title, maxChars ->
                withContext(Dispatchers.IO) {
                    appContainer.wiki.readArticle(
                        title = title,
                        section = null,
                        offsetChars = 0,
                        maxChars = maxChars,
                    )?.let { page ->
                        WikiArticleSource(
                            title = page.title,
                            content = page.content,
                            hasMore = page.hasMore,
                        )
                    }
                }
            },
            generateReply = { cleanPrompt ->
                withContext(Dispatchers.IO) {
                    val s = appContainer.settings.current()
                    appContainer.engine.generateOnce(
                        history = listOf(Turn(Role.USER, cleanPrompt)),
                        options = GenerationOptions(
                            mode = NanoMode.FAST,
                            thinking = false,
                            maxOutputTokens = ASK_MAX_OUTPUT_TOKENS,
                        ),
                        preferPreview = s.preferPreview,
                    ).text
                }
            },
        )
    }

    /**
     * Search saved NanoChat conversations by keywords, or list recent conversations when query is blank.
     *
     * @param query Search keywords to match conversation titles, messages, or attachments; leave blank to list recent conversations
     * @param limit Maximum number of conversations to return (1 to 10, default 5)
     * @return Matching conversations, lock status, and status message
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun searchConversations(
        query: String,
        limit: Int = 5,
    ): ConversationSearchResponse = delegate.searchConversations(query = query, limit = limit)

    /**
     * List saved offline mini-apps in NanoChat ordered by most recently updated.
     *
     * @param limit Maximum number of saved mini-apps to return (1 to 10, default 10)
     * @return Saved mini-app summaries, lock status, and status message
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listSavedMiniApps(
        limit: Int = 10,
    ): SavedMiniAppListResponse = delegate.listSavedMiniApps(limit = limit)

    /**
     * Search the offline English Wikipedia knowledge base installed in NanoChat.
     *
     * @param query Keywords or topic to search in offline Wikipedia
     * @param limit Maximum number of matching articles to return (1 to 10, default 5)
     * @return Matching offline Wikipedia titles and snippets
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun searchOfflineWiki(
        query: String,
        limit: Int = 5,
    ): WikiSearchResponse = delegate.searchOfflineWiki(query = query, limit = limit)

    /**
     * Read the opening excerpt of an article from the offline English Wikipedia database in NanoChat.
     *
     * @param title Exact or approximate Wikipedia article title to read
     * @return Article availability, found flag, canonical title, and text excerpt
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun readOfflineWikiArticle(
        title: String,
    ): WikiArticleResponse = delegate.readOfflineWikiArticle(title = title)

    /**
     * Ask NanoChat a standalone question using on-device Gemini Nano inference.
     *
     * @param prompt Question or instruction to send to NanoChat
     * @return Generated reply or structured lock/error status
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun askNanoChat(
        prompt: String,
    ): AskNanoResponse = delegate.askNanoChat(prompt = prompt)

    private companion object {
        const val ASK_MAX_OUTPUT_TOKENS = 512
    }
}
