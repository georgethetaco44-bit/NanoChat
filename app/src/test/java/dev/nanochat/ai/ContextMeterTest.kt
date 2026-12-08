package dev.nanochat.ai

import dev.nanochat.chat.ContextCompactor
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextMeterTest {
    private fun userMsg(
        text: String,
        attachments: List<AttachmentEntity> = emptyList(),
        id: Long = 0L,
    ) = MessageWithAttachments(
        message = MessageEntity(
            id = id,
            conversationId = 1,
            role = MessageEntity.ROLE_USER,
            text = text,
        ),
        attachments = attachments,
    )

    private fun modelMsg(
        text: String,
        status: String = MessageEntity.STATUS_DONE,
        id: Long = 0L,
    ) = MessageWithAttachments(
        message = MessageEntity(
            id = id,
            conversationId = 1,
            role = MessageEntity.ROLE_MODEL,
            text = text,
            status = status,
        ),
        attachments = emptyList(),
    )

    @Test fun computesEffectiveBudgetFromModeCapAndModelTokenLimit() {
        val defaultBudget = estimateContextUsage(
            messages = emptyList(),
            mode = NanoMode.FULL,
            modelTokenLimit = null,
            systemPrompt = null,
        )
        // DEFAULT_TOKEN_LIMIT = 4000 -> 4000 - 1024 = 2976
        assertEquals(2976, defaultBudget.budgetTokens)

        val fast32k = estimateContextUsage(
            messages = emptyList(),
            mode = NanoMode.FAST,
            modelTokenLimit = 32_768,
            systemPrompt = null,
        )
        assertEquals(8_000, fast32k.budgetTokens)

        val full32k = estimateContextUsage(
            messages = emptyList(),
            mode = NanoMode.FULL,
            modelTokenLimit = 32_768,
            systemPrompt = null,
        )
        assertEquals(24_000, full32k.budgetTokens)
    }

    @Test fun countsTextSystemPromptDocumentsAndImages() {
        val images = (1..5).map { idx ->
            AttachmentEntity(
                kind = AttachmentEntity.KIND_IMAGE,
                name = "img$idx.jpg",
                path = "/data/user/0/dev.nanochat/files/attachments/img$idx.jpg",
            )
        }
        val doc = AttachmentEntity(
            kind = AttachmentEntity.KIND_DOCUMENT,
            name = "readme.txt",
            text = "a".repeat(350),
        )
        val usage = estimateContextUsage(
            messages = listOf(
                userMsg(text = "Hello Nano", attachments = images + doc),
            ),
            mode = NanoMode.FULL,
            modelTokenLimit = 32_768,
            systemPrompt = "s".repeat(70),
        )
        // 4 images kept (MAX_IMAGES_PER_REQUEST = 4) * 270 = 1080 tokens + system (20 tokens) + doc & text (> 100 tokens)
        assertTrue("Expected usedTokens >= 1200, got ${usage.usedTokens}", usage.usedTokens >= 1200)
        assertEquals(0, usage.trimmedTurns)
    }

    @Test fun countsTrimmedTurnsAndDropsOrphanLeadingModelTurn() {
        // Each 3500-char message is ~1000 tokens. With modelTokenLimit = 3024 -> budget = 2000 tokens.
        val messages = listOf(
            userMsg("u".repeat(3500)),   // turn 0 (~1000 tok)
            modelMsg("m".repeat(3500)),  // turn 1 (~1000 tok)
            userMsg("u".repeat(1750)),   // turn 2 (~500 tok)
            modelMsg("m".repeat(1750)),  // turn 3 (~500 tok)
            userMsg("u".repeat(1750)),   // turn 4 (~500 tok)
        )
        val usage = estimateContextUsage(
            messages = messages,
            mode = NanoMode.FULL,
            modelTokenLimit = 3024,
            systemPrompt = null,
        )
        assertEquals(2000, usage.budgetTokens)
        // Dropping turn 0 leaves turns 1..4 (~2500 tok > 2000), so turn 1 is also dropped;
        // even if turn 1 fit, an orphan leading MODEL turn must be skipped to start at turn 2 (USER).
        assertEquals(2, usage.trimmedTurns)
        assertEquals(1500, usage.usedTokens)
    }

    @Test fun clampsFractionAndFormatsTokenCounts() {
        assertEquals(0f, ContextUsage(usedTokens = 0, budgetTokens = 0, trimmedTurns = 0).fraction, 0.0001f)
        assertEquals(1f, ContextUsage(usedTokens = 5000, budgetTokens = 2000, trimmedTurns = 0).fraction, 0.0001f)
        assertEquals(0.5f, ContextUsage(usedTokens = 1000, budgetTokens = 2000, trimmedTurns = 0).fraction, 0.0001f)

        assertEquals("0", formatTokenCount(-10))
        assertEquals("450", formatTokenCount(450))
        assertEquals("1.2k", formatTokenCount(1200))
        assertEquals("8k", formatTokenCount(8000))
        assertEquals("24k", formatTokenCount(24_000))
    }

    @Test fun includesExtraImageCountEvenOnEmptyChat() {
        val baseline = estimateContextUsage(
            messages = emptyList(),
            mode = NanoMode.FULL,
            modelTokenLimit = 32_768,
            systemPrompt = "System prompt",
            extraImageCount = 0,
        )
        val withTwoExtra = estimateContextUsage(
            messages = emptyList(),
            mode = NanoMode.FULL,
            modelTokenLimit = 32_768,
            systemPrompt = "System prompt",
            extraImageCount = 2,
        )
        assertEquals(baseline.usedTokens + 2 * IMAGE_TOKENS, withTwoExtra.usedTokens)
        assertEquals(0, withTwoExtra.trimmedTurns)

        val negativeIgnored = estimateContextUsage(
            messages = emptyList(),
            mode = NanoMode.FULL,
            modelTokenLimit = 32_768,
            systemPrompt = "System prompt",
            extraImageCount = -3,
        )
        assertEquals(baseline.usedTokens, negativeIgnored.usedTokens)
    }

    @Test fun excludesMessagesBeforeCompactionCutoffAndIncludesCutoffMessage() {
        val compactedImage = AttachmentEntity(
            kind = AttachmentEntity.KIND_IMAGE,
            name = "old.jpg",
            path = "/tmp/old.jpg",
        )
        val messages = listOf(
            userMsg("u".repeat(3500), attachments = listOf(compactedImage), id = 10L),
            modelMsg("m".repeat(3500), id = 20L),
            userMsg("a".repeat(350), id = 30L),
            modelMsg("b".repeat(350), id = 40L),
        )

        // Without compaction under 3024 limit (budget 2000), first 2 messages are trimmed.
        val uncompacted = estimateContextUsage(
            messages = messages,
            mode = NanoMode.FULL,
            modelTokenLimit = 3024,
            systemPrompt = null,
        )
        assertEquals(2, uncompacted.trimmedTurns)
        assertEquals(200, uncompacted.usedTokens)

        // With cutoff at 30L, messages 10L and 20L (plus the old image) are excluded before turn building.
        val compacted = estimateContextUsage(
            messages = messages,
            mode = NanoMode.FULL,
            modelTokenLimit = 3024,
            systemPrompt = null,
            compactedBeforeMessageId = 30L,
        )
        assertEquals(0, compacted.trimmedTurns)
        assertEquals(200, compacted.usedTokens)

        // Unknown cutoff safely falls back to counting all messages.
        val missingCutoff = estimateContextUsage(
            messages = messages,
            mode = NanoMode.FULL,
            modelTokenLimit = 3024,
            systemPrompt = null,
            compactedBeforeMessageId = 999L,
        )
        assertEquals(uncompacted, missingCutoff)
    }

    @Test fun countsCompactedMemoryInSystemPromptTokens() {
        val messages = listOf(
            userMsg("u".repeat(3500), id = 1L),
            modelMsg("m".repeat(3500), id = 2L),
            userMsg("a".repeat(350), id = 3L),
            modelMsg("b".repeat(350), id = 4L),
        )
        val basePrompt = "b".repeat(70)
        val systemWithMemory = ContextCompactor.withCompactedMemory(basePrompt, "s".repeat(350))!!

        val withoutMemory = estimateContextUsage(
            messages = messages,
            mode = NanoMode.FULL,
            modelTokenLimit = 32_768,
            systemPrompt = basePrompt,
            compactedBeforeMessageId = 3L,
        )
        val withMemory = estimateContextUsage(
            messages = messages,
            mode = NanoMode.FULL,
            modelTokenLimit = 32_768,
            systemPrompt = systemWithMemory,
            compactedBeforeMessageId = 3L,
        )

        val expectedWithMemory = ((systemWithMemory.length + 700) / PromptFormat.CHARS_PER_TOKEN).toInt()
        assertEquals(220, withoutMemory.usedTokens)
        assertEquals(expectedWithMemory, withMemory.usedTokens)
        assertTrue(withMemory.usedTokens > withoutMemory.usedTokens + 100)
        assertEquals(0, withMemory.trimmedTurns)
    }
}
