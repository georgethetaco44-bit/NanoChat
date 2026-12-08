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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val COMPACTION_SYSTEM_PROMPT =
    "Summarize these earlier conversation turns into concise factual memory notes so the assistant can continue seamlessly. " +
        "Capture user goals, preferences, key decisions, facts, code or file details, and unresolved questions. " +
        "Use short bullet points and omit greetings or filler."

private const val COMPACTION_HEADER_PREFIX = "Earlier conversation summary (for context):\n"

fun withCompactedMemory(baseSystemPrompt: String?, compactedSummary: String?): String? =
    ContextCompactor.withCompactedMemory(baseSystemPrompt, compactedSummary)

fun filterMessagesAfterCompaction(
    messages: List<MessageWithAttachments>,
    compactedBeforeMessageId: Long?,
): List<MessageWithAttachments> =
    ContextCompactor.filterMessagesAfterCompaction(messages, compactedBeforeMessageId)

fun selectCompactionSplit(
    messages: List<MessageWithAttachments>,
    keepRecentMessages: Int = ContextCompactor.DEFAULT_KEEP_RECENT_MESSAGES,
): Pair<List<MessageWithAttachments>, Long>? =
    ContextCompactor.selectCompactionSplit(messages, keepRecentMessages)

/**
 * Coordinates manual and automatic compaction of older conversation turns into a persisted
 * summary on [dev.nanochat.data.ConversationEntity], serialized with an internal [Mutex].
 */
class ContextCompactor(
    private val repo: ChatRepository,
    private val engine: NanoEngine,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val _compactingConversationIds = MutableStateFlow<Set<Long>>(emptySet())
    val compactingConversationIds: StateFlow<Set<Long>> = _compactingConversationIds.asStateFlow()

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

    fun scheduleCompact(conversationId: Long) {
        synchronized(jobLock) {
            jobs.remove(conversationId)?.cancel()
            val job = scope.launch {
                try {
                    compactNow(conversationId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // compactNow already handles non-cancellation failures and fallback persistence.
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

    suspend fun compactNow(conversationId: Long): Boolean {
        val initialConv = repo.conversationOnce(conversationId) ?: return false
        val initialMessages = repo.messagesOnce(conversationId)
        val initialActive = filterMessagesAfterCompaction(initialMessages, initialConv.compactedBeforeMessageId)
        if (selectCompactionSplit(initialActive) == null) return false

        return mutex.withLock {
            val currentJob = coroutineContext[Job]
            synchronized(jobLock) {
                activeJob = currentJob
                activeConversationId = conversationId
            }
            _compactingConversationIds.update { it + conversationId }
            try {
                val conv = repo.conversationOnce(conversationId) ?: return@withLock false
                val messages = repo.messagesOnce(conversationId)
                val activeMessages = filterMessagesAfterCompaction(messages, conv.compactedBeforeMessageId)
                val (olderMessages, newCutoffId) = selectCompactionSplit(activeMessages) ?: return@withLock false

                val transcript = buildCompactionTranscript(olderMessages, conv.compactedSummary)
                if (transcript.isBlank()) return@withLock false

                val s = settings.current()
                val summaryMode = when {
                    engine.info(NanoMode.FAST, s.preferPreview).isReady -> NanoMode.FAST
                    engine.info(NanoMode.FULL, s.preferPreview).isReady -> NanoMode.FULL
                    else -> null
                }

                val summaryText = if (summaryMode != null) {
                    try {
                        var generated = ""
                        engine.stream(
                            history = listOf(Turn(Role.USER, transcript)),
                            options = GenerationOptions(
                                mode = summaryMode,
                                thinking = false,
                                systemPrompt = COMPACTION_SYSTEM_PROMPT,
                                temperature = 0.2f,
                                maxOutputTokens = 320,
                            ),
                            preferPreview = s.preferPreview,
                            search = null,
                        ).collect { snap ->
                            generated = snap.text
                        }
                        generated.trim().ifEmpty {
                            fallbackMergedSummary(olderMessages, conv.compactedSummary)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        fallbackMergedSummary(olderMessages, conv.compactedSummary)
                    }
                } else {
                    fallbackMergedSummary(olderMessages, conv.compactedSummary)
                }

                if (summaryText.isBlank()) return@withLock false

                // Verify the conversation wasn't deleted or incompatibly edited/compacted mid-stream.
                val latestConv = repo.conversationOnce(conversationId) ?: return@withLock false
                if (latestConv.compactedBeforeMessageId != conv.compactedBeforeMessageId) return@withLock false
                val latestMessages = repo.messagesOnce(conversationId)
                if (latestMessages.none { it.message.id == newCutoffId }) return@withLock false

                val (clampedSummary, _) = PromptFormat.clamp(summaryText, MAX_SUMMARY_CHARS)
                if (clampedSummary.isBlank()) return@withLock false
                repo.setCompaction(conversationId, clampedSummary, newCutoffId)
                true
            } finally {
                synchronized(jobLock) {
                    if (activeJob === currentJob) {
                        activeJob = null
                        activeConversationId = null
                    }
                }
                _compactingConversationIds.update { it - conversationId }
            }
        }
    }

    companion object {
        const val DEFAULT_KEEP_RECENT_MESSAGES = 4

        fun withCompactedMemory(baseSystemPrompt: String?, compactedSummary: String?): String? {
            val trimmedSummary = compactedSummary?.trim()?.takeIf { it.isNotEmpty() } ?: return baseSystemPrompt
            val block = "$COMPACTION_HEADER_PREFIX$trimmedSummary"
            val base = baseSystemPrompt?.trim()?.takeIf { it.isNotEmpty() }
            return if (base == null) block else "$base\n\n$block"
        }

        fun filterMessagesAfterCompaction(
            messages: List<MessageWithAttachments>,
            compactedBeforeMessageId: Long?,
        ): List<MessageWithAttachments> {
            if (compactedBeforeMessageId == null) return messages
            val idx = messages.indexOfFirst { it.message.id == compactedBeforeMessageId }
            if (idx < 0) return messages
            if (idx == 0) return messages
            return messages.subList(idx, messages.size)
        }

        fun selectCompactionSplit(
            messages: List<MessageWithAttachments>,
            keepRecentMessages: Int = DEFAULT_KEEP_RECENT_MESSAGES,
        ): Pair<List<MessageWithAttachments>, Long>? {
            val minKeep = keepRecentMessages.coerceAtLeast(1)
            val usable = messages.filter(::isUsableMessage)
            if (usable.size < minKeep + 2) return null

            val maxCutoff = usable.size - minKeep
            var cutoffIdx = -1
            for (i in maxCutoff downTo 2) {
                if (usable[i].message.isUser) {
                    cutoffIdx = i
                    break
                }
            }
            if (cutoffIdx < 2) return null
            return usable.subList(0, cutoffIdx).toList() to usable[cutoffIdx].message.id
        }

        internal fun buildCompactionTranscript(
            olderMessages: List<MessageWithAttachments>,
            existingSummary: String?,
            maxChars: Int = MAX_TRANSCRIPT_CHARS,
        ): String {
            if (maxChars <= 0) return ""
            val base = buildSummaryTranscript(
                messages = olderMessages,
                existingSummary = existingSummary,
                maxChars = maxChars,
            )
            if (base.isBlank()) return ""

            val trimmedExisting = existingSummary?.trim()?.takeIf { it.isNotEmpty() } ?: return base
            // buildSummaryTranscript only prepends "Previous summary:" when olderMessages overflowed maxChars;
            // during incremental compactions olderMessages usually fits under maxChars, so preserve prior memory here.
            if (base.startsWith("Previous summary:\n")) return base

            val prefixOverhead = "Previous summary:\n\n\nRecent turns:\n".length
            val maxExistingBudget = (maxChars - prefixOverhead - 64).coerceAtLeast(0)
            if (maxExistingBudget == 0) return base

            val (boundedExisting, _) = PromptFormat.clamp(trimmedExisting, maxExistingBudget)
            val header = "Previous summary:\n$boundedExisting\n\nRecent turns:\n"
            if (header.length + base.length <= maxChars) {
                return header + base
            }
            val turnsBudget = (maxChars - header.length).coerceAtLeast(1)
            val recentPart = buildSummaryTranscript(
                messages = olderMessages,
                existingSummary = null,
                maxChars = turnsBudget,
            )
            val combined = if (recentPart.isNotEmpty()) header + recentPart else header + base
            return PromptFormat.clamp(combined, maxChars).first
        }

        internal fun fallbackMergedSummary(
            olderMessages: List<MessageWithAttachments>,
            existingSummary: String?,
            maxChars: Int = MAX_SUMMARY_CHARS,
        ): String {
            if (maxChars <= 0) return ""
            val prev = existingSummary?.trim()?.takeIf { it.isNotEmpty() }
                ?: return buildFallbackChatSummary(olderMessages, maxChars)

            val minPrevCap = minOf(prev.length, maxChars / 2)
            val clampedPrev = PromptFormat.clamp(prev, minPrevCap).first
            val nextBudget = (maxChars - clampedPrev.length - 1).coerceAtLeast(0)
            if (nextBudget == 0) return PromptFormat.clamp(prev, maxChars).first

            val next = buildFallbackChatSummary(olderMessages, nextBudget)
            return mergeFallbackSummary(clampedPrev, next, maxChars)
        }

        internal fun mergeFallbackSummary(
            existingSummary: String?,
            newFallback: String,
            maxChars: Int = MAX_SUMMARY_CHARS,
        ): String {
            if (maxChars <= 0) return ""
            val prev = existingSummary?.trim().orEmpty()
            val next = newFallback.trim()
            if (prev.isEmpty()) return PromptFormat.clamp(next, maxChars).first
            if (next.isEmpty()) return PromptFormat.clamp(prev, maxChars).first
            if (prev.length + 1 + next.length <= maxChars) return "$prev\n$next"

            val half = (maxChars / 2).coerceAtLeast(1)
            val nextTarget = minOf(next.length, maxOf(half, maxChars - 1 - minOf(prev.length, half)))
            val prevBudget = (maxChars - 1 - nextTarget).coerceAtLeast(0)
            val prevPart = if (prevBudget > 0) PromptFormat.clamp(prev, prevBudget).first else ""
            val actualNextBudget = if (prevPart.isEmpty()) maxChars else (maxChars - 1 - prevPart.length).coerceAtLeast(0)
            val nextPart = if (actualNextBudget > 0) PromptFormat.clamp(next, actualNextBudget).first else ""
            return listOf(prevPart, nextPart).filter { it.isNotEmpty() }.joinToString("\n")
        }

        private fun isUsableMessage(m: MessageWithAttachments): Boolean =
            m.message.status != MessageEntity.STATUS_ERROR &&
                (m.message.text.isNotBlank() || m.attachments.isNotEmpty())
    }
}
