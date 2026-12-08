package dev.nanochat.appfunctions

import dev.nanochat.ai.NanoException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NanoChatAppFunctionDelegateTest {

    private fun createDelegate(
        biometricLocked: Boolean = false,
        onBiometricCheck: () -> Boolean = { biometricLocked },
        queryConversations: suspend (String, Int) -> List<ConversationSource> = { _, _ -> emptyList() },
        querySavedMiniApps: suspend (Int) -> List<SavedMiniAppSource> = { emptyList() },
        ensureWikiAvailable: suspend () -> Boolean = { true },
        searchWiki: suspend (String, Int) -> List<WikiHitSource> = { _, _ -> emptyList() },
        readWikiArticle: suspend (String, Int) -> WikiArticleSource? = { _, _ -> null },
        generateReply: suspend (String) -> String = { "ok" },
    ): NanoChatAppFunctionDelegate = NanoChatAppFunctionDelegate(
        isBiometricLockEnabled = { onBiometricCheck() },
        queryConversations = queryConversations,
        querySavedMiniApps = querySavedMiniApps,
        ensureWikiAvailable = ensureWikiAvailable,
        searchWiki = searchWiki,
        readWikiArticle = readWikiArticle,
        generateReply = generateReply,
    )

    @Test
    fun biometricLockBlocksPrivateToolsAndInferenceWithoutCallingBackends() = runTest {
        var conversationsQueried = false
        var miniAppsQueried = false
        var llmCalled = false
        var wikiSearched = false
        var wikiRead = false

        val delegate = createDelegate(
            biometricLocked = true,
            queryConversations = { _, _ ->
                conversationsQueried = true
                listOf(ConversationSource(1L, "Secret", "Private text", 100L))
            },
            querySavedMiniApps = {
                miniAppsQueried = true
                listOf(SavedMiniAppSource("app-1", "Budget", 200L))
            },
            searchWiki = { _, _ ->
                wikiSearched = true
                listOf(WikiHitSource("Kotlin", "Statically typed language."))
            },
            readWikiArticle = { _, _ ->
                wikiRead = true
                WikiArticleSource("Kotlin", "Kotlin is a cross-platform language.")
            },
            generateReply = {
                llmCalled = true
                "Should not run"
            },
        )

        val convResp = delegate.searchConversations("secret", 5)
        assertTrue(convResp.locked)
        assertTrue(convResp.matches.isEmpty())
        assertEquals(NanoChatAppFunctionDelegate.LOCKED_MESSAGE, convResp.message)
        assertFalse(conversationsQueried)

        val appsResp = delegate.listSavedMiniApps(10)
        assertTrue(appsResp.locked)
        assertTrue(appsResp.apps.isEmpty())
        assertEquals(NanoChatAppFunctionDelegate.LOCKED_MESSAGE, appsResp.message)
        assertFalse(miniAppsQueried)

        val askResp = delegate.askNanoChat("Tell me a secret")
        assertTrue(askResp.locked)
        assertFalse(askResp.success)
        assertEquals("", askResp.reply)
        assertEquals(NanoChatAppFunctionDelegate.LOCKED_MESSAGE, askResp.error)
        assertFalse(llmCalled)

        // Public offline Wikipedia remains accessible while private chats are locked.
        val wikiSearchResp = delegate.searchOfflineWiki("Kotlin", 5)
        assertTrue(wikiSearchResp.available)
        assertEquals(1, wikiSearchResp.matches.size)
        assertEquals("Kotlin", wikiSearchResp.matches.single().title)
        assertTrue(wikiSearched)

        val wikiArticleResp = delegate.readOfflineWikiArticle("Kotlin")
        assertTrue(wikiArticleResp.available)
        assertTrue(wikiArticleResp.found)
        assertEquals("Kotlin", wikiArticleResp.title)
        assertTrue(wikiRead)
    }

    @Test
    fun searchConversationsClampsLimitsHandlesBlankQueryAndTruncatesPreview() = runTest {
        val observedQueries = mutableListOf<Pair<String, Int>>()
        val longPreview = "Preview word ".repeat(30) // > 240 chars
        val sampleItems = (1..12).map { idx ->
            ConversationSource(
                conversationId = idx.toLong(),
                title = if (idx == 1) "  First Chat  " else "Chat $idx",
                preview = if (idx == 1) longPreview else "Short preview $idx",
                updatedAt = 1_000L + idx,
            )
        }
        val delegate = createDelegate(
            queryConversations = { query, limit ->
                observedQueries += query to limit
                sampleItems
            },
        )

        // Blank query lists recent conversations and clamps low limit to 1.
        val recentOne = delegate.searchConversations("   ", limit = -3)
        assertFalse(recentOne.locked)
        assertEquals("" to 1, observedQueries.last())
        assertEquals(1, recentOne.matches.size)
        assertEquals("First Chat", recentOne.matches.single().title)
        assertTrue(recentOne.matches.single().preview.length <= NanoChatAppFunctionDelegate.MAX_PREVIEW_CHARS)
        assertTrue(recentOne.matches.single().preview.endsWith("…"))

        // High limit is clamped to 10 even if backend returns 12.
        val clampedHigh = delegate.searchConversations("  kotlin  ", limit = 42)
        assertFalse(clampedHigh.locked)
        assertEquals("kotlin" to 10, observedQueries.last())
        assertEquals(10, clampedHigh.matches.size)
    }

    @Test
    fun searchConversationsHandlesEmptyAndExceptionsCleanly() = runTest {
        val emptyDelegate = createDelegate(queryConversations = { _, _ -> emptyList() })
        val emptyResp = emptyDelegate.searchConversations("missing", 5)
        assertFalse(emptyResp.locked)
        assertTrue(emptyResp.matches.isEmpty())
        assertTrue(emptyResp.message.contains("missing"))

        val errorDelegate = createDelegate(
            queryConversations = { _, _ -> throw IllegalStateException("DB read error") },
        )
        val errResp = errorDelegate.searchConversations("kotlin", 5)
        assertFalse(errResp.locked)
        assertTrue(errResp.matches.isEmpty())
        assertEquals("DB read error", errResp.message)
    }

    @Test
    fun listSavedMiniAppsClampsLimitEnforcesMaxAndHandlesErrors() = runTest {
        val recordedLimits = mutableListOf<Int>()
        val items = (1..15).map { idx ->
            SavedMiniAppSource(id = "id-$idx", title = "  App $idx  ", updatedAt = 500L + idx)
        }
        val delegate = createDelegate(
            querySavedMiniApps = { limit ->
                recordedLimits += limit
                items
            },
        )

        val low = delegate.listSavedMiniApps(limit = 0)
        assertFalse(low.locked)
        assertEquals(1, recordedLimits.last())
        assertEquals(1, low.apps.size)
        assertEquals("App 1", low.apps.single().title)

        val high = delegate.listSavedMiniApps(limit = 99)
        assertFalse(high.locked)
        assertEquals(10, recordedLimits.last())
        assertEquals(10, high.apps.size)

        val emptyResp = createDelegate(querySavedMiniApps = { emptyList() }).listSavedMiniApps(5)
        assertFalse(emptyResp.locked)
        assertTrue(emptyResp.apps.isEmpty())
        assertTrue(emptyResp.message.contains("No saved mini-apps"))

        val errorResp = createDelegate(
            querySavedMiniApps = { throw RuntimeException("Corrupt store") },
        ).listSavedMiniApps(5)
        assertFalse(errorResp.locked)
        assertTrue(errorResp.apps.isEmpty())
        assertEquals("Corrupt store", errorResp.message)
    }

    @Test
    fun searchOfflineWikiValidatesBlankHandlesUnavailableClampsLimitAndTruncatesSnippet() = runTest {
        var searchCalls = 0
        val longSnippet = "Wikipedia snippet sentence. ".repeat(20) // > 300 chars
        val recorded = mutableListOf<Pair<String, Int>>()

        val availableDelegate = createDelegate(
            ensureWikiAvailable = { true },
            searchWiki = { query, limit ->
                searchCalls++
                recorded += query to limit
                (1..12).map { i ->
                    WikiHitSource("Article $i", if (i == 1) longSnippet else "Brief snippet $i")
                }
            },
        )

        val blankResp = availableDelegate.searchOfflineWiki("   ", 5)
        assertTrue(blankResp.available)
        assertTrue(blankResp.matches.isEmpty())
        assertTrue(blankResp.message.contains("non-empty", ignoreCase = true))
        assertEquals(0, searchCalls)

        val lowResp = availableDelegate.searchOfflineWiki("  transistor ", limit = 0)
        assertTrue(lowResp.available)
        assertEquals("transistor" to 1, recorded.last())
        assertEquals(1, lowResp.matches.size)
        assertTrue(lowResp.matches.single().snippet.length <= NanoChatAppFunctionDelegate.MAX_SNIPPET_CHARS)
        assertTrue(lowResp.matches.single().snippet.endsWith("…"))

        val highResp = availableDelegate.searchOfflineWiki("transistor", limit = 25)
        assertEquals("transistor" to 10, recorded.last())
        assertEquals(10, highResp.matches.size)

        val unavailableDelegate = createDelegate(
            ensureWikiAvailable = { false },
            searchWiki = { _, _ -> error("Should not query unavailable DB") },
        )
        val unavailableResp = unavailableDelegate.searchOfflineWiki("transistor", 5)
        assertFalse(unavailableResp.available)
        assertTrue(unavailableResp.matches.isEmpty())
        assertEquals(NanoChatAppFunctionDelegate.WIKI_UNAVAILABLE_MESSAGE, unavailableResp.message)

        val throwingDelegate = createDelegate(
            ensureWikiAvailable = { true },
            searchWiki = { _, _ -> throw IllegalStateException("SQLite I/O failure") },
        )
        val errResp = throwingDelegate.searchOfflineWiki("transistor", 5)
        assertFalse(errResp.available)
        assertTrue(errResp.matches.isEmpty())
        assertEquals("SQLite I/O failure", errResp.message)
    }

    @Test
    fun readOfflineWikiArticleValidatesBlankHandlesMissingUnavailableTruncatesAndHandlesErrors() = runTest {
        var readCalls = 0
        var lastMaxChars: Int? = null
        val longContent = "Line of encyclopedia text.\n".repeat(120) // > 2000 chars

        val delegate = createDelegate(
            ensureWikiAvailable = { true },
            readWikiArticle = { title, maxChars ->
                readCalls++
                lastMaxChars = maxChars
                when (title) {
                    "Missing" -> null
                    "LongArticle" -> WikiArticleSource(title = "LongArticle", content = longContent, hasMore = true)
                    else -> WikiArticleSource(title = title, content = "Short article body.", hasMore = false)
                }
            },
        )

        val blank = delegate.readOfflineWikiArticle("   ")
        assertTrue(blank.available)
        assertFalse(blank.found)
        assertEquals("", blank.excerpt)
        assertTrue(blank.message.contains("non-empty", ignoreCase = true))
        assertEquals(0, readCalls)

        val missing = delegate.readOfflineWikiArticle("Missing")
        assertTrue(missing.available)
        assertFalse(missing.found)
        assertEquals("Missing", missing.title)
        assertEquals("", missing.excerpt)
        assertTrue(missing.message.contains("not found", ignoreCase = true))

        val longResp = delegate.readOfflineWikiArticle("  LongArticle  ")
        assertEquals(NanoChatAppFunctionDelegate.MAX_EXCERPT_CHARS, lastMaxChars)
        assertTrue(longResp.available)
        assertTrue(longResp.found)
        assertEquals("LongArticle", longResp.title)
        assertTrue(longResp.excerpt.length <= NanoChatAppFunctionDelegate.MAX_EXCERPT_CHARS)
        assertTrue(longResp.excerpt.endsWith("…"))
        assertTrue(longResp.message.contains("truncated", ignoreCase = true))

        val unavailable = createDelegate(
            ensureWikiAvailable = { false },
            readWikiArticle = { _, _ -> error("Should not read unavailable DB") },
        ).readOfflineWikiArticle("Kotlin")
        assertFalse(unavailable.available)
        assertFalse(unavailable.found)
        assertEquals(NanoChatAppFunctionDelegate.WIKI_UNAVAILABLE_MESSAGE, unavailable.message)

        val throwing = createDelegate(
            ensureWikiAvailable = { true },
            readWikiArticle = { _, _ -> throw RuntimeException("Corrupt article") },
        ).readOfflineWikiArticle("Kotlin")
        assertFalse(throwing.available)
        assertFalse(throwing.found)
        assertEquals("Corrupt article", throwing.message)
    }

    @Test
    fun askNanoChatValidatesPromptTruncatesReplyAndHandlesNanoAndRuntimeExceptions() = runTest {
        var generateCalls = 0
        var lastPrompt: String? = null
        val longReply = "Gemini Nano answer segment. ".repeat(140) // > 2500 chars

        val okDelegate = createDelegate(
            generateReply = { prompt ->
                generateCalls++
                lastPrompt = prompt
                longReply
            },
        )

        val blank = okDelegate.askNanoChat("   \n ")
        assertFalse(blank.locked)
        assertFalse(blank.success)
        assertEquals("", blank.reply)
        assertTrue(blank.error.contains("non-empty", ignoreCase = true))
        assertEquals(0, generateCalls)

        val ok = okDelegate.askNanoChat("  Explain transistors briefly  ")
        assertEquals("Explain transistors briefly", lastPrompt)
        assertFalse(ok.locked)
        assertTrue(ok.success)
        assertTrue(ok.reply.length <= NanoChatAppFunctionDelegate.MAX_REPLY_CHARS)
        assertTrue(ok.reply.endsWith("…"))
        assertEquals("", ok.error)

        val emptyReplyResp = createDelegate(generateReply = { "   " }).askNanoChat("Hello")
        assertFalse(emptyReplyResp.locked)
        assertFalse(emptyReplyResp.success)
        assertEquals("", emptyReplyResp.reply)
        assertTrue(emptyReplyResp.error.isNotBlank())

        val bgErr = createDelegate(
            generateReply = {
                throw NanoException(
                    NanoException.Kind.BACKGROUND,
                    "Nano only runs while NanoChat is on screen.",
                )
            },
        ).askNanoChat("Hello")
        assertFalse(bgErr.locked)
        assertFalse(bgErr.success)
        assertEquals("", bgErr.reply)
        assertEquals("Nano only runs while NanoChat is on screen.", bgErr.error)

        val notReadyErr = createDelegate(
            generateReply = {
                throw NanoException(
                    NanoException.Kind.NOT_READY,
                    "Fast model isn't downloaded yet.",
                )
            },
        ).askNanoChat("Hello")
        assertFalse(notReadyErr.locked)
        assertFalse(notReadyErr.success)
        assertEquals("Fast model isn't downloaded yet.", notReadyErr.error)

        val genericErr = createDelegate(
            generateReply = { throw IllegalStateException("Unexpected AICore crash") },
        ).askNanoChat("Hello")
        assertFalse(genericErr.locked)
        assertFalse(genericErr.success)
        assertEquals("Unexpected AICore crash", genericErr.error)
    }

    @Test
    fun cancellationExceptionIsRethrownRatherThanSwallowed() = runTest {
        val delegate = createDelegate(
            generateReply = { throw CancellationException("Caller cancelled") },
        )
        var caught = false
        try {
            delegate.askNanoChat("Cancel me")
        } catch (_: CancellationException) {
            caught = true
        }
        assertTrue(caught)
    }
}
