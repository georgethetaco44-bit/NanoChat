package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WebPageFetcherTest {
    @Test fun allowsPublicHttpAndHttpsUrlsAndPublicIpLiterals() {
        val allowed = listOf(
            "https://example.com/article",
            "http://docs.kotlinlang.org/api/latest/",
            "https://1.1.1.1/dns-query",
            "https://93.184.216.34:8443/path",
            "http://172.15.255.255/",
            "http://172.32.0.1/",
            "http://[2606:4700:4700::1111]/",
            "https://[::ffff:8.8.8.8]/",
        )
        for (url in allowed) {
            assertTrue("Expected allowed: $url", WebPageFetcher.isAllowedPublicUrl(url))
        }
    }

    @Test fun blocksUnsafeSchemesUserinfoLocalhostAndPrivateIpAddresses() {
        val blocked = listOf(
            "",
            "   ",
            "ftp://example.com/file",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/plain,hello",
            "https:///no-host",
            "https://user:pass@example.com/",
            "https://google.com@127.0.0.1/",
            "http://@example.com/",
            "http://localhost/admin",
            "http://LOCALHOST:8080/",
            "http://api.localhost/health",
            "http://printer.local/",
            "http://metadata.google.internal/",
            "http://127.0.0.1/",
            "http://127.255.0.1:8000/",
            "http://127.1/",
            "http://0177.0.0.1/",
            "http://2130706433/",
            "http://0x7f000001/",
            "http://10.0.0.1/",
            "http://172.16.0.1/",
            "http://172.31.255.254/",
            "http://192.168.1.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://100.64.0.1/",
            "http://0.0.0.0/",
            "http://224.0.0.1/",
            "http://[::1]/",
            "http://[::]/",
            "http://[fc00::1]/",
            "http://[fd12:3456::1]/",
            "http://[fe80::1]/",
            "http://[fe80::1%eth0]/",
            "http://[ff02::1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://[::ffff:10.0.0.1]/",
            "http://[::ffff:192.168.1.1]/",
            "http://[::ffff:7f00:1]/",
            "http://[0:0:0:0:0:ffff:169.254.169.254]/",
        )
        for (url in blocked) {
            assertFalse("Expected blocked: $url", WebPageFetcher.isAllowedPublicUrl(url))
        }
    }

    @Test fun extractReadablePageStripsChromeScriptsAndClamps() {
        val html = """
            <html>
              <head>
                <title>Kotlin &amp; Coroutines Guide</title>
                <style>body { color: black; }</style>
                <script>console.log("secret");</script>
              </head>
              <body>
                <header>Site Banner</header>
                <nav><a href="/">Home</a> <a href="/about">About</a></nav>
                <main>
                  <h1>Introduction</h1>
                  <p>Structured concurrency makes async &amp; safe.</p>
                  <noscript>Enable JS</noscript>
                  <svg><path d="M0 0"/></svg>
                  <p>Second paragraph with &#39;quotes&#39;.</p>
                </main>
                <footer>Copyright 2026</footer>
              </body>
            </html>
        """.trimIndent()

        val page = WebPageFetcher.extractReadablePage("https://example.com/guide", html)
        assertEquals("Kotlin & Coroutines Guide", page.title)
        assertEquals("https://example.com/guide", page.url)
        assertTrue(page.content.contains("Introduction"))
        assertTrue(page.content.contains("Structured concurrency makes async & safe."))
        assertTrue(page.content.contains("Second paragraph with 'quotes'."))
        assertFalse(page.content.contains("console.log"))
        assertFalse(page.content.contains("color: black"))
        assertFalse(page.content.contains("Site Banner"))
        assertFalse(page.content.contains("Home"))
        assertFalse(page.content.contains("Enable JS"))
        assertFalse(page.content.contains("Copyright 2026"))

        val clamped = WebPageFetcher.extractReadablePage("https://example.com/guide", html, maxChars = 40)
        assertTrue(clamped.content.length <= 40)
    }

    @Test fun extractFirstHttpUrlCleansTrailingPunctuationSafely() {
        assertNull(WebPageFetcher.extractFirstHttpUrl(null))
        assertNull(WebPageFetcher.extractFirstHttpUrl("   "))
        assertNull(WebPageFetcher.extractFirstHttpUrl("No links here, just example.com"))
        assertEquals(
            "https://example.com/article",
            WebPageFetcher.extractFirstHttpUrl("Read (https://example.com/article)."),
        )
        assertEquals(
            "https://example.com/a?x=1",
            WebPageFetcher.extractFirstHttpUrl("See https://example.com/a?x=1, then reply!"),
        )
        assertEquals(
            "https://en.wikipedia.org/wiki/Kotlin_(programming_language)",
            WebPageFetcher.extractFirstHttpUrl("Wiki: https://en.wikipedia.org/wiki/Kotlin_(programming_language)."),
        )
    }

    @Test fun fetchUrlToolReturnsContentAndSourceAndHandlesErrors() = runTest {
        val longContent = "Readable content ".repeat(30)
        val okTool = FetchUrlTool { url ->
            FetchedPage(url = "$url/final", title = "Example Page", content = longContent)
        }
        assertEquals("fetchUrl", FetchUrlTool.NAME)
        assertEquals("fetchUrl", okTool.declaration.name)
        assertTrue(okTool.guidanceLine.contains("fetchUrl"))
        val okOut = okTool.execute(mapOf("url" to FunctionArgValue.StringValue("https://example.com")))
        assertEquals("Example Page", okOut.result["title"])
        assertEquals("https://example.com/final", okOut.result["url"])
        assertEquals(longContent, okOut.result["content"])
        assertEquals(1, okOut.sources.size)
        assertEquals("https://example.com/final", okOut.sources[0].url)
        assertEquals(300, okOut.sources[0].snippet.length)

        val failingTool = FetchUrlTool { throw IOException("Timed out") }
        val errOut = failingTool.execute(mapOf("url" to FunctionArgValue.StringValue("https://example.com")))
        assertTrue(errOut.result["error"].toString().contains("Timed out"))
        assertTrue(errOut.sources.isEmpty())

        val missingUrl = okTool.execute(emptyMap())
        assertTrue(missingUrl.result.containsKey("error"))
    }
}
