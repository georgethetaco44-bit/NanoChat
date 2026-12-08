package dev.nanochat.data

private val WHITESPACE = Regex("\\s+")

/**
 * Finds IDs (preserving chronological [messages] order) of messages where every whitespace-delimited
 * query token appears case-insensitively across message text, thoughts, or attachment names/text.
 */
fun findMatchingMessageIds(messages: List<MessageWithAttachments>, query: String): List<Long> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return emptyList()
    val tokens = trimmed.split(WHITESPACE).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return emptyList()

    return messages
        .filter { item -> tokens.all { token -> item.containsToken(token) } }
        .map { it.message.id }
}

private fun MessageWithAttachments.containsToken(token: String): Boolean =
    message.text.contains(token, ignoreCase = true) ||
        message.thoughts?.contains(token, ignoreCase = true) == true ||
        attachments.any { att ->
            att.name.contains(token, ignoreCase = true) ||
                att.text?.contains(token, ignoreCase = true) == true
        }
