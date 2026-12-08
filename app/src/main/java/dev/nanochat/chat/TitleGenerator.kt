package dev.nanochat.chat

import dev.nanochat.ai.GenerationOptions
import dev.nanochat.ai.NanoEngine
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.data.ChatRepository
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.settings.SettingsStore
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MAX_RAW_TITLE_CHARS = 80
private const val MAX_TITLE_CHARS = 48
private const val MIN_TITLE_CHARS = 2
private const val TITLE_SNIPPET_CHARS = 600

private val WHITESPACE = Regex("\\s+")
private val MARKDOWN_PREFIX = Regex("^[#\\-*]+\\s*")
private val TITLE_PREFIX = Regex("^(?:chat\\s+)?title\\s*:\\s*", RegexOption.IGNORE_CASE)

private const val TITLE_SYSTEM_PROMPT =
    "Write a concise 3 to 5 word title for this conversation in the same language as the user's message. " +
        "Return only the title text without quotes, prefixes, markdown, or trailing punctuation."

fun cleanGeneratedTitle(raw: String): String? {
    var line = raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    if (line.isEmpty()) return null

    line = line.replace(WHITESPACE, " ").trim()

    var prev: String
    do {
        prev = line
        line = line.replace(MARKDOWN_PREFIX, "").trim()
        line = line.replace(TITLE_PREFIX, "").trim()
        line = stripSurroundingMarkup(line).trim()
        line = line.trimEnd { it == ':' || it == '.' }.trim()
    } while (line != prev)

    line = line.replace(WHITESPACE, " ").trim()
    if (line.length < MIN_TITLE_CHARS || line.length > MAX_RAW_TITLE_CHARS) return null

    val clamped = clampTitleAtWordBoundary(line, MAX_TITLE_CHARS)
        .trimEnd { it == ':' || it == '.' }
        .trim()
    return clamped.takeIf { it.length >= MIN_TITLE_CHARS }
}

private fun stripSurroundingMarkup(s: String): String {
    if (s.length < 2) return s
    if (s.startsWith("**") && s.endsWith("**") && s.length > 4) {
        return s.substring(2, s.length - 2)
    }
    if (s.startsWith("__") && s.endsWith("__") && s.length > 4) {
        return s.substring(2, s.length - 2)
    }
    val first = s.first()
    val last = s.last()
    val matched = when (first) {
        '"' -> last == '"'
        '\'' -> last == '\''
        '`' -> last == '`'
        '*' -> last == '*' && s.length > 2
        '\u201C', '\u201D' -> last == '\u201C' || last == '\u201D'
        '\u2018', '\u2019' -> last == '\u2018' || last == '\u2019'
        else -> false
    }
    return if (matched) s.substring(1, s.length - 1) else s
}

private fun clampTitleAtWordBoundary(s: String, maxChars: Int): String {
    if (s.length <= maxChars) return s
    if (s[maxChars].isWhitespace()) return s.substring(0, maxChars).trimEnd()
    val lastSpace = s.lastIndexOf(' ', maxChars - 1)
    if (lastSpace >= 12) return s.substring(0, lastSpace).trimEnd()
    return s.substring(0, maxChars).trimEnd()
}

/**
 * Generates short on-device conversation titles via [NanoMode.FAST] after the first reply,
 * respecting user renames and skipping silently when the model is unavailable.
 */
class TitleGenerator(
    private val repo: ChatRepository,
    private val engine: NanoEngine,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val mutex = Mutex()
    private val jobLock = Any()
    private val jobs = HashMap<Long, Job>()
    private var activeJob: Job? = null
    private var activeConversationId: Long? = null

    fun cancelActive() {
        synchronized(jobLock) {
            activeJob?.cancel()
            jobs.values.forEach { it.cancel() }
            jobs.clear()
        }
    }

    fun cancelForConversation(conversationId: Long) {
        synchronized(jobLock) {
            jobs.remove(conversationId)?.cancel()
            if (activeConversationId == conversationId) {
                activeJob?.cancel()
            }
        }
    }

    fun scheduleTitleIfNeeded(conversationId: Long) {
        synchronized(jobLock) {
            jobs.remove(conversationId)?.cancel()
            val job = scope.launch {
                try {
                    generateIfNeeded(conversationId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort background title generation must never fail chat.
                }
            }
            jobs[conversationId] = job
            job.invokeOnCompletion {
                synchronized(jobLock) {
                    if (jobs[conversationId] === job) {
                        jobs.remove(conversationId)
                    }
                }
            }
        }
    }

    private suspend fun generateIfNeeded(conversationId: Long) {
        if (!settings.current().autoTitleEnabled) return
        val initialConv = repo.conversationOnce(conversationId) ?: return
        if (initialConv.titleCustomized || initialConv.titleAutoGenerated) return
        if (!hasFirstExchange(repo.messagesOnce(conversationId))) return

        mutex.withLock {
            val currentJob = coroutineContext[Job]
            synchronized(jobLock) {
                activeJob = currentJob
                activeConversationId = conversationId
            }
            try {
                val s = settings.current()
                if (!s.autoTitleEnabled) return@withLock

                val conv = repo.conversationOnce(conversationId) ?: return@withLock
                if (conv.titleCustomized || conv.titleAutoGenerated) return@withLock

                val messages = repo.messagesOnce(conversationId)
                val exchange = firstExchange(messages) ?: return@withLock

                if (!engine.info(NanoMode.FAST, s.preferPreview).isReady) return@withLock

                val userSnippet = PromptFormat.clamp(formatUserSnippet(exchange.first), TITLE_SNIPPET_CHARS).first
                val modelSnippet = PromptFormat.clamp(exchange.second.message.text.trim(), TITLE_SNIPPET_CHARS).first
                val prompt = "User: $userSnippet\nAssistant: $modelSnippet"

                var generated = ""
                engine.stream(
                    history = listOf(Turn(Role.USER, prompt)),
                    options = GenerationOptions(
                        mode = NanoMode.FAST,
                        thinking = false,
                        systemPrompt = TITLE_SYSTEM_PROMPT,
                        temperature = 0.3f,
                        maxOutputTokens = 24,
                    ),
                    preferPreview = s.preferPreview,
                    search = null,
                ).collect { snap ->
                    generated = snap.text
                }

                val title = cleanGeneratedTitle(generated) ?: return@withLock
                repo.applyAutoTitle(conversationId, title)
            } finally {
                synchronized(jobLock) {
                    if (activeJob === currentJob) {
                        activeJob = null
                        activeConversationId = null
                    }
                }
            }
        }
    }

    private fun hasFirstExchange(messages: List<MessageWithAttachments>): Boolean =
        firstExchange(messages) != null

    private fun firstExchange(
        messages: List<MessageWithAttachments>,
    ): Pair<MessageWithAttachments, MessageWithAttachments>? {
        val firstUser = messages.firstOrNull {
            it.message.isUser &&
                it.message.status != MessageEntity.STATUS_ERROR &&
                (it.message.text.isNotBlank() || it.attachments.isNotEmpty())
        } ?: return null
        val firstModel = messages.firstOrNull {
            !it.message.isUser &&
                it.message.status != MessageEntity.STATUS_ERROR &&
                it.message.text.isNotBlank()
        } ?: return null
        return firstUser to firstModel
    }

    private fun formatUserSnippet(userMsg: MessageWithAttachments): String {
        val body = userMsg.message.text.trim()
        if (userMsg.attachments.isEmpty()) return body
        val names = userMsg.attachments.joinToString(", ") { att ->
            att.name.ifBlank { if (att.isImage) "image" else "document" }
        }
        return if (body.isEmpty()) "[Attached: $names]" else "$body [Attached: $names]"
    }

    companion object {
        fun cleanGeneratedTitle(raw: String): String? =
            dev.nanochat.chat.cleanGeneratedTitle(raw)
    }
}
