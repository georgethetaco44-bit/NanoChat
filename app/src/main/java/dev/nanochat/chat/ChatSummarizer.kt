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
import dev.nanochat.data.ProjectRepository
import dev.nanochat.settings.SettingsStore
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

const val MAX_TRANSCRIPT_CHARS = 10_000
const val MAX_SUMMARY_CHARS = 1_600

private const val SUMMARY_SYSTEM_PROMPT =
    "Summarize this conversation into concise factual notes for a project notebook. " +
        "Capture key decisions, facts, questions answered, file or code details, and open items. " +
        "Use short bullet points and omit filler or greetings."

private fun isUsableForSummary(m: MessageWithAttachments): Boolean =
    m.message.status != MessageEntity.STATUS_ERROR &&
        (m.message.text.isNotBlank() || m.attachments.isNotEmpty())

private fun formatTranscriptTurn(m: MessageWithAttachments): String {
    val body = m.message.text.trim()
    val attachNote = if (m.attachments.isNotEmpty()) {
        val names = m.attachments.joinToString(", ") { att ->
            att.name.ifBlank { if (att.isImage) "image" else "document" }
        }
        "[Attached: $names]"
    } else {
        ""
    }
    return if (m.message.isUser) {
        val content = listOf(body, attachNote).filter { it.isNotEmpty() }.joinToString(" ")
        "User: $content"
    } else {
        "Assistant: $body"
    }
}

/**
 * Formats [messages] (excluding errors and empty turns) from newest backwards up to [maxChars].
 * When older turns are omitted and [existingSummary] is non-blank, prepends the previous summary
 * before the recent turns. Returns `""` if there are no usable messages.
 */
fun buildSummaryTranscript(
    messages: List<MessageWithAttachments>,
    existingSummary: String? = null,
    maxChars: Int = MAX_TRANSCRIPT_CHARS,
): String {
    if (maxChars <= 0) return ""
    val usable = messages.filter(::isUsableForSummary)
    if (usable.isEmpty()) return ""

    val formatted = usable.map(::formatTranscriptTurn)
    val totalAllChars = formatted.sumOf { it.length } + (formatted.size - 1) * 2
    if (totalAllChars <= maxChars) {
        return formatted.joinToString("\n\n")
    }

    if (formatted.size == 1) {
        return PromptFormat.clamp(formatted[0], maxChars).first
    }

    val trimmedSummary = existingSummary?.trim()?.takeIf { it.isNotEmpty() }
    val rawHeader = if (trimmedSummary != null) {
        "Previous summary:\n$trimmedSummary\n\nRecent turns:\n"
    } else {
        ""
    }
    val header = if (rawHeader.length <= (maxChars * 0.7).toInt()) {
        rawHeader
    } else if (trimmedSummary != null && maxChars > 60) {
        val overhead = "Previous summary:\n\n\nRecent turns:\n".length
        val allowed = ((maxChars * 0.5).toInt() - overhead).coerceAtLeast(0)
        if (allowed > 10) {
            val (clampedSummary, _) = PromptFormat.clamp(trimmedSummary, allowed)
            "Previous summary:\n$clampedSummary\n\nRecent turns:\n"
        } else {
            ""
        }
    } else {
        ""
    }

    val turnsBudget = (maxChars - header.length).coerceAtLeast(0)
    val selected = ArrayDeque<String>()
    var used = 0
    for (i in formatted.lastIndex downTo 0) {
        val turn = formatted[i]
        val sep = if (selected.isEmpty()) 0 else 2
        if (used + sep + turn.length <= turnsBudget) {
            selected.addFirst(turn)
            used += sep + turn.length
        } else {
            if (selected.isEmpty() && turnsBudget > 0) {
                val (clampedTurn, _) = PromptFormat.clamp(turn, turnsBudget)
                if (clampedTurn.isNotEmpty()) selected.addFirst(clampedTurn)
            }
            break
        }
    }

    if (selected.isEmpty()) {
        return PromptFormat.clamp(formatted.last(), maxChars).first
    }
    return header + selected.joinToString("\n\n")
}

/**
 * Deterministic concise bullet digest of recent usable exchanges when on-device AI is unavailable.
 * Returns `""` if there are no usable messages.
 */
fun buildFallbackChatSummary(
    messages: List<MessageWithAttachments>,
    maxChars: Int = MAX_SUMMARY_CHARS,
): String {
    if (maxChars <= 0) return ""
    val usable = messages.filter(::isUsableForSummary)
    if (usable.isEmpty()) return ""

    val bullets = usable.map { m ->
        val raw = m.message.text.trim().replace(Regex("\\s+"), " ")
        val (snippet, _) = PromptFormat.clamp(raw, 280)
        val attachNote = if (m.attachments.isNotEmpty()) {
            val names = m.attachments.joinToString(", ") { att ->
                att.name.ifBlank { if (att.isImage) "image" else "document" }
            }
            "[Attached: $names]"
        } else {
            ""
        }
        val body = listOf(snippet, attachNote).filter { it.isNotEmpty() }.joinToString(" ")
        val speaker = if (m.message.isUser) "User" else "Assistant"
        "- $speaker: $body"
    }

    val selected = ArrayDeque<String>()
    var used = 0
    for (i in bullets.lastIndex downTo 0) {
        val bullet = bullets[i]
        val sep = if (selected.isEmpty()) 0 else 1
        if (used + sep + bullet.length <= maxChars) {
            selected.addFirst(bullet)
            used += sep + bullet.length
        } else {
            if (selected.isEmpty()) {
                selected.addFirst(PromptFormat.clamp(bullet, maxChars).first)
            }
            break
        }
    }
    return PromptFormat.clamp(selected.joinToString("\n"), maxChars).first
}

/**
 * Coordinates background summarization of project conversations into `chat_summary` project sources.
 * Serializes AICore calls with an internal [Mutex] and yields immediately when an interactive turn starts.
 */
class NotebookSyncManager(
    private val repo: ChatRepository,
    private val projects: ProjectRepository,
    private val engine: NanoEngine,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) {
    enum class SyncOutcome { UPDATED_AI, UPDATED_FALLBACK, SKIPPED, FAILED }

    private val _syncingConversationIds = MutableStateFlow<Set<Long>>(emptySet())
    val syncingConversationIds: StateFlow<Set<Long>> = _syncingConversationIds.asStateFlow()

    private val mutex = Mutex()
    private val jobLock = Any()
    private val jobs = HashMap<Long, Job>()
    private var activeJob: Job? = null

    fun scheduleSync(projectId: Long, conversationId: Long) {
        synchronized(jobLock) {
            jobs.remove(conversationId)?.cancel()
            val job = scope.launch {
                try {
                    syncNow(projectId, conversationId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // syncNow already handles non-cancellation failures and fallback persistence.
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

    fun cancelActiveSync() {
        synchronized(jobLock) {
            activeJob?.cancel()
        }
    }

    fun cancelForConversation(conversationId: Long) {
        synchronized(jobLock) {
            jobs.remove(conversationId)?.cancel()
        }
    }

    suspend fun syncNow(projectId: Long, conversationId: Long): SyncOutcome {
        val initialConv = repo.conversationOnce(conversationId) ?: return SyncOutcome.SKIPPED
        if (initialConv.projectId != projectId) return SyncOutcome.SKIPPED
        projects.projectOnce(projectId) ?: return SyncOutcome.SKIPPED
        val initialMessages = repo.messagesOnce(conversationId)
        if (!hasUsableExchange(initialMessages)) return SyncOutcome.SKIPPED

        return mutex.withLock {
            val currentJob = coroutineContext[Job]
            synchronized(jobLock) { activeJob = currentJob }
            _syncingConversationIds.update { it + conversationId }
            try {
                val conv = repo.conversationOnce(conversationId) ?: return@withLock SyncOutcome.SKIPPED
                if (conv.projectId != projectId) return@withLock SyncOutcome.SKIPPED
                projects.projectOnce(projectId) ?: return@withLock SyncOutcome.SKIPPED

                val messages = repo.messagesOnce(conversationId)
                if (!hasUsableExchange(messages)) return@withLock SyncOutcome.SKIPPED

                val existingSummary = projects.findChatSummary(projectId, conversationId)?.text
                val transcript = buildSummaryTranscript(messages, existingSummary = existingSummary)
                if (transcript.isBlank()) return@withLock SyncOutcome.SKIPPED

                val s = settings.current()
                val summaryMode = when {
                    engine.info(NanoMode.FAST, s.preferPreview).isReady -> NanoMode.FAST
                    engine.info(NanoMode.FULL, s.preferPreview).isReady -> NanoMode.FULL
                    else -> null
                }

                if (summaryMode == null) {
                    val fallback = buildFallbackChatSummary(messages)
                    if (fallback.isBlank()) return@withLock SyncOutcome.SKIPPED
                    val saved = projects.upsertChatSummary(
                        projectId = projectId,
                        conversationId = conversationId,
                        title = conv.title,
                        summaryText = fallback,
                    )
                    return@withLock if (saved != null) SyncOutcome.UPDATED_FALLBACK else SyncOutcome.FAILED
                }

                var generated = ""
                engine.stream(
                    history = listOf(Turn(Role.USER, transcript)),
                    options = GenerationOptions(
                        mode = summaryMode,
                        thinking = false,
                        systemPrompt = SUMMARY_SYSTEM_PROMPT,
                        temperature = 0.2f,
                        maxOutputTokens = 320,
                    ),
                    preferPreview = s.preferPreview,
                    search = null,
                ).collect { snap ->
                    generated = snap.text
                }

                val cleaned = generated.trim()
                if (cleaned.isNotEmpty()) {
                    val (clamped, _) = PromptFormat.clamp(cleaned, MAX_SUMMARY_CHARS)
                    val saved = projects.upsertChatSummary(
                        projectId = projectId,
                        conversationId = conversationId,
                        title = conv.title,
                        summaryText = clamped,
                    )
                    return@withLock if (saved != null) SyncOutcome.UPDATED_AI else SyncOutcome.FAILED
                }

                val fallback = buildFallbackChatSummary(messages)
                if (fallback.isBlank()) return@withLock SyncOutcome.FAILED
                val saved = projects.upsertChatSummary(
                    projectId = projectId,
                    conversationId = conversationId,
                    title = conv.title,
                    summaryText = fallback,
                )
                if (saved != null) SyncOutcome.UPDATED_FALLBACK else SyncOutcome.FAILED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val latestConv = withContext(NonCancellable) {
                    runCatching { repo.conversationOnce(conversationId) }.getOrNull()
                } ?: initialConv
                val latestMessages = withContext(NonCancellable) {
                    runCatching { repo.messagesOnce(conversationId) }.getOrNull()
                } ?: initialMessages
                val fallback = buildFallbackChatSummary(latestMessages)
                if (fallback.isBlank()) return@withLock SyncOutcome.FAILED
                val saved = withContext(NonCancellable) {
                    runCatching {
                        projects.upsertChatSummary(
                            projectId = projectId,
                            conversationId = conversationId,
                            title = latestConv.title,
                            summaryText = fallback,
                        )
                    }.getOrNull()
                }
                if (saved != null) SyncOutcome.UPDATED_FALLBACK else SyncOutcome.FAILED
            } finally {
                synchronized(jobLock) {
                    if (activeJob === currentJob) activeJob = null
                }
                _syncingConversationIds.update { it - conversationId }
            }
        }
    }

    private fun hasUsableExchange(messages: List<MessageWithAttachments>): Boolean {
        val usable = messages.filter(::isUsableForSummary)
        return usable.any { !it.message.isUser && it.message.text.isNotBlank() }
    }
}
