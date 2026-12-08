package dev.nanochat.data

import dev.nanochat.ai.WebSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourcesJsonTest {
    @Test fun encodeEmptyReturnsNull() {
        assertNull(SourcesJson.encode(emptyList()))
    }

    @Test fun encodeDecodeRoundTripPreservesTitleAndUrlAndDropsSnippet() {
        val sources = listOf(
            WebSource(title = "Nano Docs", url = "https://example.com/nano", snippet = "ignored snippet"),
            WebSource(title = "Release Notes", url = "https://example.com/releases", snippet = "another snippet"),
        )
        val encoded = SourcesJson.encode(sources)
        val decoded = SourcesJson.decode(encoded)
        assertEquals(
            listOf(
                WebSource(title = "Nano Docs", url = "https://example.com/nano"),
                WebSource(title = "Release Notes", url = "https://example.com/releases"),
            ),
            decoded,
        )
    }

    @Test fun decodeNullBlankOrInvalidJsonReturnsEmptyList() {
        assertTrue(SourcesJson.decode(null).isEmpty())
        assertTrue(SourcesJson.decode("").isEmpty())
        assertTrue(SourcesJson.decode("   ").isEmpty())
        assertTrue(SourcesJson.decode("{not-an-array}").isEmpty())
        assertTrue(SourcesJson.decode("[broken").isEmpty())
    }

    @Test fun decodeSkipsMalformedNonObjectArrayElements() {
        val raw = """[{"t":"First","u":"https://a.test"},"not-an-object",42,null,{"t":"Second","u":"https://b.test"}]"""
        val decoded = SourcesJson.decode(raw)
        assertEquals(
            listOf(
                WebSource(title = "First", url = "https://a.test"),
                WebSource(title = "Second", url = "https://b.test"),
            ),
            decoded,
        )
    }
}
