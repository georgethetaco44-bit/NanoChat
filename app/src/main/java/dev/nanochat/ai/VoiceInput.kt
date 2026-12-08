package dev.nanochat.ai

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizer
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

sealed interface VoiceEvent {
    /** Preparing: the speech model is downloading. */
    data class Preparing(val message: String) : VoiceEvent
    data object Listening : VoiceEvent
    data class Partial(val text: String) : VoiceEvent
    data class Final(val text: String) : VoiceEvent
    data class Level(val level: Int) : VoiceEvent
    data class Error(val message: String) : VoiceEvent
}

/** On-device speech to text via ML Kit GenAI (advanced mode when downloaded, otherwise basic). */
class VoiceInput {
    private val stateLock = Any()
    @Volatile private var recognizer: SpeechRecognizer? = null
    private val listenMutex = Mutex()

    private fun client(mode: Int, locale: Locale) = SpeechRecognition.getClient(speechRecognizerOptions {
        this.locale = locale
        preferredMode = mode
    })

    /** Status for each mode, for the Settings readout. */
    suspend fun status(localeTag: String = ""): Pair<Int, Int> {
        val locale = SpeechLocales.resolveLocale(localeTag)
        val adv = runCatching { client(SpeechRecognizerOptions.Mode.MODE_ADVANCED, locale).use { it.checkStatus() } }
            .getOrDefault(FeatureStatus.UNAVAILABLE)
        val basic = runCatching { client(SpeechRecognizerOptions.Mode.MODE_BASIC, locale).use { it.checkStatus() } }
            .getOrDefault(FeatureStatus.UNAVAILABLE)
        return adv to basic
    }

    /** Downloads the advanced speech model. */
    suspend fun downloadAdvanced(localeTag: String = "") {
        val locale = SpeechLocales.resolveLocale(localeTag)
        client(SpeechRecognizerOptions.Mode.MODE_ADVANCED, locale).use { r ->
            r.download().first { it is DownloadStatus.DownloadCompleted || it is DownloadStatus.DownloadFailed }
        }
    }

    /** Listens on the microphone until the collector is cancelled, [stop] is called or the audio ends. */
    fun listen(localeTag: String = ""): Flow<VoiceEvent> = recognize(
        localeTag = localeTag,
        operation = "listen",
    ) { AudioSource.fromMic() }

    /** Transcribes a recorded audio [file] on-device. */
    fun transcribeFile(file: File, localeTag: String = ""): Flow<VoiceEvent> = recognize(
        localeTag = localeTag,
        operation = "transcribeFile",
    ) { AudioSource.fromFile(file) }

    /** Transcribes an audio document [uri] on-device. */
    fun transcribeUri(context: Context, uri: Uri, localeTag: String = ""): Flow<VoiceEvent> = recognize(
        localeTag = localeTag,
        operation = "transcribeUri",
    ) { AudioSource.fromUri(context, uri) }

    private fun recognize(
        localeTag: String,
        operation: String,
        openAudioSource: () -> AudioSource,
    ): Flow<VoiceEvent> = channelFlow {
        stop()
        listenMutex.withLock {
            val locale = SpeechLocales.resolveLocale(localeTag)
            val r = pick(locale) { msg -> send(VoiceEvent.Preparing(msg)) }
            if (r == null) {
                send(VoiceEvent.Error("Speech recognition isn't available on this device."))
                return@withLock
            }
            var source: AudioSource? = null
            synchronized(stateLock) { recognizer = r }
            try {
                source = try {
                    withContext(Dispatchers.IO) { openAudioSource() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    Log.w(TAG, "$operation failed to open audio source", e)
                    send(VoiceEvent.Error(e.message ?: "Couldn't read audio source."))
                    return@withLock
                } catch (e: Exception) {
                    Log.w(TAG, "$operation failed to open audio source", e)
                    send(VoiceEvent.Error(e.message ?: "Couldn't open audio source."))
                    return@withLock
                }

                send(VoiceEvent.Listening)
                val request = speechRecognizerRequest { audioSource = source }
                r.startRecognition(request).collect { resp ->
                    when (resp) {
                        is SpeechRecognizerResponse.PartialTextResponse -> send(VoiceEvent.Partial(resp.text))
                        is SpeechRecognizerResponse.FinalTextResponse -> send(VoiceEvent.Final(resp.text))
                        is SpeechRecognizerResponse.AudioLevelResponse -> send(VoiceEvent.Level(resp.audioLevel))
                        is SpeechRecognizerResponse.ErrorResponse -> send(VoiceEvent.Error(resp.e.message ?: "Speech recognition failed."))
                        SpeechRecognizerResponse.CompletedResponse -> Unit
                        else -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "$operation failed", e)
                send(VoiceEvent.Error(e.message ?: "Speech recognition failed."))
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { source?.close() }
                }
                runCatching { r.close() }
                synchronized(stateLock) { if (recognizer === r) recognizer = null }
            }
        }
    }

    /** Asks the recognizer to finish; the final text still arrives through [listen] or transcription flows. */
    suspend fun stop() {
        val active = synchronized(stateLock) { recognizer }
        runCatching { active?.stopRecognition() }
    }

    private suspend fun pick(locale: Locale, onPreparing: suspend (String) -> Unit): SpeechRecognizer? {
        val adv = client(SpeechRecognizerOptions.Mode.MODE_ADVANCED, locale)
        val advAvailable = try {
            adv.checkStatus() == FeatureStatus.AVAILABLE
        } catch (e: CancellationException) {
            runCatching { adv.close() }
            throw e
        } catch (_: Exception) {
            false
        }
        if (advAvailable) return adv
        runCatching { adv.close() }

        val basic = client(SpeechRecognizerOptions.Mode.MODE_BASIC, locale)
        return try {
            when (basic.checkStatus()) {
                FeatureStatus.AVAILABLE -> basic
                FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> {
                    onPreparing("Downloading speech model…")
                    val terminal = basic.download().first {
                        it is DownloadStatus.DownloadCompleted || it is DownloadStatus.DownloadFailed
                    }
                    if (terminal is DownloadStatus.DownloadCompleted) {
                        basic
                    } else {
                        runCatching { basic.close() }
                        null
                    }
                }
                else -> {
                    runCatching { basic.close() }
                    null
                }
            }
        } catch (e: CancellationException) {
            runCatching { basic.close() }
            throw e
        } catch (_: Exception) {
            runCatching { basic.close() }
            null
        }
    }

    private companion object { const val TAG = "VoiceInput" }
}
