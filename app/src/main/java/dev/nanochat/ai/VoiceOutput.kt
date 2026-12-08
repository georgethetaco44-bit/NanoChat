package dev.nanochat.ai

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerRequest
import com.google.mlkit.genai.texttospeech.VoiceInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** Converts Markdown replies into clean, natural plain text suitable for speech synthesis. */
object MarkdownSpeechSanitizer {
    private val fencedCodeRegex = Regex("```[\\s\\S]*?```")
    private val tildeFenceRegex = Regex("~~~[\\s\\S]*?~~~")
    private val unclosedFenceRegex = Regex("(?m)^[ \\t]*```[\\s\\S]*$")
    private val inlineCodeRegex = Regex("`+([^`]*)`+")
    private val imageRegex = Regex("!\\[([^\\]]*)\\]\\([^)]*\\)")
    private val linkRegex = Regex("\\[([^\\]]*)\\]\\([^)]*\\)")
    private val angleUrlRegex = Regex("<https?://[^>\\s]+>")
    private val rawUrlRegex = Regex("https?://[^\\s<>\"]+?(?=[.,;:!?)]*(?:\\s|$))")
    private val hrRegex = Regex("(?m)^[ \\t]*(?:[-*_][ \\t]*){3,}$")
    private val blockquoteRegex = Regex("(?m)^[ \\t]*(?:>[ \\t]*)+")
    private val headingRegex = Regex("(?m)^[ \\t]*#{1,6}[ \\t]*")
    private val listMarkerRegex = Regex("(?m)^[ \\t]*(?:[-*+][ \\t]+(?:\\[[ xX]\\][ \\t]+)?|\\d+[.)][ \\t]+)")
    private val emphasisUnderscoreRegex = Regex("(?<!\\w)_|_(?!\\w)")
    private val horizontalSpaceRegex = Regex("[ \\t]+")
    private val newlineClusterRegex = Regex("[ \\t]*\\n(?:[ \\t]*\\n)*")
    private val allWhitespaceRegex = Regex("\\s+")

    fun clean(markdown: String): String =
        stripMarkdownSyntax(markdown)
            .replace(allWhitespaceRegex, " ")
            .trim()

    internal fun cleanForStreaming(markdown: String): String =
        stripMarkdownSyntax(markdown)
            .replace(horizontalSpaceRegex, " ")
            .replace(newlineClusterRegex, "\n")
            .trimStart()

    private fun stripMarkdownSyntax(markdown: String): String {
        if (markdown.isEmpty()) return ""
        return markdown
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .replace(fencedCodeRegex, " Code snippet. ")
            .replace(tildeFenceRegex, " Code snippet. ")
            .replace(unclosedFenceRegex, " Code snippet. ")
            .replace(inlineCodeRegex, "$1")
            .replace(imageRegex, "$1")
            .replace(linkRegex, "$1")
            .replace(angleUrlRegex, "")
            .replace(rawUrlRegex, "")
            .replace(hrRegex, "")
            .replace(blockquoteRegex, "")
            .replace(headingRegex, "")
            .replace(listMarkerRegex, "")
            .replace("**", "")
            .replace("__", "")
            .replace("~~", "")
            .replace("*", "")
            .replace(emphasisUnderscoreRegex, "")
    }
}

/**
 * Buffers streaming Markdown text and emits newly completed speakable sentences without
 * repeating previously emitted text.
 */
class IncrementalSentenceBuffer {
    private var emittedIndex = 0

    fun pushFullText(markdownSoFar: String): List<String> {
        val sanitized = MarkdownSpeechSanitizer.cleanForStreaming(markdownSoFar)
        if (emittedIndex > sanitized.length) {
            emittedIndex = sanitized.length
        }
        if (emittedIndex >= sanitized.length) {
            return emptyList()
        }

        val sentences = ArrayList<String>()
        var segmentStart = emittedIndex
        var i = emittedIndex
        while (i < sanitized.length) {
            val ch = sanitized[i]
            val next = if (i + 1 < sanitized.length) sanitized[i + 1] else null
            val isBoundary = when {
                ch == '\n' -> true
                (ch == '.' || ch == '!' || ch == '?') && next != null && next.isWhitespace() -> true
                (ch == ':' || ch == '…') && next != null && next.isWhitespace() -> {
                    val segmentLen = sanitized.substring(segmentStart, i + 1).trim().length
                    segmentLen >= SOFT_BOUNDARY_MIN_CHARS
                }
                else -> false
            }

            if (isBoundary) {
                val endIdx = if (ch == '\n') i else i + 1
                val segment = sanitized.substring(segmentStart, endIdx)
                    .replace(WHITESPACE_REGEX, " ")
                    .trim()
                if (segment.isNotEmpty()) {
                    sentences.add(segment)
                }
                var cursor = i + 1
                while (cursor < sanitized.length && sanitized[cursor].isWhitespace()) {
                    cursor++
                }
                segmentStart = cursor
                emittedIndex = cursor
                i = cursor
            } else {
                i++
            }
        }
        return sentences
    }

    fun flushRemaining(finalMarkdown: String): String? {
        val sanitized = MarkdownSpeechSanitizer.cleanForStreaming(finalMarkdown)
        if (emittedIndex > sanitized.length) {
            emittedIndex = sanitized.length
        }
        if (emittedIndex >= sanitized.length) {
            return null
        }
        val tail = sanitized.substring(emittedIndex)
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        emittedIndex = sanitized.length
        return tail.ifEmpty { null }
    }

    fun reset() {
        emittedIndex = 0
    }

    private companion object {
        const val SOFT_BOUNDARY_MIN_CHARS = 20
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}

internal fun splitForSpeech(text: String, maxLen: Int): List<String> {
    val clean = text.trim()
    if (clean.isEmpty()) return emptyList()
    val limit = maxLen.coerceAtLeast(1)
    if (clean.length <= limit) return listOf(clean)

    val chunks = ArrayList<String>()
    var start = 0
    while (start < clean.length) {
        while (start < clean.length && clean[start].isWhitespace()) start++
        if (start >= clean.length) break
        val remaining = clean.length - start
        if (remaining <= limit) {
            chunks.add(clean.substring(start).trim())
            break
        }
        val endLimit = start + limit
        val splitAt = findBestSplit(clean, start, endLimit)
        val chunk = clean.substring(start, splitAt).trim()
        if (chunk.isNotEmpty()) chunks.add(chunk)
        start = splitAt
    }
    return chunks
}

private fun findBestSplit(text: String, start: Int, endLimit: Int): Int {
    val minPreferred = start + (endLimit - start) / 2
    for (i in (endLimit - 1) downTo minPreferred) {
        val ch = text[i]
        if ((ch == '.' || ch == '!' || ch == '?' || ch == ';') &&
            i + 1 < text.length && text[i + 1].isWhitespace()
        ) {
            return i + 1
        }
    }
    for (i in (endLimit - 1) downTo (start + 1)) {
        if (text[i].isWhitespace()) return i
    }
    return endLimit
}

const val GENAI_VOICE_PREFIX = "genai:"

fun isGenAiVoiceId(name: String): Boolean = genAiVoiceRawName(name) != null

fun genAiVoiceRawName(name: String): String? {
    val trimmed = name.trim()
    if (!trimmed.startsWith(GENAI_VOICE_PREFIX)) return null
    return trimmed.removePrefix(GENAI_VOICE_PREFIX).trim().takeIf { it.isNotEmpty() }
}

fun shouldPreferGenAiTts(selectedVoiceName: String, rate: Float): Boolean {
    val trimmed = selectedVoiceName.trim()
    if (trimmed.isEmpty()) {
        val normalizedRate = rate.takeIf { it.isFinite() } ?: 1.0f
        return abs(normalizedRate - 1.0f) <= 0.05f
    }
    return isGenAiVoiceId(trimmed)
}

data class TtsVoiceInfo(
    val name: String,
    val label: String,
    val localeTag: String,
    val isOffline: Boolean,
    val status: Int? = null,
)

private data class GenAiUtterance(
    val id: String,
    val chunk: String,
    val voiceInfo: VoiceInfo,
    val queueMode: Int,
    val generation: Long,
    val rate: Float,
)

/** On-device Text-to-Speech controller supporting ML Kit GenAI neural voices with platform fallback. */
class VoiceOutput(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val readyDeferred = CompletableDeferred<Boolean>()
    private val utteranceSeq = AtomicLong(0L)
    private val utteranceLock = Any()
    private val pendingUtteranceIds = LinkedHashSet<String>()
    private val idleWaiters = ArrayList<CompletableDeferred<Unit>>()
    private val speechScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val genAiController = GenAiTtsController(speechScope)
    private val genAiQueue = Channel<GenAiUtterance>(Channel.UNLIMITED)

    private var speechGeneration = 0L
    private var activeGenAiItemJob: Job? = null

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var isShutdown = false

    private val _speakingMessageId = MutableStateFlow<Long?>(null)
    val speakingMessageId: StateFlow<Long?> = _speakingMessageId.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    init {
        val engine = runCatching {
            TextToSpeech(appContext) { status ->
                val ok = status == TextToSpeech.SUCCESS && !isShutdown
                if (ok) {
                    tts?.let(::configureEngine)
                }
                readyDeferred.complete(ok)
            }
        }.getOrNull()
        if (engine == null) {
            readyDeferred.complete(false)
        } else {
            tts = engine
        }

        speechScope.launch {
            for (item in genAiQueue) {
                if (isShutdown) break
                val isStale = synchronized(utteranceLock) {
                    isShutdown || item.generation != speechGeneration || item.id !in pendingUtteranceIds
                }
                if (isStale) {
                    finishUtterance(item.id)
                    continue
                }
                val itemJob = speechScope.launch {
                    playGenAiItem(item)
                }
                val cancelImmediately = synchronized(utteranceLock) {
                    if (isShutdown || item.generation != speechGeneration) {
                        true
                    } else {
                        activeGenAiItemJob = itemJob
                        false
                    }
                }
                if (cancelImmediately) {
                    itemJob.cancel()
                }
                itemJob.join()
                synchronized(utteranceLock) {
                    if (activeGenAiItemJob === itemJob) {
                        activeGenAiItemJob = null
                    }
                }
            }
        }
    }

    private fun configureEngine(engine: TextToSpeech) {
        runCatching {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    synchronized(utteranceLock) {
                        if (utteranceId != null && utteranceId in pendingUtteranceIds) {
                            _isSpeaking.value = true
                        }
                    }
                }

                override fun onDone(utteranceId: String?) {
                    finishUtterance(utteranceId)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    finishUtterance(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    finishUtterance(utteranceId)
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    finishUtterance(utteranceId)
                }
            })
        }
    }

    private fun finishUtterance(utteranceId: String?) {
        val waitersToWake: List<CompletableDeferred<Unit>> = synchronized(utteranceLock) {
            if (utteranceId == null) {
                pendingUtteranceIds.clear()
            } else {
                pendingUtteranceIds.remove(utteranceId)
            }
            if (pendingUtteranceIds.isEmpty()) {
                _isSpeaking.value = false
                _speakingMessageId.value = null
                val snapshot = idleWaiters.toList()
                idleWaiters.clear()
                snapshot
            } else {
                emptyList()
            }
        }
        waitersToWake.forEach { it.complete(Unit) }
    }

    suspend fun speak(
        text: String,
        messageId: Long? = null,
        rate: Float = 1.0f,
        voiceName: String = "",
    ): Boolean {
        val cleaned = MarkdownSpeechSanitizer.clean(text)
        if (cleaned.isEmpty()) return false
        return enqueueInternal(
            text = cleaned,
            messageId = messageId,
            rate = rate,
            voiceName = voiceName,
            flush = true,
        )
    }

    suspend fun enqueueSentence(
        sentence: String,
        messageId: Long? = null,
        rate: Float = 1.0f,
        voiceName: String = "",
    ): Boolean {
        val cleaned = MarkdownSpeechSanitizer.clean(sentence)
        if (cleaned.isEmpty()) return false
        val shouldFlush = synchronized(utteranceLock) {
            !(_isSpeaking.value && _speakingMessageId.value == messageId && pendingUtteranceIds.isNotEmpty())
        }
        return enqueueInternal(
            text = cleaned,
            messageId = messageId,
            rate = rate,
            voiceName = voiceName,
            flush = shouldFlush,
        )
    }

    private suspend fun enqueueInternal(
        text: String,
        messageId: Long?,
        rate: Float,
        voiceName: String,
        flush: Boolean,
    ): Boolean {
        if (isShutdown) return false
        val entryGen = synchronized(utteranceLock) { speechGeneration }

        val genAiVoice = if (shouldPreferGenAiTts(voiceName, rate)) {
            genAiController.resolveForPlayback(voiceName)
        } else {
            null
        }
        if (genAiVoice != null) {
            return enqueueGenAi(
                text = text,
                messageId = messageId,
                rate = rate,
                voiceInfo = genAiVoice,
                flush = flush,
                entryGen = entryGen,
            )
        }
        return enqueuePlatform(
            text = text,
            messageId = messageId,
            rate = rate,
            voiceName = voiceName,
            flush = flush,
            entryGen = entryGen,
        )
    }

    private fun enqueueGenAi(
        text: String,
        messageId: Long?,
        rate: Float,
        voiceInfo: VoiceInfo,
        flush: Boolean,
        entryGen: Long,
    ): Boolean {
        val maxLen = minOf(TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(500), GENAI_MAX_CHUNK_CHARS)
        val chunks = splitForSpeech(text, maxLen)
        if (chunks.isEmpty()) return false
        val chunkIds = chunks.map { "nano_${utteranceSeq.incrementAndGet()}" }

        val targetGen: Long
        val jobToCancel: Job?
        synchronized(utteranceLock) {
            if (isShutdown || speechGeneration != entryGen) return false
            if (flush) {
                speechGeneration++
                jobToCancel = activeGenAiItemJob
                activeGenAiItemJob = null
                pendingUtteranceIds.clear()
            } else {
                jobToCancel = null
            }
            targetGen = speechGeneration
            pendingUtteranceIds.addAll(chunkIds)
            _speakingMessageId.value = messageId
            _isSpeaking.value = true
        }

        if (flush) {
            jobToCancel?.cancel()
            genAiController.stop()
            runCatching { tts?.stop() }
        }

        var allQueued = true
        chunks.forEachIndexed { index, chunk ->
            val queueMode = if (flush && index == 0) {
                SpeechSynthesizerRequest.QueueMode.QUEUE_FLUSH
            } else {
                SpeechSynthesizerRequest.QueueMode.QUEUE_ADD
            }
            val sent = genAiQueue.trySend(
                GenAiUtterance(
                    id = chunkIds[index],
                    chunk = chunk,
                    voiceInfo = voiceInfo,
                    queueMode = queueMode,
                    generation = targetGen,
                    rate = rate,
                ),
            ).isSuccess
            if (!sent) {
                allQueued = false
                finishUtterance(chunkIds[index])
            }
        }
        return allQueued
    }

    private suspend fun playGenAiItem(item: GenAiUtterance) {
        var handedOffToPlatform = false
        try {
            val stale = synchronized(utteranceLock) {
                isShutdown || item.generation != speechGeneration || item.id !in pendingUtteranceIds
            }
            if (stale) return

            val outcome = genAiController.synthesizeChunk(
                chunk = item.chunk,
                voiceInfo = item.voiceInfo,
                queueMode = item.queueMode,
                onStarted = {
                    synchronized(utteranceLock) {
                        if (item.id in pendingUtteranceIds) {
                            _isSpeaking.value = true
                        }
                    }
                },
            )
            if (outcome == GenAiSynthesizeOutcome.FAILED_BEFORE_AUDIO) {
                val canFallback = synchronized(utteranceLock) {
                    !isShutdown && item.generation == speechGeneration && item.id in pendingUtteranceIds
                }
                if (canFallback) {
                    handedOffToPlatform = enqueuePlatformFallbackChunk(
                        chunkId = item.id,
                        chunk = item.chunk,
                        rate = item.rate,
                        flush = item.queueMode == SpeechSynthesizerRequest.QueueMode.QUEUE_FLUSH,
                    )
                }
            }
        } finally {
            if (!handedOffToPlatform) {
                finishUtterance(item.id)
            }
        }
    }

    private suspend fun enqueuePlatformFallbackChunk(
        chunkId: String,
        chunk: String,
        rate: Float,
        flush: Boolean,
    ): Boolean {
        if (isShutdown || !readyDeferred.await() || isShutdown) return false
        val engine = tts ?: return false
        val stillPending = synchronized(utteranceLock) {
            !isShutdown && chunkId in pendingUtteranceIds
        }
        if (!stillPending) return false
        applySpeechConfig(engine, rate, voiceName = "")
        val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val status = runCatching {
            engine.speak(chunk, queueMode, null, chunkId)
        }.getOrDefault(TextToSpeech.ERROR)
        return status == TextToSpeech.SUCCESS
    }

    private suspend fun enqueuePlatform(
        text: String,
        messageId: Long?,
        rate: Float,
        voiceName: String,
        flush: Boolean,
        entryGen: Long,
    ): Boolean {
        if (isShutdown || !readyDeferred.await() || isShutdown) return false
        val engine = tts ?: return false

        val maxLen = TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(500)
        val chunks = splitForSpeech(text, maxLen)
        if (chunks.isEmpty()) return false

        val chunkIds = chunks.map { "nano_${utteranceSeq.incrementAndGet()}" }
        val jobToCancel: Job?
        synchronized(utteranceLock) {
            if (isShutdown || speechGeneration != entryGen) return false
            if (flush) {
                speechGeneration++
                jobToCancel = activeGenAiItemJob
                activeGenAiItemJob = null
                pendingUtteranceIds.clear()
            } else {
                jobToCancel = null
            }
            pendingUtteranceIds.addAll(chunkIds)
            _speakingMessageId.value = messageId
            _isSpeaking.value = true
        }

        if (flush) {
            jobToCancel?.cancel()
            genAiController.stop()
        }

        applySpeechConfig(engine, rate, voiceName)
        var allQueued = true
        chunks.forEachIndexed { index, chunk ->
            val queueMode = if (flush && index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val status = runCatching {
                engine.speak(chunk, queueMode, null, chunkIds[index])
            }.getOrDefault(TextToSpeech.ERROR)
            if (status != TextToSpeech.SUCCESS) {
                allQueued = false
                finishUtterance(chunkIds[index])
            }
        }
        return allQueued
    }

    private fun applySpeechConfig(engine: TextToSpeech, rate: Float, voiceName: String) {
        val clampedRate = rate.takeIf { it.isFinite() }?.coerceIn(0.5f, 2.0f) ?: 1.0f
        runCatching { engine.setSpeechRate(clampedRate) }
        val trimmedVoice = voiceName.trim()
        val platformVoiceName = if (isGenAiVoiceId(trimmedVoice)) "" else trimmedVoice
        runCatching {
            if (platformVoiceName.isNotEmpty()) {
                val match = engine.voices?.firstOrNull { it.name == platformVoiceName }
                if (match != null) {
                    engine.setVoice(match)
                }
            } else {
                val defaultVoice = engine.defaultVoice
                if (defaultVoice != null) {
                    engine.setVoice(defaultVoice)
                } else {
                    engine.setLanguage(Locale.getDefault())
                }
            }
        }
    }

    suspend fun awaitIdle() {
        val waiter = synchronized(utteranceLock) {
            if (!_isSpeaking.value && pendingUtteranceIds.isEmpty()) {
                return
            }
            CompletableDeferred<Unit>().also { idleWaiters.add(it) }
        }
        try {
            waiter.await()
        } finally {
            synchronized(utteranceLock) {
                idleWaiters.remove(waiter)
            }
        }
    }

    fun stop() {
        val jobToCancel: Job?
        val waitersToWake: List<CompletableDeferred<Unit>>
        synchronized(utteranceLock) {
            speechGeneration++
            jobToCancel = activeGenAiItemJob
            activeGenAiItemJob = null
            pendingUtteranceIds.clear()
            _isSpeaking.value = false
            _speakingMessageId.value = null
            waitersToWake = idleWaiters.toList()
            idleWaiters.clear()
        }
        jobToCancel?.cancel()
        genAiController.stop()
        waitersToWake.forEach { it.complete(Unit) }
        runCatching { tts?.stop() }
    }

    suspend fun prepareVoice(voiceName: String): Int? {
        if (isShutdown) return null
        return genAiController.prepareVoice(voiceName)
    }

    suspend fun availableVoices(): List<TtsVoiceInfo> {
        if (isShutdown) return emptyList()
        val genAiEntries = runCatching { genAiController.listVoices() }.getOrDefault(emptyList())
        val platformReady = if (!isShutdown) readyDeferred.await() && !isShutdown else false
        if (isShutdown) return emptyList()

        val defaultLang = Locale.getDefault().language
        val genAiVoices = genAiEntries.map { entry ->
            val v = entry.info
            val genderLabel = when (v.gender) {
                VoiceInfo.Gender.FEMALE -> "Female"
                VoiceInfo.Gender.MALE -> "Male"
                VoiceInfo.Gender.UNKNOWN -> null
            }
            val localeDisplay = v.locale.displayName.takeIf { it.isNotBlank() }
            val details = listOfNotNull(genderLabel, localeDisplay).joinToString(" · ")
            val label = if (details.isNotEmpty()) "Neural · ${v.name} ($details)" else "Neural · ${v.name}"
            TtsVoiceInfo(
                name = "$GENAI_VOICE_PREFIX${v.name}",
                label = label,
                localeTag = v.locale.toLanguageTag(),
                isOffline = true,
                status = entry.status,
            )
        }

        val platformVoices = if (platformReady) {
            val engine = tts
            val rawVoices = runCatching { engine?.voices.orEmpty() }.getOrDefault(emptySet())
            rawVoices
                .asSequence()
                .filter { voice ->
                    voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
                }
                .map { voice ->
                    TtsVoiceInfo(
                        name = voice.name,
                        label = formatVoiceLabel(voice),
                        localeTag = voice.locale?.toLanguageTag().orEmpty(),
                        isOffline = !voice.isNetworkConnectionRequired,
                    )
                }
                .toList()
        } else {
            emptyList()
        }

        return (genAiVoices + platformVoices)
            .distinctBy { it.name }
            .sortedWith(
                compareByDescending<TtsVoiceInfo> { isGenAiVoiceId(it.name) }
                    .thenByDescending { it.status == FeatureStatus.AVAILABLE }
                    .thenByDescending { it.isOffline }
                    .thenByDescending {
                        Locale.forLanguageTag(it.localeTag).language.equals(defaultLang, ignoreCase = true)
                    }
                    .thenBy { it.label.lowercase() }
                    .thenBy { it.name },
            )
    }

    private fun formatVoiceLabel(voice: Voice): String {
        val localeName = voice.locale?.displayName?.takeIf { it.isNotBlank() }
        val suffix = voice.name.substringAfterLast('#').ifBlank { voice.name }
        return if (localeName != null) "$localeName · $suffix" else voice.name
    }

    fun shutdown() {
        isShutdown = true
        readyDeferred.complete(false)
        stop()
        genAiQueue.close()
        speechScope.cancel()
        genAiController.close()
        runCatching { tts?.shutdown() }
        tts = null
    }

    private companion object {
        const val GENAI_MAX_CHUNK_CHARS = 1500
    }
}
