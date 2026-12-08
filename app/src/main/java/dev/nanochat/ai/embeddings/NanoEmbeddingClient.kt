package dev.nanochat.ai.embeddings

import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.embedding.Content
import com.google.mlkit.genai.embedding.EmbeddingGeneration
import com.google.mlkit.genai.embedding.EmbeddingModel
import com.google.mlkit.genai.embedding.EmbeddingRequest
import com.google.mlkit.genai.embedding.TaskConfig
import com.google.mlkit.genai.embedding.TextPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Abstraction for generating on-device text embeddings across document, query, and similarity tasks.
 * Kept Android-free so retrieval logic can be unit-tested on the JVM with fake implementations.
 */
interface TextEmbedder {
    suspend fun isReady(): Boolean
    suspend fun modelSignature(): String?
    suspend fun dimension(): Int?
    suspend fun embedDocument(text: String, title: String? = null): FloatArray?
    suspend fun embedQuery(text: String): FloatArray?
    suspend fun embedSimilarity(text: String): FloatArray?
    fun close()
}

/** Diagnostic snapshot of on-device embedding model availability and metadata. */
data class EmbeddingStatus(
    val available: Boolean,
    val signature: String?,
    val dimension: Int?,
    val status: Int,
)

/**
 * Wraps ML Kit's on-device GenAI Embedding API (`com.google.mlkit:genai-embedding`).
 *
 * Lazily acquires and warms up an [EmbeddingModel] only when [FeatureStatus.AVAILABLE],
 * preferring `"embedding_gemma_v2"` over `"embedding_gemma_v1"`, and never triggers a blocking
 * download during normal chat/search calls unless [downloadAndWarmup] is explicitly invoked.
 */
class MlKitEmbeddingClient : TextEmbedder {
    private val mutex = Mutex()
    private val cacheLock = Any()

    @Volatile
    private var cached: CachedModel? = null
    private var generation: Long = 0L

    private data class CachedModel(
        val model: EmbeddingModel,
        val signature: String?,
        val dimension: Int?,
        val tokenLimit: Int,
    )

    private data class Candidate(
        val model: EmbeddingModel,
        val signature: String?,
        val status: Int,
        val rank: Int,
    )

    override suspend fun isReady(): Boolean = acquireReadyModel() != null

    override suspend fun modelSignature(): String? = acquireReadyModel()?.signature

    override suspend fun dimension(): Int? = acquireReadyModel()?.dimension

    override suspend fun embedDocument(text: String, title: String?): FloatArray? {
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }?.let { clampForEmbedding(it, MAX_TITLE_CHARS) }
        return generate(text) { clampedText ->
            EmbeddingRequest(
                Content(listOf(TextPart(clampedText))),
                TaskConfig.RetrievalDocument(cleanTitle),
            )
        }
    }

    override suspend fun embedQuery(text: String): FloatArray? =
        generate(text) { clampedText ->
            EmbeddingRequest(
                Content(listOf(TextPart(clampedText))),
                TaskConfig.RetrievalQuery(),
            )
        }

    override suspend fun embedSimilarity(text: String): FloatArray? =
        generate(text) { clampedText ->
            EmbeddingRequest(
                Content(listOf(TextPart(clampedText))),
                TaskConfig.SemanticSimilarity(),
            )
        }

    /**
     * Checks the current [FeatureStatus] of the preferred embedding model without initiating a download.
     */
    suspend fun checkStatus(): Int {
        currentCached()?.let { return FeatureStatus.AVAILABLE }
        return mutex.withLock {
            currentCached()?.let { return@withLock FeatureStatus.AVAILABLE }
            val candidates = fetchCandidates() ?: return@withLock FeatureStatus.UNAVAILABLE
            try {
                pickPreferred(candidates)?.status ?: FeatureStatus.UNAVAILABLE
            } finally {
                closeAll(candidates.map { it.model })
            }
        }
    }

    /**
     * Explicitly downloads (if needed), warms up, and caches the preferred embedding model.
     * Intended for setup or diagnostic probe screens rather than latency-sensitive chat turns.
     */
    suspend fun downloadAndWarmup(): Boolean {
        currentCached()?.let { return true }
        return mutex.withLock {
            currentCached()?.let { return@withLock true }
            val startGen = synchronized(cacheLock) { generation }
            val candidates = fetchCandidates() ?: return@withLock false
            val selected = pickPreferred(candidates)
            closeAll(candidates.map { it.model }.filter { it !== selected?.model })
            if (selected == null) return@withLock false

            var retained = false
            try {
                val ready = when (selected.status) {
                    FeatureStatus.AVAILABLE -> true
                    FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> {
                        val terminal = selected.model.download().firstOrNull {
                            it is DownloadStatus.DownloadCompleted || it is DownloadStatus.DownloadFailed
                        }
                        if (terminal is DownloadStatus.DownloadFailed) {
                            Log.w(TAG, "Embedding model download failed: code=${terminal.e.errorCode}", terminal.e)
                            false
                        } else {
                            terminal is DownloadStatus.DownloadCompleted &&
                                runCatchingExceptCancel { selected.model.checkStatus() } == FeatureStatus.AVAILABLE
                        }
                    }
                    else -> false
                }
                if (!ready) return@withLock false
                val cachedEntry = warmupAndCacheLocked(selected.model, selected.signature, startGen)
                retained = cachedEntry != null
                retained
            } catch (e: CancellationException) {
                throw e
            } catch (e: GenAiException) {
                Log.w(TAG, "Embedding downloadAndWarmup failed: code=${e.errorCode} aicore=${e.aiCoreErrorCode}", e)
                false
            } catch (e: Exception) {
                Log.w(TAG, "Embedding downloadAndWarmup failed", e)
                false
            } finally {
                if (!retained) {
                    closeQuietly(selected.model)
                }
            }
        }
    }

    /** Returns detailed status metadata suitable for settings or diagnostic probe screens. */
    suspend fun status(): EmbeddingStatus {
        acquireReadyModel()?.let { ready ->
            return EmbeddingStatus(
                available = true,
                signature = ready.signature,
                dimension = ready.dimension,
                status = FeatureStatus.AVAILABLE,
            )
        }
        return mutex.withLock {
            currentCached()?.let { ready ->
                return@withLock EmbeddingStatus(
                    available = true,
                    signature = ready.signature,
                    dimension = ready.dimension,
                    status = FeatureStatus.AVAILABLE,
                )
            }
            val candidates = fetchCandidates()
                ?: return@withLock EmbeddingStatus(
                    available = false,
                    signature = null,
                    dimension = null,
                    status = FeatureStatus.UNAVAILABLE,
                )
            try {
                val selected = pickPreferred(candidates)
                EmbeddingStatus(
                    available = false,
                    signature = selected?.signature,
                    dimension = null,
                    status = selected?.status ?: FeatureStatus.UNAVAILABLE,
                )
            } finally {
                closeAll(candidates.map { it.model })
            }
        }
    }

    /** Returns a human-readable one-line status string for diagnostics and probe screens. */
    suspend fun statusSummary(): String {
        val st = status()
        val sig = st.signature ?: "none"
        return when {
            st.available -> "Available ($sig, ${st.dimension ?: "?"}d)"
            st.status == FeatureStatus.DOWNLOADABLE -> "Downloadable ($sig)"
            st.status == FeatureStatus.DOWNLOADING -> "Downloading ($sig)"
            st.status == FeatureStatus.UNAVAILABLE -> "Unavailable"
            else -> "Status ${st.status} ($sig)"
        }
    }

    override fun close() {
        val toClose = synchronized(cacheLock) {
            generation++
            cached.also { cached = null }
        }
        toClose?.model?.let(::closeQuietly)
    }

    private fun currentCached(): CachedModel? = synchronized(cacheLock) { cached }

    private suspend fun acquireReadyModel(): CachedModel? {
        currentCached()?.let { return it }
        return mutex.withLock {
            acquireReadyLocked()
        }
    }

    private suspend fun acquireReadyLocked(): CachedModel? {
        currentCached()?.let { return it }
        val startGen = synchronized(cacheLock) { generation }
        val candidates = fetchCandidates() ?: return null
        val selected = candidates
            .filter { it.status == FeatureStatus.AVAILABLE }
            .minByOrNull { it.rank }
        closeAll(candidates.map { it.model }.filter { it !== selected?.model })
        if (selected == null) return null

        var retained = false
        return try {
            val cachedEntry = warmupAndCacheLocked(selected.model, selected.signature, startGen)
            retained = cachedEntry != null
            cachedEntry
        } finally {
            if (!retained) {
                closeQuietly(selected.model)
            }
        }
    }

    private suspend fun warmupAndCacheLocked(
        model: EmbeddingModel,
        signature: String?,
        startGen: Long,
    ): CachedModel? {
        try {
            model.warmup()
        } catch (e: CancellationException) {
            throw e
        } catch (e: GenAiException) {
            Log.w(TAG, "Embedding warmup failed: code=${e.errorCode}", e)
        } catch (e: Exception) {
            Log.w(TAG, "Embedding warmup failed", e)
        }

        val tokenLimit = runCatchingExceptCancel { model.getTokenLimit() }
            ?.takeIf { it > 0 }
            ?: DEFAULT_TOKEN_LIMIT
        val dimension = runCatchingExceptCancel { model.getMetadata()?.dimension }
            ?.takeIf { it > 0 }

        val entry = CachedModel(
            model = model,
            signature = signature,
            dimension = dimension,
            tokenLimit = tokenLimit,
        )
        val stored = synchronized(cacheLock) {
            if (generation != startGen) {
                false
            } else {
                cached = entry
                true
            }
        }
        return if (stored) entry else null
    }

    private suspend fun generate(
        rawText: String,
        buildRequest: (String) -> EmbeddingRequest,
    ): FloatArray? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null

        return mutex.withLock {
            val entry = acquireReadyLocked() ?: return@withLock null
            val maxChars = maxInputChars(entry.tokenLimit)
            val clamped = clampForEmbedding(trimmed, maxChars)
            if (clamped.isEmpty()) return@withLock null

            try {
                entry.model.generateEmbedding(buildRequest(clamped)).embedding.vector
            } catch (e: CancellationException) {
                throw e
            } catch (e: GenAiException) {
                if (e.errorCode == GenAiException.ErrorCode.REQUEST_TOO_LARGE && clamped.length >= MIN_RETRY_CHARS) {
                    val shorter = clampForEmbedding(clamped, clamped.length / 2)
                    if (shorter.isNotEmpty()) {
                        try {
                            return@withLock entry.model.generateEmbedding(buildRequest(shorter)).embedding.vector
                        } catch (retryCancel: CancellationException) {
                            throw retryCancel
                        } catch (retryErr: Exception) {
                            Log.w(TAG, "Embedding retry after REQUEST_TOO_LARGE failed", retryErr)
                            return@withLock null
                        }
                    }
                }
                Log.w(TAG, "generateEmbedding failed: code=${e.errorCode} aicore=${e.aiCoreErrorCode}", e)
                if (e.errorCode == GenAiException.ErrorCode.NOT_AVAILABLE ||
                    e.errorCode == GenAiException.ErrorCode.NOT_SUPPORTED
                ) {
                    invalidateCachedIfSame(entry)
                }
                null
            } catch (e: Exception) {
                Log.w(TAG, "generateEmbedding failed", e)
                null
            }
        }
    }

    private fun invalidateCachedIfSame(entry: CachedModel) {
        val removed = synchronized(cacheLock) {
            if (cached === entry) {
                generation++
                cached = null
                true
            } else {
                false
            }
        }
        if (removed) {
            closeQuietly(entry.model)
        }
    }

    private suspend fun fetchCandidates(): List<Candidate>? {
        val models = try {
            EmbeddingGeneration.getEmbeddingModels()
        } catch (e: CancellationException) {
            throw e
        } catch (e: GenAiException) {
            Log.w(TAG, "getEmbeddingModels failed: code=${e.errorCode}", e)
            return null
        } catch (e: Exception) {
            Log.w(TAG, "getEmbeddingModels failed", e)
            return null
        }
        if (models.isEmpty()) return emptyList()

        val candidates = ArrayList<Candidate>(models.size)
        var succeeded = false
        try {
            for (model in models) {
                val signature = runCatchingExceptCancel { model.getModelSignature() }
                val status = runCatchingExceptCancel { model.checkStatus() } ?: FeatureStatus.UNAVAILABLE
                candidates += Candidate(
                    model = model,
                    signature = signature,
                    status = status,
                    rank = preferenceRank(signature),
                )
            }
            succeeded = true
            return candidates
        } finally {
            if (!succeeded) {
                closeAll(models)
            }
        }
    }

    private fun pickPreferred(candidates: List<Candidate>): Candidate? {
        if (candidates.isEmpty()) return null
        val sorted = candidates.sortedBy { it.rank }
        return sorted.firstOrNull { it.status == FeatureStatus.AVAILABLE }
            ?: sorted.firstOrNull { it.status != FeatureStatus.UNAVAILABLE }
            ?: sorted.firstOrNull()
    }

    private fun preferenceRank(signature: String?): Int = when (signature) {
        PREFERRED_SIGNATURE_V2 -> 0
        PREFERRED_SIGNATURE_V1 -> 1
        else -> if (signature?.startsWith("embedding_gemma") == true) 2 else 3
    }

    private inline fun <T> runCatchingExceptCancel(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Embedding SDK query failed", e)
        null
    }

    private fun closeAll(models: List<EmbeddingModel>) {
        for (model in models) {
            closeQuietly(model)
        }
    }

    private fun closeQuietly(model: EmbeddingModel) {
        runCatching { model.close() }
    }

    internal companion object {
        private const val TAG = "MlKitEmbeddingClient"
        private const val PREFERRED_SIGNATURE_V2 = "embedding_gemma_v2"
        private const val PREFERRED_SIGNATURE_V1 = "embedding_gemma_v1"
        private const val DEFAULT_TOKEN_LIMIT = 256
        private const val CHARS_PER_TOKEN_SAFE = 3
        private const val MAX_CLAMP_CHARS = 900
        private const val MAX_TITLE_CHARS = 120
        private const val MIN_RETRY_CHARS = 64

        internal fun maxInputChars(tokenLimit: Int): Int {
            val base = if (tokenLimit > 0) tokenLimit * CHARS_PER_TOKEN_SAFE else DEFAULT_TOKEN_LIMIT * CHARS_PER_TOKEN_SAFE
            return base.coerceIn(MIN_RETRY_CHARS, MAX_CLAMP_CHARS)
        }

        internal fun clampForEmbedding(text: String, maxChars: Int): String {
            val trimmed = text.trim()
            if (maxChars <= 0 || trimmed.isEmpty()) return ""
            if (trimmed.length <= maxChars) return trimmed
            val lineCut = trimmed.lastIndexOf('\n', maxChars)
            if (lineCut > (maxChars * 0.7).toInt()) {
                return trimmed.substring(0, lineCut).trimEnd()
            }
            val spaceCut = trimmed.lastIndexOf(' ', maxChars)
            if (spaceCut > (maxChars * 0.7).toInt()) {
                return trimmed.substring(0, spaceCut).trimEnd()
            }
            var end = maxChars
            if (end > 0 && end < trimmed.length && Character.isLowSurrogate(trimmed[end])) {
                end--
            }
            return trimmed.substring(0, end).trimEnd()
        }
    }
}
