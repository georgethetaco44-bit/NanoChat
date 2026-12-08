package dev.nanochat.ai

import android.media.AudioAttributes
import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.texttospeech.SpeechSynthesis
import com.google.mlkit.genai.texttospeech.SpeechSynthesizer
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerRequest
import com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse
import com.google.mlkit.genai.texttospeech.VoiceInfo
import com.google.mlkit.genai.texttospeech.speechSynthesizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import java.util.Locale

internal data class GenAiVoiceEntry(
    val info: VoiceInfo,
    val status: Int,
)

internal enum class GenAiSynthesizeOutcome {
    COMPLETED,
    FAILED_BEFORE_AUDIO,
    FAILED_AFTER_AUDIO,
}

/**
 * Manages lazy initialization, voice discovery, model downloads, and synthesis
 * for ML Kit GenAI Neural Text-to-Speech.
 */
internal class GenAiTtsController(
    private val scope: CoroutineScope,
) {
    private val clientLock = Any()
    private var synthesizer: SpeechSynthesizer? = null
    private var closed = false

    private val downloadLock = Any()
    private val activeDownloads = HashMap<String, Deferred<Int>>()

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun getOrCreateClient(): SpeechSynthesizer? {
        synchronized(clientLock) {
            if (closed) return null
            synthesizer?.let { return it }
            return runCatching {
                SpeechSynthesis.getClient(speechSynthesizerOptions(Locale.getDefault()) {})
            }.onFailure { e ->
                Log.w(TAG, "GenAI SpeechSynthesis unavailable", e)
            }.getOrNull()?.also { synthesizer = it }
        }
    }

    private fun candidateLocales(defaultLocale: Locale = Locale.getDefault(), includeUsAlways: Boolean): List<Locale> {
        val locales = ArrayList<Locale>(2)
        locales.add(defaultLocale)
        val shouldAddUs = includeUsAlways ||
            defaultLocale.language.equals(Locale.US.language, ignoreCase = true) ||
            defaultLocale.language.isBlank()
        if (shouldAddUs && defaultLocale != Locale.US) {
            locales.add(Locale.US)
        }
        return locales
    }

    private suspend fun fetchVoices(locales: List<Locale>): List<VoiceInfo> {
        val client = getOrCreateClient() ?: return emptyList()
        val byName = LinkedHashMap<String, VoiceInfo>()
        for (locale in locales) {
            val voices = try {
                client.getSupportedVoices(locale)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "getSupportedVoices($locale) failed", e)
                emptyList()
            }
            for (voice in voices) {
                byName.putIfAbsent(voice.name, voice)
            }
        }
        return byName.values.toList()
    }

    private suspend fun safeCheckStatus(client: SpeechSynthesizer, voice: VoiceInfo): Int =
        try {
            client.checkStatus(voice)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "checkStatus(${voice.name}) failed", e)
            FeatureStatus.UNAVAILABLE
        }

    suspend fun listVoices(): List<GenAiVoiceEntry> {
        val client = getOrCreateClient() ?: return emptyList()
        val voices = fetchVoices(candidateLocales(includeUsAlways = true))
        if (voices.isEmpty()) return emptyList()
        return voices.mapNotNull { voice ->
            val status = safeCheckStatus(client, voice)
            if (status == FeatureStatus.UNAVAILABLE) null else GenAiVoiceEntry(voice, status)
        }
    }

    suspend fun resolveForPlayback(selectedVoiceName: String): VoiceInfo? {
        val client = getOrCreateClient() ?: return null
        val rawName = genAiVoiceRawName(selectedVoiceName)
        if (rawName != null) {
            val match = fetchVoices(candidateLocales(includeUsAlways = true))
                .firstOrNull { it.name == rawName } ?: return null
            return when (safeCheckStatus(client, match)) {
                FeatureStatus.AVAILABLE -> match
                FeatureStatus.DOWNLOADABLE -> {
                    // Kick off download asynchronously so current playback can fall back immediately.
                    startOrJoinDownload(match)
                    null
                }
                else -> null
            }
        }
        if (selectedVoiceName.isNotBlank()) return null

        for (locale in candidateLocales(includeUsAlways = false)) {
            val voices = fetchVoices(listOf(locale))
            for (voice in voices) {
                if (safeCheckStatus(client, voice) == FeatureStatus.AVAILABLE) {
                    return voice
                }
            }
        }
        return null
    }

    suspend fun prepareVoice(voiceName: String): Int? {
        val rawName = genAiVoiceRawName(voiceName) ?: return null
        val client = getOrCreateClient() ?: return FeatureStatus.UNAVAILABLE
        val match = fetchVoices(candidateLocales(includeUsAlways = true))
            .firstOrNull { it.name == rawName } ?: return FeatureStatus.UNAVAILABLE
        val status = safeCheckStatus(client, match)
        return when (status) {
            FeatureStatus.AVAILABLE -> FeatureStatus.AVAILABLE
            FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> startOrJoinDownload(match).await()
            else -> status
        }
    }

    private fun startOrJoinDownload(voice: VoiceInfo): Deferred<Int> {
        synchronized(downloadLock) {
            activeDownloads[voice.name]?.takeIf { it.isActive }?.let { return it }
            lateinit var created: Deferred<Int>
            created = scope.async {
                try {
                    val client = getOrCreateClient() ?: return@async FeatureStatus.UNAVAILABLE
                    val terminal = client.download(voice).first {
                        it is DownloadStatus.DownloadCompleted || it is DownloadStatus.DownloadFailed
                    }
                    if (terminal is DownloadStatus.DownloadFailed) {
                        Log.w(TAG, "GenAI voice download failed for ${voice.name}", terminal.e)
                    }
                    safeCheckStatus(client, voice)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "GenAI voice download threw for ${voice.name}", e)
                    FeatureStatus.UNAVAILABLE
                } finally {
                    synchronized(downloadLock) {
                        activeDownloads.remove(voice.name, created)
                    }
                }
            }
            activeDownloads[voice.name] = created
            return created
        }
    }

    suspend fun synthesizeChunk(
        chunk: String,
        voiceInfo: VoiceInfo,
        queueMode: Int,
        onStarted: () -> Unit,
    ): GenAiSynthesizeOutcome {
        val client = getOrCreateClient() ?: return GenAiSynthesizeOutcome.FAILED_BEFORE_AUDIO
        val request = SpeechSynthesizerRequest(
            SpeechSynthesizerRequest.Input.Text(chunk, voiceInfo),
            audioAttributes,
            queueMode,
        )
        var started = false
        var errored = false
        try {
            client.synthesize(request).collect { response ->
                when (response) {
                    is SpeechSynthesizerResponse.StatusUpdate -> {
                        when (response.status) {
                            SpeechSynthesizerResponse.Status.START -> {
                                if (!started) {
                                    started = true
                                    onStarted()
                                }
                            }
                            SpeechSynthesizerResponse.Status.DONE,
                            SpeechSynthesizerResponse.Status.STOP -> Unit
                        }
                    }
                    is SpeechSynthesizerResponse.AudioAvailable -> {
                        if (!started) {
                            started = true
                            onStarted()
                        }
                    }
                    is SpeechSynthesizerResponse.Error -> {
                        errored = true
                        Log.w(TAG, "GenAI synthesize error code=${response.errorCode} for ${voiceInfo.name}")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "GenAI synthesize failed for ${voiceInfo.name}", e)
            return if (started) {
                GenAiSynthesizeOutcome.FAILED_AFTER_AUDIO
            } else {
                GenAiSynthesizeOutcome.FAILED_BEFORE_AUDIO
            }
        }
        return when {
            !errored -> GenAiSynthesizeOutcome.COMPLETED
            started -> GenAiSynthesizeOutcome.FAILED_AFTER_AUDIO
            else -> GenAiSynthesizeOutcome.FAILED_BEFORE_AUDIO
        }
    }

    fun stop() {
        val client = synchronized(clientLock) { synthesizer }
        runCatching { client?.stop() }
    }

    fun close() {
        val toClose = synchronized(clientLock) {
            closed = true
            synthesizer.also { synthesizer = null }
        }
        runCatching { toClose?.close() }
    }

    private companion object {
        const val TAG = "GenAiTtsController"
    }
}
