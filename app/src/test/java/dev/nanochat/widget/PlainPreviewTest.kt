package dev.nanochat.widget

import org.junit.Assert.assertEquals
import org.junit.Test

class PlainPreviewTest {
    @Test fun stripsCommonMarkdown() {
        val md = "## Fact\nAn octopus has **three hearts**!\n\n* Two for the `gills`\n1. One for the body"
        assertEquals("Fact An octopus has three hearts! Two for the gills One for the body", md.toPlainPreview())
    }

    @Test fun stripsSymbolLanguageFences() {
        val md = "```c++\nint x = 1;\n```\nAnd ```objective-c\n@end\n```"
        assertEquals("int x = 1; And @end", md.toPlainPreview())
    }

    @Test fun stripsMarkdownLinksAndImages() {
        val md = "See [Google](https://google.com) and ![logo](https://example.com/a.png)!"
        assertEquals("See Google and logo!", md.toPlainPreview())
    }

    @Test fun stripsSingleItalicsWhilePreservingSnakeCase() {
        val md = "Use *this* or _that_ with my_snake_case_var."
        assertEquals("Use this or that with my_snake_case_var.", md.toPlainPreview())
    }

    @Test fun stripsStrikethroughAndBlockquotes() {
        val md = "> Old ~~wrong~~ **new** idea"
        assertEquals("Old wrong new idea", md.toPlainPreview())
    }
}
