package dev.nanochat.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SearchQueryTest {

    @Test fun buildFtsMatchQueryReturnsNullForBlankAndWhitespace() {
        assertNull(buildFtsMatchQuery(""))
        assertNull(buildFtsMatchQuery("   \t\n  "))
    }

    @Test fun buildFtsMatchQueryReturnsNullForPunctuationOnly() {
        assertNull(buildFtsMatchQuery("++"))
        assertNull(buildFtsMatchQuery("?"))
        assertNull(buildFtsMatchQuery("\"\"\"---"))
    }

    @Test fun buildFtsMatchQueryFormatsSingleAndMultiWordQueries() {
        assertEquals("hello*", buildFtsMatchQuery("Hello"))
        assertEquals("gemini* nano* chat*", buildFtsMatchQuery("  Gemini   Nano\tChat  "))
    }

    @Test fun buildFtsMatchQueryStripsFts4SpecialChars() {
        assertEquals("c*", buildFtsMatchQuery("c++"))
        assertEquals("foo* bar*", buildFtsMatchQuery("foo-bar"))
        assertEquals("unbalanced* quote*", buildFtsMatchQuery("\"unbalanced quote"))
        assertEquals("title* foo* bar* 2*", buildFtsMatchQuery("title:foo (bar)^2"))
    }

    @Test fun buildFtsMatchQueryNeutralizesBooleanKeywords() {
        assertEquals("and* or* not* near*", buildFtsMatchQuery("AND OR NOT NEAR"))
    }

    @Test fun buildFtsMatchQueryPreservesUnderscoresAndUnicode() {
        assertEquals("snake_case* café*", buildFtsMatchQuery("snake_case café"))
    }

    @Test fun escapeLikeQueryWrapsAndEscapesSpecialCharacters() {
        assertEquals("%hello%", escapeLikeQuery("hello"))
        assertEquals("%100\\%%", escapeLikeQuery("100%"))
        assertEquals("%foo\\_bar%", escapeLikeQuery("foo_bar"))
        assertEquals("%a\\\\b%", escapeLikeQuery("a\\b"))
        assertEquals("%100\\% \\_a\\\\b%", escapeLikeQuery("100% _a\\b"))
    }
}
