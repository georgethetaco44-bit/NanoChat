package dev.nanochat.chat

import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompactorTest {
    private fun msg(
        id: Long,
        role: String,
        text: String,
        status: String = MessageEntity.STATUS_DONE,
        attachments: List<AttachmentEntity> = emptyList(),
    ) = MessageWithAttachments(
        message = MessageEntity(
            id = id,
            conversationId = 1L,
            role = role,
            text = text,
            status = status,
        ),
        attachments = attachments,
    )

    private fun userMsg(
        id: Long,
        text: String,
        status: String = MessageEntity.STATUS_DONE,
        attachments: List<AttachmentEntity> = emptyList(),
    ) = msg(id, MessageEntity.ROLE_USER, text, status, attachments)

    private fun modelMsg(
        id: Long,
        text: String,
        status: String = MessageEntity.STATUS_DONE,
    ) = msg(id, MessageEntity.ROLE_MODEL, text, status)

    @Test fun withCompactedMemoryReturnsBasePromptWhenSummaryNullOrBlank() {
        assertNull(ContextCompactor.withCompactedMemory(null, null))
        assertEquals("", ContextCompactor.withCompactedMemory("", "   "))
        assertEquals("Be concise.", ContextCompactor.withCompactedMemory("Be concise.", null))
        assertEquals("Be concise.", withCompactedMemory("Be concise.", "\n\t "))
    }

    @Test fun withCompactedMemoryPrependsOrStandaloneFormatsMemoryBlock() {
        assertEquals(
            "Earlier conversation summary (for context):\n• User prefers Kotlin.",
            ContextCompactor.withCompactedMemory(null, "  • User prefers Kotlin.  "),
        )
        assertEquals(
            "Earlier conversation summary (for context):\n• User prefers Kotlin.",
            withCompactedMemory("   ", "• User prefers Kotlin."),
        )
        assertEquals(
            "Be concise.\n\nEarlier conversation summary (for context):\n• User prefers Kotlin.",
            ContextCompactor.withCompactedMemory("  Be concise.  ", "  • User prefers Kotlin.  "),
        )
    }

    @Test fun filterMessagesAfterCompactionHandlesNullMissingAndInclusiveCutoff() {
        val m1 = userMsg(10L, "U1")
        val m2 = modelMsg(20L, "M1")
        val m3 = userMsg(30L, "U2")
        val m4 = modelMsg(40L, "M2")
        val all = listOf(m1, m2, m3, m4)

        assertEquals(all, ContextCompactor.filterMessagesAfterCompaction(all, null))
        assertEquals(all, filterMessagesAfterCompaction(all, 999L))
        assertEquals(all, filterMessagesAfterCompaction(all, 10L))
        assertEquals(listOf(m3, m4), ContextCompactor.filterMessagesAfterCompaction(all, 30L))
        assertEquals(listOf(m4), filterMessagesAfterCompaction(all, 40L))
        assertEquals(emptyList<MessageWithAttachments>(), filterMessagesAfterCompaction(emptyList(), 10L))
    }

    @Test fun selectCompactionSplitRequiresAtLeastKeepRecentPlusTwoUsableMessages() {
        val fiveUsablePlusNoise = listOf(
            userMsg(1L, "U1"),
            modelMsg(2L, "M1"),
            modelMsg(3L, "Error ignored", status = MessageEntity.STATUS_ERROR),
            userMsg(4L, "   "), // blank ignored
            userMsg(5L, "U2"),
            modelMsg(6L, "M2"),
            userMsg(7L, "U3"),
        )
        assertNull(ContextCompactor.selectCompactionSplit(fiveUsablePlusNoise))
    }

    @Test fun selectCompactionSplitSplitsOnExactUserBoundaryAndCountsAttachmentsAsUsable() {
        val imageAtt = AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "pic.jpg", path = "pic.jpg")
        val messages = listOf(
            userMsg(1L, "", attachments = listOf(imageAtt)), // usable via attachment
            modelMsg(2L, "It shows a diagram."),
            userMsg(3L, "U2"),
            modelMsg(4L, "M2"),
            userMsg(5L, "U3"),
            modelMsg(6L, "M3"),
        )
        val split = selectCompactionSplit(messages, keepRecentMessages = 4)
        assertNotNull(split)
        val (older, cutoffId) = split!!
        assertEquals(listOf(1L, 2L), older.map { it.message.id })
        assertEquals(3L, cutoffId)

        val remaining = filterMessagesAfterCompaction(messages, cutoffId)
        assertEquals(listOf(3L, 4L, 5L, 6L), remaining.map { it.message.id })
        assertTrue(remaining.first().message.isUser)
    }

    @Test fun selectCompactionSplitWalksBackToKeepUserStartWithoutDroppingBelowKeepRecent() {
        val messages = listOf(
            userMsg(1L, "U1"),
            modelMsg(2L, "M1"),
            userMsg(3L, "U2"),
            modelMsg(4L, "M2"),
            userMsg(5L, "U3"),
            modelMsg(6L, "M3"),
            userMsg(7L, "U4"),
        )
        // 7 usable, keepRecent = 4 -> index 3 is M2 (MODEL), so walks back to index 2 (U2).
        val split = ContextCompactor.selectCompactionSplit(messages, keepRecentMessages = 4)
        assertNotNull(split)
        val (older, cutoffId) = split!!
        assertEquals(listOf(1L, 2L), older.map { it.message.id })
        assertEquals(3L, cutoffId)

        val active = ContextCompactor.filterMessagesAfterCompaction(messages, cutoffId)
        assertEquals(5, active.size)
        assertTrue(active.first().message.isUser)
    }

    @Test fun selectCompactionSplitReturnsNullWhenNoUserBoundaryLeavesTwoOlderMessages() {
        val messages = listOf(
            userMsg(1L, "U1"),
            modelMsg(2L, "M1"),
            modelMsg(3L, "M2"),
            modelMsg(4L, "M3"),
            userMsg(5L, "U2"),
            modelMsg(6L, "M4"),
        )
        // maxCutoff = 6 - 4 = 2 (M2). Indices 2 (MODEL), 1 (MODEL), 0 (< 2) -> no valid split.
        assertNull(ContextCompactor.selectCompactionSplit(messages, keepRecentMessages = 4))
    }

    @Test fun selectCompactionSplitSupportsSequentialCompactions() {
        val messages = listOf(
            userMsg(1L, "U1"),
            modelMsg(2L, "M1"),
            userMsg(3L, "U2"),
            modelMsg(4L, "M2"),
            userMsg(5L, "U3"),
            modelMsg(6L, "M3"),
            userMsg(7L, "U4"),
            modelMsg(8L, "M4"),
            userMsg(9L, "U5"),
            modelMsg(10L, "M5"),
        )
        val firstSplit = ContextCompactor.selectCompactionSplit(messages, keepRecentMessages = 4)!!
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), firstSplit.first.map { it.message.id })
        assertEquals(7L, firstSplit.second)

        val afterFirst = ContextCompactor.filterMessagesAfterCompaction(messages, firstSplit.second)
        assertEquals(listOf(7L, 8L, 9L, 10L), afterFirst.map { it.message.id })
        // Not enough active turns yet for another split.
        assertNull(ContextCompactor.selectCompactionSplit(afterFirst, keepRecentMessages = 4))

        val extended = messages + listOf(userMsg(11L, "U6"), modelMsg(12L, "M6"))
        val activeAfterExtended = ContextCompactor.filterMessagesAfterCompaction(extended, firstSplit.second)
        val secondSplit = ContextCompactor.selectCompactionSplit(activeAfterExtended, keepRecentMessages = 4)!!
        assertEquals(listOf(7L, 8L), secondSplit.first.map { it.message.id })
        assertEquals(9L, secondSplit.second)
    }

    @Test fun buildCompactionTranscriptPreservesPriorSummaryWithinBudget() {
        val older = listOf(
            userMsg(1L, "Let's switch to Room v5."),
            modelMsg(2L, "Added compactedSummary column."),
        )
        val transcript = ContextCompactor.buildCompactionTranscript(
            olderMessages = older,
            existingSummary = "Earlier we chose Kotlin 2.0.",
            maxChars = 500,
        )
        assertTrue(transcript.length <= 500)
        assertTrue(transcript.contains("Previous summary:\nEarlier we chose Kotlin 2.0."))
        assertTrue(transcript.contains("User: Let's switch to Room v5."))
        assertTrue(transcript.contains("Assistant: Added compactedSummary column."))

        val overflowOlder = listOf(
            userMsg(3L, "First long turn " + "a".repeat(250)),
            modelMsg(4L, "Second long turn " + "b".repeat(250)),
            userMsg(5L, "Final decision"),
            modelMsg(6L, "Confirmed final decision."),
        )
        val bounded = ContextCompactor.buildCompactionTranscript(
            olderMessages = overflowOlder,
            existingSummary = "Prior memory note.",
            maxChars = 240,
        )
        assertTrue(bounded.length <= 240)
        assertTrue(bounded.contains("Prior memory note."))
        assertFalse(bounded.contains("First long turn"))
    }

    @Test fun fallbackMergedSummaryCombinesPreviousAndNewWithinMaxChars() {
        val older = listOf(
            userMsg(1L, "Question about caching"),
            modelMsg(2L, "Use session cache setting."),
        )
        val merged = ContextCompactor.fallbackMergedSummary(
            olderMessages = older,
            existingSummary = "• Project uses Room database.",
            maxChars = 220,
        )
        assertTrue(merged.length <= 220)
        assertTrue(merged.contains("Project uses Room database."))
        assertTrue(merged.contains("Question about caching"))
        assertTrue(merged.contains("Use session cache setting."))

        val longMerged = ContextCompactor.mergeFallbackSummary(
            existingSummary = "• " + "x".repeat(400),
            newFallback = "- User: " + "y".repeat(400),
            maxChars = 200,
        )
        assertTrue(longMerged.length <= 200)
        assertTrue(longMerged.contains("x"))
        assertTrue(longMerged.contains("y"))
    }
}
