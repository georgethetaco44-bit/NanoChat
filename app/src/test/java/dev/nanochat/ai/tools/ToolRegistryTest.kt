package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import dev.nanochat.ai.NanoEngine
import dev.nanochat.ai.NanoException
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.search.SearchException
import dev.nanochat.ai.search.WebSearch
import dev.nanochat.ai.wiki.WikiArticlePage
import dev.nanochat.ai.wiki.WikiSearchEngine
import dev.nanochat.ai.wiki.WikiSearchHit
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ToolRegistryTest {
    @Test fun argExtractionHelpersSupportAllMlKitValueTypes() {
        val args: Map<String, FunctionArgValue> = mapOf(
            "str" to FunctionArgValue.StringValue("hello"),
            "int" to FunctionArgValue.IntValue(42),
            "long" to FunctionArgValue.LongValue(99L),
            "bigLong" to FunctionArgValue.LongValue(Long.MAX_VALUE),
            "dbl" to FunctionArgValue.DoubleValue(3.5),
            "intDbl" to FunctionArgValue.DoubleValue(7.0),
            "numStr" to FunctionArgValue.StringValue(" 12.5 "),
            "intStr" to FunctionArgValue.StringValue(" 8 "),
            "intDblStr" to FunctionArgValue.StringValue(" 9.0 "),
            "nanDbl" to FunctionArgValue.DoubleValue(Double.NaN),
            "nanStr" to FunctionArgValue.StringValue("NaN"),
            "bool" to FunctionArgValue.BoolValue(true),
            "boolStr" to FunctionArgValue.StringValue("FALSE"),
            "list" to FunctionArgValue.ListValue(listOf(FunctionArgValue.StringValue("a"), FunctionArgValue.IntValue(1))),
            "map" to FunctionArgValue.MapValue(mapOf("nested" to FunctionArgValue.BoolValue(false))),
        )

        assertEquals("hello", args.stringArg("str"))
        assertNull(args.stringArg("int"))

        assertEquals(3.5, args.doubleArg("dbl")!!, 1e-9)
        assertEquals(42.0, args.doubleArg("int")!!, 1e-9)
        assertEquals(99.0, args.doubleArg("long")!!, 1e-9)
        assertEquals(12.5, args.doubleArg("numStr")!!, 1e-9)
        assertNull(args.doubleArg("nanDbl"))
        assertNull(args.doubleArg("nanStr"))

        assertEquals(42, args.intArg("int"))
        assertEquals(99, args.intArg("long"))
        assertNull(args.intArg("bigLong"))
        assertEquals(7, args.intArg("intDbl"))
        assertNull(args.intArg("dbl"))
        assertEquals(8, args.intArg("intStr"))
        assertEquals(9, args.intArg("intDblStr"))
        assertNull(args.intArg("numStr"))

        assertEquals(99L, args.longArg("long"))
        assertEquals(42L, args.longArg("int"))
        assertEquals(7L, args.longArg("intDbl"))
        assertEquals(8L, args.longArg("intStr"))

        assertEquals(true, args.boolArg("bool"))
        assertEquals(false, args.boolArg("boolStr"))
        assertNull(args.boolArg("str"))

        assertEquals(2, args.listArg("list")?.size)
        assertEquals(false, args.mapArg("map")?.boolArg("nested"))
        assertNull(args.listArg("str"))
        assertNull(args.mapArg("list"))
    }

    @Test fun registryExposesDeclarationsGuidanceAndLookup() {
        val empty = ToolRegistry(emptyList())
        assertTrue(empty.isEmpty)
        assertNull(empty.find("calculate"))

        val registry = ToolRegistry(listOf(CalculatorTool(), UnitConverterTool(), DateTimeTool()))
        assertFalse(registry.isEmpty)
        assertEquals(3, registry.declarations.size)
        assertEquals(3, registry.guidanceLines.size)
        assertNotNull(registry.find("calculate"))
        assertNotNull(registry.find("convertUnits"))
        assertNotNull(registry.find("getCurrentDatetime"))
        assertNull(registry.find("missing_tool"))
    }

    @Test fun registryNormalizesLegacySnakeCaseAndPascalCaseVariantsAndCoversAllChatTools() {
        val noopSearch = object : WebSearch {
            override suspend fun search(query: String): List<WebSource> = emptyList()
        }
        val noopSandbox = object : CodeSandbox {
            override suspend fun execute(request: CodeExecutionRequest) = CodeExecutionResult(ok = true)
        }
        val noopWiki = object : WikiSearchEngine {
            override val isAvailable: Boolean = true
            override suspend fun search(query: String, limit: Int): List<WikiSearchHit> = emptyList()
            override suspend fun readArticle(title: String, section: String?, offsetChars: Int, maxChars: Int): WikiArticlePage? = null
        }
        val allTools = listOf(
            DateTimeTool(),
            CalculatorTool(),
            UnitConverterTool(),
            WebSearchTool(noopSearch),
            FetchUrlTool(),
            PythonTool(noopSandbox),
            WikiSearchTool(noopWiki),
            WikiReadArticleTool(noopWiki),
        ) + AndroidIntentTools.all()

        val registry = ToolRegistry(allTools)
        val expectedCamelCase = setOf(
            "getCurrentDatetime",
            "calculate",
            "convertUnits",
            "webSearch",
            "fetchUrl",
            "runPython",
            "searchWikipedia",
            "readWikipediaArticle",
            "createAlarm",
            "createTimer",
            "createCalendarEvent",
            "draftEmail",
            "draftSms",
        )
        assertEquals(expectedCamelCase, registry.declarations.map { it.name }.toSet())
        for (tool in allTools) {
            assertTrue(
                "Expected guidanceLine for ${tool.declaration.name} to reference camelCase name",
                tool.guidanceLine.contains(tool.declaration.name),
            )
        }

        // Exact + snake_case + PascalCase + kebab-case + UPPER_SNAKE_CASE fallbacks
        assertEquals("createAlarm", registry.find("createAlarm")?.declaration?.name)
        assertEquals("createAlarm", registry.find("create_alarm")?.declaration?.name)
        assertEquals("createAlarm", registry.find("CreateAlarm")?.declaration?.name)
        assertEquals("createAlarm", registry.find("create-alarm")?.declaration?.name)
        assertEquals("createTimer", registry.find("create_timer")?.declaration?.name)
        assertEquals("createCalendarEvent", registry.find("create_calendar_event")?.declaration?.name)
        assertEquals("draftEmail", registry.find("draft_email")?.declaration?.name)
        assertEquals("draftSms", registry.find("draft_sms")?.declaration?.name)
        assertEquals("webSearch", registry.find("WEB_SEARCH")?.declaration?.name)
        assertEquals("webSearch", registry.find("web_search")?.declaration?.name)
        assertEquals("fetchUrl", registry.find("fetch_url")?.declaration?.name)
        assertEquals("runPython", registry.find("run_python")?.declaration?.name)
        assertEquals("searchWikipedia", registry.find("search_wikipedia")?.declaration?.name)
        assertEquals("readWikipediaArticle", registry.find("read_wikipedia_article")?.declaration?.name)
        assertEquals("getCurrentDatetime", registry.find("get_current_datetime")?.declaration?.name)
        assertEquals("convertUnits", registry.find("convert_units")?.declaration?.name)
        assertEquals("calculate", registry.find("Calculate")?.declaration?.name)
    }

    @Test fun promptFormatSystemWithToolsJoinsDistinctGuidanceLines() {
        assertEquals(
            PromptFormat.SEARCH_GUIDANCE,
            PromptFormat.systemWithTools(null, listOf(PromptFormat.SEARCH_GUIDANCE)),
        )
        assertEquals(
            "Be concise.",
            PromptFormat.systemWithTools("  Be concise. ", listOf("", "   ")),
        )
        assertEquals(
            "Be concise.\n\nTool A.\nTool B.",
            PromptFormat.systemWithTools("Be concise.", listOf("Tool A.", " ", "Tool A.", "Tool B.")),
        )
    }

    @Test fun webSearchToolFormatsNumberedSnippetsAndHandlesSearchExceptions() = runTest {
        val longSnippet = "x".repeat(600)
        val okSearch = object : WebSearch {
            override suspend fun search(query: String): List<WebSource> = listOf(
                WebSource("First", "https://a.test", longSnippet),
                WebSource("Duplicate", "https://a.test", "dup"),
                WebSource("Second", "https://b.test", "short"),
            )
        }
        val tool = WebSearchTool(okSearch)
        val out = tool.execute(mapOf("query" to FunctionArgValue.StringValue("  kotlin  ")))
        assertEquals("kotlin", out.searchQuery)
        assertEquals(2, out.sources.size)
        @Suppress("UNCHECKED_CAST")
        val results = out.result["results"] as List<Map<String, Any>>
        assertEquals("[1] First", results[0]["title"])
        assertEquals(WebSearchTool.SNIPPET_CHARS, results[0]["snippet"].toString().length)
        assertEquals("[2] Second", results[1]["title"])

        val netErr = WebSearchTool(object : WebSearch {
            override suspend fun search(query: String): List<WebSource> {
                throw SearchException(SearchException.Kind.NETWORK, "Offline")
            }
        }).execute(mapOf("query" to FunctionArgValue.StringValue("kotlin")))
        assertTrue(netErr.result["error"].toString().contains("Offline"))

        for (kind in listOf(SearchException.Kind.AUTH, SearchException.Kind.QUOTA)) {
            val failTool = WebSearchTool(object : WebSearch {
                override suspend fun search(query: String): List<WebSource> {
                    throw SearchException(kind, "Blocked $kind")
                }
            })
            try {
                failTool.execute(mapOf("query" to FunctionArgValue.StringValue("kotlin")))
                fail("Expected NanoException for $kind")
            } catch (e: NanoException) {
                assertEquals(NanoException.Kind.SEARCH, e.kind)
            }
        }
    }

    @Test fun mergeToolSourcesDeduplicatesAndAlignsNumbersAcrossRounds() {
        val existing = listOf(
            WebSource("Fetched Page", "https://fetched.test"),
            WebSource("First Search", "https://a.test"),
        )
        val roundOutput = ToolOutput(
            result = mapOf(
                "results" to listOf(
                    mapOf("title" to "[1] First Search", "url" to "https://a.test", "snippet" to "s1"),
                    mapOf("title" to "[2] New Result", "url" to "https://c.test", "snippet" to "s2"),
                ),
            ),
            sources = listOf(
                WebSource("First Search", "https://a.test"),
                WebSource("New Result", "https://c.test"),
            ),
            searchQuery = "round 2",
        )

        val (mergedSources, updatedResult) = NanoEngine.mergeToolSources(existing, roundOutput)
        assertEquals(
            listOf("https://fetched.test", "https://a.test", "https://c.test"),
            mergedSources.map { it.url },
        )
        @Suppress("UNCHECKED_CAST")
        val results = updatedResult["results"] as List<Map<String, Any>>
        assertEquals("[2] First Search", results[0]["title"])
        assertEquals("[3] New Result", results[1]["title"])
    }
}
