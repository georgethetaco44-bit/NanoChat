package dev.nanochat.ai

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Records 16 kHz, 16-bit mono PCM audio via [AudioRecord] into a standard 44-byte RIFF/WAV file
 * stored in the app cache directory.
 */
class VoiceMemoRecorder(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val stopMutex = Mutex()
    private val shouldRecord = AtomicBoolean(false)
    private val writtenAudioBytes = AtomicLong(0L)

    private var activeRecord: AudioRecord? = null
    private var activeFile: File? = null
    private var writerJob: Job? = null

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs: StateFlow<Long> = _elapsedMs.asStateFlow()

    private val _level = MutableStateFlow(0)
    val level: StateFlow<Int> = _level.asStateFlow()

    /**
     * Begins recording to a newly created WAV file in cache. Caller must ensure
     * `Manifest.permission.RECORD_AUDIO` has been granted.
     */
    fun start(): File {
        synchronized(stateLock) {
            check(!_recording.value && writerJob?.isActive != true) {
                "Voice memo recorder is already active."
            }
        }

        val minBufferBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minBufferBytes > 0) { "Audio recording isn't supported on this device." }
        val bufferSizeBytes = maxOf(minBufferBytes * 2, SAMPLE_RATE * BYTES_PER_SAMPLE / 5)

        val record = createAudioRecord(bufferSizeBytes)
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            throw IllegalStateException("Couldn't initialize microphone recorder.")
        }

        val dir = File(appContext.cacheDir, "voice_memos").apply { mkdirs() }
        val file = File(dir, "${UUID.randomUUID()}.wav")
        var stream: BufferedOutputStream? = null
        val outStream = try {
            val opened = BufferedOutputStream(FileOutputStream(file))
            stream = opened
            opened.write(buildWavHeader(0L))
            opened.flush()
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("Microphone failed to start recording.")
            }
            opened
        } catch (e: Exception) {
            runCatching { stream?.close() }
            runCatching { record.release() }
            runCatching { file.delete() }
            throw e
        }

        writtenAudioBytes.set(0L)
        shouldRecord.set(true)
        _elapsedMs.value = 0L
        _level.value = 0
        _recording.value = true

        val readChunkSamples = (bufferSizeBytes / BYTES_PER_SAMPLE).coerceAtLeast(512)
        val job = ioScope.launch {
            val shortBuf = ShortArray(readChunkSamples)
            val byteBuf = ByteArray(readChunkSamples * BYTES_PER_SAMPLE)
            var totalBytes = 0L
            try {
                while (shouldRecord.get()) {
                    val read = record.read(shortBuf, 0, shortBuf.size)
                    if (read > 0) {
                        var byteOffset = 0
                        for (i in 0 until read) {
                            val sample = shortBuf[i].toInt()
                            byteBuf[byteOffset++] = (sample and 0xFF).toByte()
                            byteBuf[byteOffset++] = ((sample ushr 8) and 0xFF).toByte()
                        }
                        outStream.write(byteBuf, 0, byteOffset)
                        totalBytes += byteOffset
                        writtenAudioBytes.set(totalBytes)
                        _elapsedMs.value = (totalBytes * 1000L) / (SAMPLE_RATE * BYTES_PER_SAMPLE)
                        _level.value = computeNormalizedLevel(shortBuf, read)
                    } else if (read < 0) {
                        break
                    }
                }
            } finally {
                writtenAudioBytes.set(totalBytes)
                runCatching { outStream.flush() }
                runCatching { outStream.close() }
            }
        }

        synchronized(stateLock) {
            activeRecord = record
            activeFile = file
            writerJob = job
        }
        return file
    }

    /** Stops recording, patches the WAV RIFF header sizes, and returns the recorded file. */
    suspend fun stop(): File? = stopMutex.withLock {
        val (record, file, job) = detachActive()
        if (file == null) {
            _recording.value = false
            _level.value = 0
            return@withLock null
        }

        shouldRecord.set(false)
        withContext(NonCancellable) {
            runCatching { record?.stop() }
            job?.join()
            runCatching { record?.release() }
        }
        _recording.value = false
        _level.value = 0

        val totalAudioBytes = writtenAudioBytes.get()
        if (totalAudioBytes <= 0L) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { file.delete() }
            }
            return@withLock null
        }

        val patched = withContext(NonCancellable + Dispatchers.IO) {
            runCatching {
                patchWavHeader(file, totalAudioBytes)
                true
            }.getOrDefault(false)
        }
        if (!patched) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { file.delete() }
            }
            return@withLock null
        }
        file
    }

    /** Stops recording and deletes any partial WAV file. */
    suspend fun cancel() = stopMutex.withLock {
        val (record, file, job) = detachActive()
        shouldRecord.set(false)
        withContext(NonCancellable) {
            runCatching { record?.stop() }
            job?.join()
            runCatching { record?.release() }
            withContext(Dispatchers.IO) {
                if (file != null) runCatching { file.delete() }
            }
        }
        _recording.value = false
        _elapsedMs.value = 0L
        _level.value = 0
    }

    /** Non-suspending cleanup helper for Compose disposal callbacks. */
    fun cancelAsync() {
        ioScope.launch { cancel() }
    }

    private fun detachActive(): Triple<AudioRecord?, File?, Job?> = synchronized(stateLock) {
        val result = Triple(activeRecord, activeFile, writerJob)
        activeRecord = null
        activeFile = null
        writerJob = null
        result
    }

    // Callers (VoiceMemoSheet) verify and request Manifest.permission.RECORD_AUDIO before start().
    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferSizeBytes: Int): AudioRecord = AudioRecord(
        MediaRecorder.AudioSource.MIC,
        SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        bufferSizeBytes,
    )

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val BITS_PER_SAMPLE = 16
        const val BYTES_PER_SAMPLE = BITS_PER_SAMPLE / 8
        const val WAV_HEADER_SIZE = 44

        fun computeNormalizedLevel(samples: ShortArray, count: Int): Int {
            if (count <= 0) return 0
            var sumSquares = 0.0
            for (i in 0 until count) {
                val s = samples[i].toDouble()
                sumSquares += s * s
            }
            val rms = sqrt(sumSquares / count)
            return (sqrt(rms / Short.MAX_VALUE.toDouble()) * 140.0)
                .toInt()
                .coerceIn(0, 100)
        }

        fun buildWavHeader(totalAudioBytes: Long): ByteArray {
            val header = ByteArray(WAV_HEADER_SIZE)
            val byteRate = SAMPLE_RATE * CHANNELS * BYTES_PER_SAMPLE
            val blockAlign = CHANNELS * BYTES_PER_SAMPLE
            val riffChunkSize = 36L + totalAudioBytes

            // "RIFF"
            header[0] = 'R'.code.toByte()
            header[1] = 'I'.code.toByte()
            header[2] = 'F'.code.toByte()
            header[3] = 'F'.code.toByte()
            writeIntLe(header, 4, riffChunkSize.toInt())
            // "WAVE"
            header[8] = 'W'.code.toByte()
            header[9] = 'A'.code.toByte()
            header[10] = 'V'.code.toByte()
            header[11] = 'E'.code.toByte()
            // "fmt "
            header[12] = 'f'.code.toByte()
            header[13] = 'm'.code.toByte()
            header[14] = 't'.code.toByte()
            header[15] = ' '.code.toByte()
            writeIntLe(header, 16, 16) // PCM subchunk size
            writeShortLe(header, 20, 1) // PCM format
            writeShortLe(header, 22, CHANNELS)
            writeIntLe(header, 24, SAMPLE_RATE)
            writeIntLe(header, 28, byteRate)
            writeShortLe(header, 32, blockAlign)
            writeShortLe(header, 34, BITS_PER_SAMPLE)
            // "data"
            header[36] = 'd'.code.toByte()
            header[37] = 'a'.code.toByte()
            header[38] = 't'.code.toByte()
            header[39] = 'a'.code.toByte()
            writeIntLe(header, 40, totalAudioBytes.toInt())
            return header
        }

        fun patchWavHeader(file: File, totalAudioBytes: Long) {
            val riffChunkSize = (36L + totalAudioBytes).toInt()
            val dataSize = totalAudioBytes.toInt()
            val intBytes = ByteArray(4)
            RandomAccessFile(file, "rw").use { raf ->
                writeIntLe(intBytes, 0, riffChunkSize)
                raf.seek(4)
                raf.write(intBytes)
                writeIntLe(intBytes, 0, dataSize)
                raf.seek(40)
                raf.write(intBytes)
            }
        }

        fun writeIntLe(target: ByteArray, offset: Int, value: Int) {
            target[offset] = (value and 0xFF).toByte()
            target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        fun writeShortLe(target: ByteArray, offset: Int, value: Int) {
            target[offset] = (value and 0xFF).toByte()
            target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }
    }
}
