package dev.nanochat.ai.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BraveSearchParseTest {
    private val sample = """
        {"web":{"results":[
          {"title":"Oslo <strong>weather</strong> &amp; forecast","url":"https://example.com/oslo",
           "description":"Light <strong>rain</strong> today.","extra_snippets":["7 degrees","Wind 12 km/h","ignored third"]},
          {"title":"","url":"https://example.com/two","description":"Second"},
          {"title":"No url","description":"dropped"}
        ]}}
    """.trimIndent()

    @Test fun parsesResultsAndStripsHtml() {
        val r = BraveSearch.parse(sample)
        assertEquals(2, r.size)
        assertEquals("Oslo weather & forecast", r[0].title)
        assertEquals("https://example.com/oslo", r[0].url)
        assertEquals("Light rain today. 7 degrees Wind 12 km/h", r[0].snippet)
    }

    @Test fun blankTitleFallsBackToUrl() {
        assertEquals("https://example.com/two", BraveSearch.parse(sample)[1].title)
    }

    @Test fun missingWebKeyIsEmpty() {
        assertTrue(BraveSearch.parse("""{"query":{"original":"x"}}""").isEmpty())
    }

    @Test fun emptyResultsIsEmpty() {
        assertTrue(BraveSearch.parse("""{"web":{"results":[]}}""").isEmpty())
    }

    @Test fun malformedJsonThrowsNetworkSearchException() {
        for (bad in listOf("<html><body>502 Bad Gateway</body></html>", "{not json", "")) {
            try {
                BraveSearch.parse(bad)
                fail("Expected SearchException for: $bad")
            } catch (e: SearchException) {
                assertEquals(SearchException.Kind.NETWORK, e.kind)
            }
        }
    }

    @Test fun stripHtmlDecodesEntitiesWithoutDoubleUnescaping() {
        assertEquals("a b", BraveSearch.stripHtml("a&nbsp;&nbsp;b"))
        assertEquals("it's", BraveSearch.stripHtml("it&apos;s"))
        assertEquals("it's", BraveSearch.stripHtml("it&#39;s"))
        assertEquals("it's", BraveSearch.stripHtml("it&#x27;s"))
        assertEquals("don\u2019t", BraveSearch.stripHtml("don&#8217;t"))
        assertEquals("&lt;tag&gt;", BraveSearch.stripHtml("&amp;lt;tag&amp;gt;"))
        assertEquals("<b>hi</b>", BraveSearch.stripHtml("&lt;b&gt;hi&lt;/b&gt;"))
    }
}
