package dev.nanochat.chat

import dev.nanochat.ai.NanoMode
import dev.nanochat.data.ConversationEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.data.SourcesJson

fun formatConversationMarkdown(
    conversation: ConversationEntity,
    messages: List<MessageWithAttachments>,
    includeThoughts: Boolean = false,
): String {
    val title = conversation.title.trim().ifEmpty { "New chat" }
    val modeLabel = NanoMode.parse(conversation.mode).label
    val metaParts = buildList {
        add("Nano $modeLabel")
        if (conversation.thinking) add("thinking")
        if (conversation.webSearch) add("web")
    }

    val sections = mutableListOf<String>()
    sections += "# $title\n\n_${metaParts.joinToString(" \u00b7 ")}_"

    for (mw in messages) {
        val m = mw.message
        val hasThoughts = includeThoughts && !m.thoughts.isNullOrBlank()
        val hasError = m.status == MessageEntity.STATUS_ERROR && !m.error.isNullOrBlank()
        if (m.text.isBlank() && mw.attachments.isEmpty() && !hasThoughts && !hasError) continue

        if (m.isUser) {
            val blocks = mutableListOf("## You")
            if (mw.attachments.isNotEmpty()) {
                blocks += mw.attachments.joinToString("\n") { att ->
                    if (att.isImage) {
                        "*Attached image: ${att.name}*"
                    } else {
                        val suffix = if (att.truncated) " (truncated)" else ""
                        "*Attached file: ${att.name}$suffix*"
                    }
                }
            }
            if (m.text.isNotBlank()) {
                blocks += m.text.trim()
            }
            sections += blocks.joinToString("\n\n")
        } else {
            val blocks = mutableListOf("## Nano")
            if (hasThoughts) {
                blocks += "<details><summary>Thoughts</summary>\n${m.thoughts!!.trim()}\n</details>"
            }
            if (m.text.isNotBlank()) {
                blocks += m.text.trim()
            }
            when (m.status) {
                MessageEntity.STATUS_ERROR -> {
                    val errText = (m.error ?: "Something went wrong.").trim()
                    blocks += "> **Error:** $errText"
                }
                MessageEntity.STATUS_STOPPED -> {
                    blocks += "_Stopped_"
                }
            }
            val sources = SourcesJson.decode(m.sources)
            if (sources.isNotEmpty()) {
                blocks += buildString {
                    append("**Sources**")
                    if (!m.searchQuery.isNullOrBlank()) {
                        append(" (_\u201c${m.searchQuery.trim()}\u201d_)")
                    }
                    append('\n')
                    sources.forEachIndexed { idx, s ->
                        val label = s.title.trim().ifEmpty { s.url.trim() }
                        append("[${idx + 1}] [$label](${s.url.trim()})")
                        if (idx < sources.lastIndex) append('\n')
                    }
                }
            }
            sections += blocks.joinToString("\n\n")
        }
    }

    return sections.joinToString("\n\n") + "\n"
}

private val UNSAFE_FILENAME_CHARS = Regex("[^A-Za-z0-9._-]+")
private val TRIM_CHARS = charArrayOf('-', '_', '.')

fun suggestedFileName(title: String): String {
    val withoutExt = title.trim().let {
        if (it.endsWith(".md", ignoreCase = true)) it.dropLast(3) else it
    }
    val slug = UNSAFE_FILENAME_CHARS
        .replace(withoutExt, "-")
        .trim(*TRIM_CHARS)
        .take(48)
        .trim(*TRIM_CHARS)
        .ifEmpty { "nanochat" }
    return "$slug.md"
}
