package dev.nanochat.ai

import dev.nanochat.chat.ContextCompactor
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments

const val DEFAULT_TOKEN_LIMIT = 4000
const val OUTPUT_RESERVE = 1024

data class ContextUsage(
    val usedTokens: Int,
    val budgetTokens: Int,
    val trimmedTurns: Int,
) {
    val fraction: Float
        get() = (usedTokens.toFloat() / budgetTokens.coerceAtLeast(1)).coerceIn(0f, 1f)
}

fun estimateContextUsage(
    messages: List<MessageWithAttachments>,
    mode: NanoMode,
    modelTokenLimit: Int?,
    systemPrompt: String?,
    extraImageCount: Int = 0,
    compactedBeforeMessageId: Long? = null,
): ContextUsage {
    val limit = (modelTokenLimit ?: DEFAULT_TOKEN_LIMIT).coerceAtLeast(1)
    val budgetTokens = minOf(
        mode.historyCap,
        (limit - OUTPUT_RESERVE).coerceAtLeast(limit / 3),
    ).coerceAtLeast(1)

    val activeMessages = if (compactedBeforeMessageId != null) {
        ContextCompactor.filterMessagesAfterCompaction(messages, compactedBeforeMessageId)
    } else {
        messages
    }
    val usable = activeMessages.filter {
        it.message.status != MessageEntity.STATUS_ERROR &&
            (it.message.text.isNotBlank() || it.attachments.isNotEmpty())
    }
    val docBudget = PromptFormat.documentCharBudget(mode.historyCap)
    var imagesLeft = MAX_IMAGES_PER_REQUEST
    val turnsDeque = ArrayDeque<Turn>()
    for (m in usable.asReversed()) {
        if (!m.message.isUser) {
            turnsDeque.addFirst(Turn(Role.MODEL, m.message.text))
            continue
        }
        val images = m.attachments.mapNotNull { att ->
            att.path?.takeIf { att.isImage && it.isNotBlank() }
        }
        val keep = images.take(imagesLeft)
        imagesLeft -= keep.size
        val docs = m.attachments
            .filter { !it.isImage }
            .map { PromptFormat.Document(it.name, it.text.orEmpty(), it.truncated) }
        var text = PromptFormat.withDocuments(m.message.text, docs, docBudget)
        if (m.message.text.isBlank() && docs.isEmpty() && keep.isNotEmpty()) {
            text = "Describe the attached image."
        }
        if (keep.size < images.size) {
            text += "\n[${images.size - keep.size} earlier image(s) omitted]"
        }
        turnsDeque.addFirst(Turn(Role.USER, text, keep))
    }
    val turns = turnsDeque.toList()

    val systemChars = systemPrompt?.trim()?.length ?: 0
    val extraImageChars = extraImageCount.coerceAtLeast(0) * IMAGE_TOKENS * PromptFormat.CHARS_PER_TOKEN
    val baseChars = systemChars + extraImageChars

    fun estimateTokens(fromIndex: Int): Int {
        var chars = baseChars
        for (i in fromIndex until turns.size) {
            chars += turns[i].text.length + turns[i].images.size * IMAGE_TOKENS * PromptFormat.CHARS_PER_TOKEN
        }
        return (chars / PromptFormat.CHARS_PER_TOKEN).toInt()
    }

    if (turns.isEmpty()) {
        return ContextUsage(
            usedTokens = (baseChars / PromptFormat.CHARS_PER_TOKEN).toInt(),
            budgetTokens = budgetTokens,
            trimmedTurns = 0,
        )
    }

    var start = 0
    while (start < turns.lastIndex && estimateTokens(start) > budgetTokens) start++
    while (start < turns.lastIndex && turns[start].role != Role.USER) start++

    return ContextUsage(
        usedTokens = estimateTokens(start),
        budgetTokens = budgetTokens,
        trimmedTurns = start,
    )
}

fun formatTokenCount(tokens: Int): String {
    val clamped = tokens.coerceAtLeast(0)
    if (clamped < 1_000) return clamped.toString()
    val tenths = (clamped + 50) / 100
    return if (tenths % 10 == 0) {
        "${tenths / 10}k"
    } else {
        "${tenths / 10}.${tenths % 10}k"
    }
}
