package dev.nanochat.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageSearchTest {
    private fun msg(
        id: Long,
        text: String,
        thoughts: String? = null,
        attachments: List<AttachmentEntity> = emptyList(),
        role: String = MessageEntity.ROLE_USER,
    ) = MessageWithAttachments(
        message = MessageEntity(
            id = id,
            conversationId = 1L,
            role = role,
            text = text,
            thoughts = thoughts,
        ),
        attachments = attachments,
    )

    @Test fun blankQueryOrEmptyMessagesReturnsEmptyList() {
        val sample = listOf(msg(1L, "Hello world"))
        assertTrue(findMatchingMessageIds(sample, "").isEmpty())
        assertTrue(findMatchingMessageIds(sample, "   \n\t ").isEmpty())
        assertTrue(findMatchingMessageIds(emptyList(), "hello").isEmpty())
    }

    @Test fun matchesCaseInsensitivelyAcrossTextThoughtsAndAttachments() {
        val mText = msg(10L, "Migrating Room Database")
        val mThoughts = msg(
            id = 20L,
            text = "Here is the answer.",
            thoughts = "Need to verify FTS4 index rebuild",
            role = MessageEntity.ROLE_MODEL,
        )
        val mAttName = msg(
            id = 30L,
            text = "See attached",
            attachments = listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "Architecture_Diagram.JPG", path = "a.jpg")),
        )
        val mAttText = msg(
            id = 40L,
            text = "Summary",
            attachments = listOf(AttachmentEntity(kind = AttachmentEntity.KIND_DOCUMENT, name = "notes.txt", text = "Quarterly Budget Forecast")),
        )
        val all = listOf(mText, mThoughts, mAttName, mAttText)

        assertEquals(listOf(10L), findMatchingMessageIds(all, "  ROOM "))
        assertEquals(listOf(20L), findMatchingMessageIds(all, "fts4"))
        assertEquals(listOf(30L), findMatchingMessageIds(all, "diagram.jpg"))
        assertEquals(listOf(40L), findMatchingMessageIds(all, "FORECAST"))
    }

    @Test fun requiresAllTokensAcrossFieldsAndPreservesMessageOrder() {
        val firstChrono = msg(
            id = 50L,
            text = "Check Kotlin migration",
            thoughts = "Compare Room schema v5",
            role = MessageEntity.ROLE_MODEL,
        )
        val partialOnly = msg(
            id = 20L,
            text = "Kotlin only",
        )
        val secondChrono = msg(
            id = 10L,
            text = "Review attachment",
            attachments = listOf(
                AttachmentEntity(
                    kind = AttachmentEntity.KIND_DOCUMENT,
                    name = "kotlin_notes.md",
                    text = "Updated Room migration steps for C++ JNI bridge 100%",
                ),
            ),
        )
        // Input order is intentionally 50 -> 20 -> 10 to verify chronological list order is preserved.
        val messages = listOf(firstChrono, partialOnly, secondChrono)

        assertEquals(listOf(50L, 10L), findMatchingMessageIds(messages, "  kotlin \t room   migration  "))
        assertEquals(listOf(10L), findMatchingMessageIds(messages, "c++ 100% notes.md"))
        assertTrue(findMatchingMessageIds(messages, "kotlin nonexistent").isEmpty())
    }
}
