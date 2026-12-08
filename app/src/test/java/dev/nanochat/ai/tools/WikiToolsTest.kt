package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import dev.nanochat.ai.NanoEngine
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.wiki.WikiArticlePage
import dev.nanochat.ai.wiki.WikiSearchEngine
import dev.nanochat.ai.wiki.WikiSearchHit
import dev.nanochat.ai.wiki.wikiArticleUrl
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WikiToolsTest {

    private class FakeWikiEngine : WikiSearchEngine {
        override val isAvailable: Boolean = true
        var lastReadMaxChars: Int? = null

        override suspend fun search(query: String, limit: Int): List<WikiSearchHit> =
            when {
                query.contains("empty", ignoreCase = true) -> emptyList()
                else -> listOf(
                    WikiSearchHit(
                        articleId = 1L,
                        title = "Transistor",
                        url = wikiArticleUrl("Transistor"),
                        snippet = "Semiconductor device invented at Bell Labs.",
                        sections = (1..12).map { "Section $it" },
                        wordCount = 2400,
                        popularity = 0.9,
                        score = 12.0,
                        matchedRedirect = "BJT",
                    ),
                    WikiSearchHit(
                        articleId = 2L,
                        title = "MOSFET",
                        url = wikiArticleUrl("MOSFET"),
                        snippet = "Metal-oxide-semiconductor field-effect transistor.",
                        sections = listOf("History", "Structure"),
                        wordCount = 1800,
                        popularity = 0.85,
                        score = 10.0,
                    ),
                ).take(limit)
            }

        override suspend fun readArticle(
            title: String,
            section: String?,
            offsetChars: Int,
            maxChars: Int,
        ): WikiArticlePage? {
            lastReadMaxChars = maxChars
            if (title.equals("Missing Article", ignoreCase = true)) return null
            if (section?.equals("Bad Section", ignoreCase = true) == true) {
                return WikiArticlePage(
                    title = "Transistor",
                    url = wikiArticleUrl("Transistor"),
                    section = section,
                    sectionFound = false,
                    sections = listOf("History", "Operation"),
                    content = "",
                    totalChars = 0,
                    offsetChars = 0,
                    hasMore = false,
                    nextOffset = null,
                    wordCount = 2400,
                )
            }
            return WikiArticlePage(
                title = "Transistor",
                url = wikiArticleUrl("Transistor"),
                section = section ?: "Full article",
                sectionFound = true,
                sections = listOf("History", "Operation"),
                content = "Detailed Wikipedia content for $title at offset $offsetChars.",
                totalChars = 5000,
                offsetChars = offsetChars,
                hasMore = offsetChars == 0,
                nextOffset = if (offsetChars == 0) 2000 else null,
                wordCount = 2400,
                resolvedFromRedirect = if (title == "BJT") "BJT" else null,
            )
        }
    }

    @Test
    fun searchToolFormatsNumberedCitationsAndMergesAcrossRounds() = runTest {
        val tool = WikiSearchTool(FakeWikiEngine())
        assertEquals("searchWikipedia", tool.declaration.name)
        assertTrue(tool.guidanceLine.contains("searchWikipedia"))
        assertEquals(
            "Searching offline Wikipedia for “transistor”",
            tool.activityLabel(mapOf("query" to FunctionArgValue.StringValue("transistor"))),
        )

        val missingQuery = tool.execute(emptyMap())
        assertTrue(missingQuery.result["error"].toString().contains("query"))

        val empty = tool.execute(mapOf("query" to FunctionArgValue.StringValue("empty")))
        @Suppress("UNCHECKED_CAST")
        assertTrue((empty.result["results"] as List<*>).isEmpty())

        val out = tool.execute(
            mapOf(
                "query" to FunctionArgValue.StringValue("transistor"),
                "limit" to FunctionArgValue.IntValue(5),
            ),
        )
        assertEquals("transistor", out.searchQuery)
        assertEquals(2, out.sources.size)
        @Suppress("UNCHECKED_CAST")
        val results = out.result["results"] as List<Map<String, Any>>
        assertEquals("[1] Transistor", results[0]["title"])
        assertEquals("BJT", results[0]["matched_redirect"])
        assertEquals(10, (results[0]["sections"] as List<*>).size)

        // Verify source deduplication and renumbering across Search -> Read rounds.
        val readTool = WikiReadArticleTool(FakeWikiEngine())
        assertEquals("readWikipediaArticle", readTool.declaration.name)
        assertTrue(readTool.guidanceLine.contains("readWikipediaArticle"))
        assertTrue(readTool.guidanceLine.contains("searchWikipedia"))
        val readOut = readTool.execute(mapOf("title" to FunctionArgValue.StringValue("Transistor")))
        val (merged, _) = NanoEngine.mergeToolSources(out.sources, readOut)
        assertEquals(listOf(wikiArticleUrl("Transistor"), wikiArticleUrl("MOSFET")), merged.map { it.url })
    }

    @Test
    fun readArticleToolHandlesSectionsPaginationMissingItemsAndBudgets() = runTest {
        val fake = FakeWikiEngine()
        val fastTool = WikiReadArticleTool(fake, maxChars = WikiReadArticleTool.FAST_MAX_CHARS)
        assertEquals(
            "Reading Wikipedia: BJT (History)",
            fastTool.activityLabel(
                mapOf(
                    "title" to FunctionArgValue.StringValue("BJT"),
                    "section" to FunctionArgValue.StringValue("History"),
                ),
            ),
        )

        val ok = fastTool.execute(
            mapOf(
                "title" to FunctionArgValue.StringValue("BJT"),
                "section" to FunctionArgValue.StringValue("History"),
                "offset" to FunctionArgValue.IntValue(0),
            ),
        )
        assertEquals(WikiReadArticleTool.FAST_MAX_CHARS, fake.lastReadMaxChars)
        assertEquals("Transistor", ok.result["title"])
        assertEquals("BJT", ok.result["resolved_from"])
        assertEquals(true, ok.result["has_more"])
        assertEquals(2000, ok.result["next_offset"])
        assertEquals(listOf(WebSource("Transistor", wikiArticleUrl("Transistor"), ok.result["content"].toString())), ok.sources)

        val badSection = fastTool.execute(
            mapOf(
                "title" to FunctionArgValue.StringValue("Transistor"),
                "section" to FunctionArgValue.StringValue("Bad Section"),
            ),
        )
        assertTrue(badSection.result["error"].toString().contains("Bad Section"))
        assertEquals(listOf("History", "Operation"), badSection.result["available_sections"])
        assertTrue(badSection.sources.isEmpty())

        val missing = fastTool.execute(mapOf("title" to FunctionArgValue.StringValue("Missing Article")))
        assertTrue(missing.result["error"].toString().contains("not found"))
        assertEquals(listOf("Transistor", "MOSFET"), missing.result["suggestions"])
        assertFalse(missing.result.containsKey("content"))
    }
}
