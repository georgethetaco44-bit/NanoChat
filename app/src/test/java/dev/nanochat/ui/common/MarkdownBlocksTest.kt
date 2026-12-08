package dev.nanochat.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownBlocksTest {
    @Test fun splitsProseAndBacktickAndTildeCodeBlocks() {
        val input = """
            Here is a Kotlin example:

            ```kotlin
            fun greet(name: String) {
                println("Hello, ${'$'}name")
            }
            ```

            And a Python snippet:

            ~~~python
            def add(a, b):
                return a + b
            ~~~

            Done!
        """.trimIndent()

        val segments = splitMarkdownBlocks(input)
        assertEquals(
            listOf(
                MarkdownSegment.Prose("Here is a Kotlin example:"),
                MarkdownSegment.CodeBlock(
                    language = "kotlin",
                    code = "fun greet(name: String) {\n    println(\"Hello, \$name\")\n}",
                ),
                MarkdownSegment.Prose("And a Python snippet:"),
                MarkdownSegment.CodeBlock(
                    language = "python",
                    code = "def add(a, b):\n    return a + b",
                ),
                MarkdownSegment.Prose("Done!"),
            ),
            segments,
        )
    }

    @Test fun preservesBlankLinesAndHandlesIndentedClosingFence() {
        val input = "```sh\necho 1\n\necho 2\n  ```   \nTrailing prose"
        val segments = splitMarkdownBlocks(input)
        assertEquals(
            listOf(
                MarkdownSegment.CodeBlock(
                    language = "sh",
                    code = "echo 1\n\necho 2",
                ),
                MarkdownSegment.Prose("Trailing prose"),
            ),
            segments,
        )
    }

    @Test fun handlesUnclosedFenceWhileStreaming() {
        val input = "Intro line\n```js\nconsole.log(1)"
        val segments = splitMarkdownBlocks(input)
        assertEquals(
            listOf(
                MarkdownSegment.Prose("Intro line"),
                MarkdownSegment.CodeBlock(
                    language = "js",
                    code = "console.log(1)",
                ),
            ),
            segments,
        )
    }

    @Test fun keepsInlineTripleBackticksInProseAndLongerOuterFences() {
        val input = """
            Use ```inline``` code in a sentence.
            ````markdown
            ```kotlin
            val x = 1
            ```
            ````
        """.trimIndent()

        val segments = splitMarkdownBlocks(input)
        assertEquals(
            listOf(
                MarkdownSegment.Prose("Use ```inline``` code in a sentence."),
                MarkdownSegment.CodeBlock(
                    language = "markdown",
                    code = "```kotlin\nval x = 1\n```",
                ),
            ),
            segments,
        )
    }
}
