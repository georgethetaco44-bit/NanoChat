package dev.nanochat.chat

import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSummarizerTest {
    private fun userMsg(
        text: String,
        status: String = MessageEntity.STATUS_DONE,
        attachments: List<AttachmentEntity> = emptyList(),
    ) = MessageWithAttachments(
        message = MessageEntity(
            conversationId = 1L,
            role = MessageEntity.ROLE_USER,
            text = text,
            status = status,
        ),
        attachments = attachments,
    )

    private fun modelMsg(
        text: String,
        status: String = MessageEntity.STATUS_DONE,
    ) = MessageWithAttachments(
        message = MessageEntity(
            conversationId = 1L,
            role = MessageEntity.ROLE_MODEL,
            text = text,
            status = status,
        ),
        attachments = emptyList(),
    )

    @Test fun buildSummaryTranscriptReturnsEmptyWhenNoUsableMessages() {
        val emptyAndErrors = listOf(
            userMsg("   "),
            modelMsg("Error reply", status = MessageEntity.STATUS_ERROR),
            modelMsg(""),
        )
        assertEquals("", buildSummaryTranscript(emptyList()))
        assertEquals("", buildSummaryTranscript(emptyAndErrors, existingSummary = "Old summary"))
    }

    @Test fun buildSummaryTranscriptFiltersErrorsAndIncludesAttachmentNames() {
        val messages = listOf(
            userMsg(
                text = "Check this diagram",
                attachments = listOf(
                    AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "arch.jpg", path = "arch.jpg"),
                ),
            ),
            modelMsg("Bad attempt", status = MessageEntity.STATUS_ERROR),
            modelMsg("It shows three layers."),
        )

        val transcript = buildSummaryTranscript(messages, existingSummary = "Should not appear when not truncated")
        assertTrue(transcript.contains("User: Check this diagram [Attached: arch.jpg]"))
        assertTrue(transcript.contains("Assistant: It shows three layers."))
        assertFalse(transcript.contains("Bad attempt"))
        assertFalse(transcript.contains("Previous summary:"))
    }

    @Test fun buildSummaryTranscriptIncludesExistingSummaryWhenOlderTurnsOmitted() {
        val messages = listOf(
            userMsg("First question about database migration " + "a".repeat(80)),
            modelMsg("First answer explaining Room auto-migrations " + "b".repeat(80)),
            userMsg("Latest question about index"),
            modelMsg("Latest answer: add Index on projectId."),
        )

        val maxChars = 240
        val transcript = buildSummaryTranscript(
            messages = messages,
            existingSummary = "Earlier we chose Room v4.",
            maxChars = maxChars,
        )

        assertTrue(transcript.length <= maxChars)
        assertTrue(transcript.startsWith("Previous summary:\nEarlier we chose Room v4.\n\nRecent turns:\n"))
        assertTrue(transcript.contains("User: Latest question about index"))
        assertTrue(transcript.contains("Assistant: Latest answer: add Index on projectId."))
        assertFalse(transcript.contains("First question about database migration"))
    }

    @Test fun buildFallbackChatSummaryProducesBoundedDigestAndHandlesEmpty() {
        assertEquals("", buildFallbackChatSummary(emptyList()))
        assertEquals("", buildFallbackChatSummary(listOf(modelMsg("Err", status = MessageEntity.STATUS_ERROR))))

        val messages = listOf(
            userMsg("Old question " + "x".repeat(200)),
            modelMsg("Old answer " + "y".repeat(200)),
            userMsg(
                "Final question",
                attachments = listOf(AttachmentEntity(kind = AttachmentEntity.KIND_DOCUMENT, name = "notes.txt", text = "hi")),
            ),
            modelMsg("Error ignored", status = MessageEntity.STATUS_ERROR),
            modelMsg("Final answer with decision A."),
        )

        val maxChars = 180
        val digest = buildFallbackChatSummary(messages, maxChars = maxChars)
        assertTrue(digest.isNotBlank())
        assertTrue(digest.length <= maxChars)
        assertTrue(digest.contains("Final question [Attached: notes.txt]"))
        assertTrue(digest.contains("Final answer with decision A."))
        assertFalse(digest.contains("Error ignored"))
    }
}
