package dev.nanochat.ai.miniapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SvgSanitizerTest {

    @Test fun extractsValidSvgAndParsesTitleWithEntitiesAndFallback() {
        val raw = """
            Here is your chart:
            ```svg
            <?xml version="1.0" encoding="UTF-8"?>
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 240 120">
              <title id="t">Sales &amp; <b>Profit</b> &lt;2026&gt; &quot;Q1&quot; &#39;Net&#39;</title>
              <rect x="10" y="20" width="40" height="80" fill="#0B57D0"/>
              <path d="M 10 100 L 220 100" stroke="#444"/>
              <text x="10" y="115">Jan</text>
            </svg>
            ```
            <svg viewBox="0 0 10 10"><title>Second</title></svg>
        """.trimIndent()

        val result = SvgSanitizer.sanitize(raw, fallbackTitle = "Fallback")
        assertTrue(result.ok)
        assertNull(result.error)
        assertTrue(result.svg.startsWith("<svg "))
        assertTrue(result.svg.endsWith("</svg>"))
        assertFalse(result.svg.contains("Second"))
        assertTrue(result.svg.contains("<rect"))
        assertTrue(result.svg.contains("<path"))
        assertTrue(result.svg.contains("<text"))
        assertEquals("Sales & Profit <2026> \"Q1\" 'Net'", result.title)
    }

    @Test fun usesFallbackTitleAndTruncatesLongTitlesTo60Chars() {
        val noTitle = "<svg viewBox=\"0 0 50 50\"><rect width=\"10\" height=\"10\"/></svg>"
        val noTitleResult = SvgSanitizer.sanitize(noTitle, fallbackTitle = "Revenue Chart")
        assertTrue(noTitleResult.ok)
        assertEquals("Revenue Chart", noTitleResult.title)

        val blankTitle = "<svg><title>   \n\t  </title><rect width=\"10\" height=\"10\"/></svg>"
        assertEquals("Chart", SvgSanitizer.sanitize(blankTitle).title)

        val longTitle = "A".repeat(75)
        val longSvg = "<svg><title>$longTitle</title><circle cx=\"5\" cy=\"5\" r=\"5\"/></svg>"
        val longResult = SvgSanitizer.sanitize(longSvg)
        assertEquals(60, longResult.title.length)
        assertEquals("A".repeat(60), longResult.title)
    }

    @Test fun titleFromFilenameFormatsWordsAndFallsBackToChart() {
        assertEquals("Monthly Sales Chart", SvgSanitizer.titleFromFilename("monthly_sales_chart.svg"))
        assertEquals("Revenue Q1", SvgSanitizer.titleFromFilename("revenue-q1.SVG"))
        assertEquals("Bar Breakdown V2", SvgSanitizer.titleFromFilename("charts/bar__breakdown--v2.svg"))
        assertEquals("Chart", SvgSanitizer.titleFromFilename(""))
        assertEquals("Chart", SvgSanitizer.titleFromFilename(".svg"))
        assertEquals("Chart", SvgSanitizer.titleFromFilename("___---.svg"))
    }

    @Test fun stripsDangerousElementsHandlersAndHrefsWhileKeepingSafeShapes() {
        val hostile = """
            <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 200 100" onload="alert(1)">
              <title><script>evil()</script>Safe Chart</title>
              <defs>
                <linearGradient id="g1"><stop offset="0%" stop-color="#000"/></linearGradient>
              </defs>
              <SCRIPT>alert('xss')</SCRIPT>
              <script src="https://evil.com/x.js"/>
              <foreignObject width="100" height="50"><div>html payload</div></foreignObject>
              <iframe src="https://evil.com"></iframe>
              <iframe src="about:blank"/>
              <object data="https://evil.com/x.swf"></object>
              <object data="x"/>
              <embed src="https://evil.com/x"/>
              <rect x="10" y="10" width="50" height="40" fill="url(#g1)" onclick="steal()" onmouseover='bad()' onpointerdown=unquoted()/>
              <path d="M0 0 L10 10" ONFOCUS="boom()"/>
              <text x="10" y="70">Safe Label</text>
              <use href="#g1"/>
              <use xlink:href="#g1"/>
              <image href="data:image/png;base64,AAAA"/>
              <a href="javascript:alert(1)"><text x="0" y="0">click</text></a>
              <a xlink:href="  JAVASCRIPT:void(0)"><rect width="5" height="5"/></a>
              <a href="https://evil.example/phish"><rect width="5" height="5"/></a>
              <a xlink:href="http://evil.example"><rect width="5" height="5"/></a>
              <a href="//evil.example/x"><rect width="5" height="5"/></a>
              <a href="vbscript:msgbox(1)"><rect width="5" height="5"/></a>
              <a href="data:text/html,<script>alert(1)</script>"><rect width="5" height="5"/></a>
            </svg>
        """.trimIndent()

        val result = SvgSanitizer.sanitize(hostile)
        assertTrue(result.ok)
        assertEquals("Safe Chart", result.title)

        val svg = result.svg
        val lower = svg.lowercase()
        assertFalse(lower.contains("<script"))
        assertFalse(lower.contains("<foreignobject"))
        assertFalse(lower.contains("<iframe"))
        assertFalse(lower.contains("<object"))
        assertFalse(lower.contains("<embed"))
        assertFalse(lower.contains("onload="))
        assertFalse(lower.contains("onclick="))
        assertFalse(lower.contains("onmouseover="))
        assertFalse(lower.contains("onpointerdown="))
        assertFalse(lower.contains("onfocus="))
        assertFalse(lower.contains("javascript:"))
        assertFalse(lower.contains("vbscript:"))
        assertFalse(lower.contains("data:text/html"))
        assertFalse(lower.contains("https://evil"))
        assertFalse(lower.contains("http://evil"))
        assertFalse(lower.contains("//evil.example"))

        // Safe shapes, text, internal fragment refs, and data:image hrefs remain intact.
        assertTrue(svg.contains("<rect"))
        assertTrue(svg.contains("<path"))
        assertTrue(svg.contains("<text"))
        assertTrue(svg.contains("Safe Label"))
        assertTrue(svg.contains("href=\"#g1\""))
        assertTrue(svg.contains("xlink:href=\"#g1\""))
        assertTrue(svg.contains("href=\"data:image/png;base64,AAAA\""))
    }

    @Test fun rejectsMissingTruncatedAndOversizedSvg() {
        val missing = SvgSanitizer.sanitize("<div>not an svg</div>")
        assertFalse(missing.ok)
        assertEquals("No valid <svg> document found.", missing.error)
        assertEquals("", missing.svg)

        val truncated = SvgSanitizer.sanitize("<svg viewBox=\"0 0 100 100\"><rect width=\"10\" height=\"10\"/>")
        assertFalse(truncated.ok)
        assertEquals("SVG appears truncated (missing </svg>).", truncated.error)
        assertEquals("", truncated.svg)

        val oversizedPayload = "a".repeat(SvgSanitizer.MAX_SVG_CHARS + 1)
        val oversized = SvgSanitizer.sanitize("<svg>$oversizedPayload</svg>")
        assertFalse(oversized.ok)
        assertNotNull(oversized.error)
        assertEquals("", oversized.svg)

        val paddingCount = SvgSanitizer.MAX_SVG_CHARS - "<svg></svg>".length
        val exactBoundary = "<svg>${"a".repeat(paddingCount)}</svg>"
        assertEquals(SvgSanitizer.MAX_SVG_CHARS, exactBoundary.length)
        assertTrue(SvgSanitizer.sanitize(exactBoundary).ok)
    }

    @Test fun wrapSvgDocumentEmitsStrictNoScriptCspAndThemeCssProperties() {
        val darkTheme = MiniAppThemeColors(
            isDark = true,
            backgroundHex = "#111318",
            surfaceHex = "#1A1C22",
            surfaceHighHex = "#24262E",
            onSurfaceHex = "#E2E2E9",
            onSurfaceVariantHex = "#C4C6D0",
            primaryHex = "#AAC7FF",
            onPrimaryHex = "#0A305F",
            outlineHex = "#44474E",
            errorHex = "#FFB4AB",
        )
        val svg = "<svg viewBox=\"0 0 10 10\"><rect width=\"10\" height=\"10\"/></svg>"

        val wrappedDark = SvgSanitizer.wrapSvgDocument(svg, darkTheme)
        assertTrue(wrappedDark.startsWith("<!DOCTYPE html><html><head>"))
        assertTrue(wrappedDark.endsWith("<body>$svg</body></html>"))
        assertTrue(wrappedDark.contains("<meta charset=\"utf-8\">"))
        assertTrue(wrappedDark.contains("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=1\">"))
        assertTrue(
            wrappedDark.contains(
                "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; img-src data:; script-src 'none';\">",
            ),
        )
        assertTrue(wrappedDark.contains("<style id=\"nanochat-svg-theme\">"))
        assertTrue(wrappedDark.contains("color-scheme: dark;"))
        assertTrue(wrappedDark.contains("--bg: #111318;"))
        assertTrue(wrappedDark.contains("--surface: #1A1C22;"))
        assertTrue(wrappedDark.contains("--surface-high: #24262E;"))
        assertTrue(wrappedDark.contains("--text: #E2E2E9;"))
        assertTrue(wrappedDark.contains("--muted: #C4C6D0;"))
        assertTrue(wrappedDark.contains("--accent: #AAC7FF;"))
        assertTrue(wrappedDark.contains("--accent-fg: #0A305F;"))
        assertTrue(wrappedDark.contains("--border: #44474E;"))
        assertTrue(wrappedDark.contains("--error: #FFB4AB;"))
        assertTrue(wrappedDark.contains("svg { max-width: 100%; height: auto; display: block; }"))

        val wrappedLight = SvgSanitizer.wrapSvgDocument(svg, darkTheme.copy(isDark = false))
        assertTrue(wrappedLight.contains("color-scheme: light;"))
    }
}
