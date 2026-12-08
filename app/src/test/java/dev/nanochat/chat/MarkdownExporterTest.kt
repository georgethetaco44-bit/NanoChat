package dev.nanochat.chat

import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.WebSource
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.ConversationEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.data.SourcesJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownExporterTest {
    @Test fun formatsHeaderUserAndModelSections() {
        val conv = ConversationEntity(
            id = 1,
            title = "Kotlin Coroutines",
            mode = NanoMode.FULL.name,
            thinking = true,
            webSearch = true,
        )
        val messages = listOf(
            MessageWithAttachments(
                message = MessageEntity(
                    conversationId = 1,
                    role = MessageEntity.ROLE_USER,
                    text = "How does structured concurrency work?",
                ),
                attachments = emptyList(),
            ),
            MessageWithAttachments(
                message = MessageEntity(
                    conversationId = 1,
                    role = MessageEntity.ROLE_MODEL,
                    text = "It ties coroutine lifetimes to a scope.",
                ),
                attachments = emptyList(),
            ),
        )

        val md = formatConversationMarkdown(conv, messages)
        assertEquals(
            """
            # Kotlin Coroutines

            _Nano Full · thinking · web_

            ## You

            How does structured concurrency work?

            ## Nano

            It ties coroutine lifetimes to a scope.
            """.trimIndent() + "\n",
            md,
        )
    }

    @Test fun includesThoughtsOnlyWhenRequested() {
        val conv = ConversationEntity(
            id = 1,
            title = "Reasoning Test",
            mode = NanoMode.FAST.name,
            thinking = true,
        )
        val messages = listOf(
            MessageWithAttachments(
                message = MessageEntity(
                    conversationId = 1,
                    role = MessageEntity.ROLE_MODEL,
                    text = "42",
                    thoughts = "Let me check the math carefully.",
                ),
                attachments = emptyList(),
            ),
        )

        val withoutThoughts = formatConversationMarkdown(conv, messages, includeThoughts = false)
        assertFalse(withoutThoughts.contains("<details><summary>Thoughts</summary>"))
        assertFalse(withoutThoughts.contains("Let me check the math carefully."))

        val withThoughts = formatConversationMarkdown(conv, messages, includeThoughts = true)
        assertTrue(
            withThoughts.contains(
                "<details><summary>Thoughts</summary>\nLet me check the math carefully.\n</details>"
            )
        )
    }

    @Test fun formatsImageAndDocumentAttachmentsAndSources() {
        val conv = ConversationEntity(
            id = 1,
            title = "Attachments & Web",
            mode = NanoMode.FULL.name,
            thinking = false,
            webSearch = true,
        )
        val sourcesJson = SourcesJson.encode(
            listOf(
                WebSource(title = "Nano Spec", url = "https://example.com/spec"),
                WebSource(title = "", url = "https://example.com/raw"),
            )
        )
        val messages = listOf(
            MessageWithAttachments(
                message = MessageEntity(
                    conversationId = 1,
                    role = MessageEntity.ROLE_USER,
                    text = "Check these out.",
                ),
                attachments = listOf(
                    AttachmentEntity(
                        kind = AttachmentEntity.KIND_IMAGE,
                        name = "photo.jpg",
                        path = "/tmp/photo.jpg",
                    ),
                    AttachmentEntity(
                        kind = AttachmentEntity.KIND_DOCUMENT,
                        name = "spec.pdf",
                        text = "content",
                        truncated = true,
                    ),
                ),
            ),
            MessageWithAttachments(
                message = MessageEntity(
                    conversationId = 1,
                    role = MessageEntity.ROLE_MODEL,
                    text = "Here is what I found.",
                    status = MessageEntity.STATUS_STOPPED,
                    sources = sourcesJson,
                    searchQuery = "nano spec",
                ),
                attachments = emptyList(),
            ),
        )

        val md = formatConversationMarkdown(conv, messages)
        assertTrue(md.contains("*Attached image: photo.jpg*\n*Attached file: spec.pdf (truncated)*\n\nCheck these out."))
        assertTrue(md.contains("_Stopped_"))
        assertTrue(md.contains("**Sources** (_\u201cnano spec\u201d_)\n[1] [Nano Spec](https://example.com/spec)\n[2] [https://example.com/raw](https://example.com/raw)"))
    }

    @Test fun skipsEmptyErrorMessagesAndFormatsErrorNoticeWhenPresent() {
        val conv = ConversationEntity(
            id = 1,
            title = "",
            mode = NanoMode.FULL.name,
            thinking = false,
        )
        val messages = listOf(
            MessageWithAttachments(
                message = MessageEntity(
                    conversationId = 1,
                    role = MessageEntity.ROLE_MODEL,
                    text = "   ",
                    status = MessageEntity.STATUS_ERROR,
                    error = null,
                ),
                attachments = emptyList(),
            ),
            MessageWithAttachments(
                message = MessageEntity(
                    conversationId = 1,
                    role = MessageEntity.ROLE_MODEL,
                    text = "",
                    status = MessageEntity.STATUS_ERROR,
                    error = "Nano is busy.",
                ),
                attachments = emptyList(),
            ),
        )

        val md = formatConversationMarkdown(conv, messages)
        assertTrue(md.startsWith("# New chat\n\n_Nano Full_"))
        assertEquals(1, Regex("## Nano").findAll(md).count())
        assertTrue(md.contains("> **Error:** Nano is busy."))
    }

    @Test fun sanitizesSuggestedFileName() {
        assertEquals("Kotlin-Coroutines-Guide.md", suggestedFileName("  Kotlin: Coroutines / Guide?!  "))
        assertEquals("notes.md", suggestedFileName("notes.MD"))
        assertEquals("nanochat.md", suggestedFileName("   ???   "))
        assertEquals("nanochat.md", suggestedFileName(""))
        val longTitle = "a".repeat(80)
        assertEquals("a".repeat(48) + ".md", suggestedFileName(longTitle))
    }
}
