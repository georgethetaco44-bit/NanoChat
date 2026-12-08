package dev.nanochat.ai.embeddings

import dev.nanochat.ai.PromptFormat
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.data.ProjectSourceEntity
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure-Kotlin semantic chunking, cosine scoring, notebook excerpt selection, and hybrid
 * chat message search ranking backed by an on-device [TextEmbedder] and optional [EmbeddingIndexStore].
 */
object SemanticRetriever {
    private const val MIN_SOURCE_FLOOR_CHARS = 250
    private const val MAX_CHUNKS_PER_SOURCE = 32
    private const val MAX_CHUNKS_PER_QUERY = 48
    private const val DEFAULT_CHUNK_CHARS = 750
    private const val DEFAULT_CHUNK_OVERLAP = 120
    private const val EXCERPT_SEPARATOR = "\n...\n"
    private const val MIN_INTRO_REMAINING_CHARS = 180
    private const val MAX_BRIEF_INTRO_CHARS = 200
    private const val MIN_HELPFUL_INTRO_SCORE = 0.15f
    private const val MIN_REFINE_ALLOC_CHARS = 60
    private const val MAX_SUBCHUNK_PROBES = 6
    private const val MAX_SEMANTIC_MESSAGES = 150
    private const val MAX_MESSAGE_EMBED_CHARS = 750

    /**
     * Splits [text] into overlapping chunks of at most [maxChars] characters, preferring paragraph
     * (`\n\n`), line (`\n`), sentence, and whitespace boundaries. Always terminates cleanly and
     * avoids empty or redundant trailing fragments.
     */
    fun chunkText(
        text: String,
        maxChars: Int = DEFAULT_CHUNK_CHARS,
        overlapChars: Int = DEFAULT_CHUNK_OVERLAP,
    ): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || maxChars <= 0) return emptyList()
        if (trimmed.length <= maxChars) return listOf(trimmed)

        val safeOverlap = overlapChars.coerceIn(0, maxChars / 2)
        val chunks = mutableListOf<String>()
        var start = 0
        var prevEnd = 0

        while (start < trimmed.length) {
            while (start < trimmed.length && trimmed[start].isWhitespace()) {
                start++
            }
            if (start >= trimmed.length) break

            val rawLimit = minOf(trimmed.length, start + maxChars)
            val limit = adjustSurrogateEnd(trimmed, start, rawLimit)
            val end = if (limit >= trimmed.length) {
                trimmed.length
            } else {
                findSplitBoundary(trimmed, start, limit, prevEnd)
            }

            if (end <= prevEnd && prevEnd > 0) {
                break
            }

            val piece = trimmed.substring(start, end).trim()
            if (piece.isNotEmpty() && chunks.lastOrNull() != piece) {
                chunks += piece
            }
            prevEnd = end

            if (end >= trimmed.length) break

            val nextStart = if (safeOverlap == 0) {
                end
            } else {
                val rawNext = maxOf(start + 1, end - safeOverlap)
                snapForwardToWordStart(trimmed, rawNext, end)
            }
            start = maxOf(start + 1, nextStart)
        }

        return chunks
    }

    /**
     * Computes cosine similarity in `[-1f, 1f]`, returning `0f` for empty, mismatched,
     * non-finite, or zero-norm vectors.
     */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            if (!x.isFinite() || !y.isFinite()) return 0f
            val xd = x.toDouble()
            val yd = y.toDouble()
            dot += xd * yd
            normA += xd * xd
            normB += yd * yd
        }
        if (normA <= 0.0 || normB <= 0.0 || !normA.isFinite() || !normB.isFinite()) return 0f
        val denom = sqrt(normA) * sqrt(normB)
        if (denom <= 0.0 || !denom.isFinite()) return 0f
        val sim = (dot / denom).toFloat()
        if (!sim.isFinite()) return 0f
        return sim.coerceIn(-1f, 1f)
    }

    /**
     * Selects query-relevant excerpts per active text notebook source when total source text
     * exceeds [totalCharBudget] and an on-device [embedder] is ready.
     *
     * Returns `null` when retrieval is unnecessary or unavailable so callers fall back cleanly
     * to deterministic water-filling clamping.
     */
    suspend fun selectNotebookSourceExcerpts(
        sources: List<ProjectSourceEntity>,
        query: String,
        totalCharBudget: Int,
        embedder: TextEmbedder,
        index: EmbeddingIndexStore? = null,
    ): Map<Long, String>? {
        val textSources = sources.filter { it.enabled && !it.isImage && !it.text.isNullOrBlank() }
        if (textSources.isEmpty() || totalCharBudget <= 0 || query.isBlank()) return null

        val trimmedBodies = textSources.map { it.text.orEmpty().trim() }
        val totalLength = trimmedBodies.sumOf { it.length }
        if (totalLength <= totalCharBudget) return null

        if (!embedder.isReady()) return null
        val queryVec = embedder.embedQuery(query.trim()) ?: return null

        val allocations = allocateSourceBudgets(
            lengths = trimmedBodies.map { it.length },
            totalBudget = totalCharBudget,
        )

        val result = LinkedHashMap<Long, String>(textSources.size)
        val oversized = mutableListOf<OversizedSource>()

        for (i in textSources.indices) {
            val src = textSources[i]
            val body = trimmedBodies[i]
            val alloc = allocations[i]
            if (alloc <= 0) continue

            if (body.length <= alloc) {
                result[src.id] = body
            } else {
                val allChunks = chunkText(body, DEFAULT_CHUNK_CHARS, DEFAULT_CHUNK_OVERLAP)
                if (allChunks.isEmpty()) continue
                oversized += OversizedSource(
                    source = src,
                    body = body,
                    alloc = alloc,
                    allChunks = allChunks,
                )
            }
        }

        if (oversized.isEmpty()) {
            return if (result.isEmpty()) null else result
        }

        val chunkBudgets = allocateChunkSlots(oversized.map { minOf(it.allChunks.size, MAX_CHUNKS_PER_SOURCE) })
        var anyEmbeddingSucceeded = false

        for (i in oversized.indices) {
            val item = oversized[i]
            val candidateIndices = sampleChunkIndices(item.allChunks.size, chunkBudgets[i])
            val scored = mutableListOf<ScoredChunk>()

            for (idx in candidateIndices) {
                val chunk = item.allChunks[idx]
                val vec = if (index != null) {
                    index.getOrCompute("src:${item.source.id}:$idx", chunk.hashCode()) {
                        embedder.embedDocument(chunk, item.source.title)
                    }
                } else {
                    embedder.embedDocument(chunk, item.source.title)
                }
                if (vec != null) {
                    anyEmbeddingSucceeded = true
                    scored += ScoredChunk(
                        index = idx,
                        text = chunk,
                        score = cosineSimilarity(queryVec, vec),
                    )
                }
            }

            result[item.source.id] = if (scored.isEmpty()) {
                PromptFormat.clamp(item.body, item.alloc).first
            } else {
                buildSourceExcerpt(
                    sourceId = item.source.id,
                    title = item.source.title,
                    allChunks = item.allChunks,
                    scored = scored,
                    alloc = item.alloc,
                    queryVec = queryVec,
                    embedder = embedder,
                    index = index,
                )
            }
        }

        index?.flush()
        return if (anyEmbeddingSucceeded) result else null
    }

    /**
     * Preserves [lexicalIds] first in their exact order, then appends up to [maxSemanticAdds]
     * additional non-error message IDs ranked by descending semantic similarity above [minScore].
     */
    suspend fun hybridRankMessageIds(
        messages: List<MessageWithAttachments>,
        query: String,
        lexicalIds: List<Long>,
        embedder: TextEmbedder,
        index: EmbeddingIndexStore? = null,
        minScore: Float = 0.42f,
        maxSemanticAdds: Int = 12,
    ): List<Long> {
        val cleanQuery = query.trim()
        if (cleanQuery.length < 3 || maxSemanticAdds <= 0 || messages.isEmpty() || !embedder.isReady()) {
            return lexicalIds
        }

        val queryVec = embedder.embedQuery(cleanQuery) ?: return lexicalIds
        val lexicalSet = lexicalIds.toHashSet()

        val candidates = ArrayList<Pair<MessageWithAttachments, String>>(minOf(messages.size, MAX_SEMANTIC_MESSAGES))
        for (i in messages.indices.reversed()) {
            val item = messages[i]
            val msg = item.message
            if (msg.id in lexicalSet || msg.status == MessageEntity.STATUS_ERROR) continue
            val searchable = buildSearchableMessageText(item)
            if (searchable.isEmpty()) continue
            candidates += item to searchable
            if (candidates.size >= MAX_SEMANTIC_MESSAGES) break
        }

        if (candidates.isEmpty()) return lexicalIds

        data class ScoredMessage(val id: Long, val score: Float, val createdAt: Long)

        val scored = mutableListOf<ScoredMessage>()
        for ((item, searchable) in candidates) {
            val msg = item.message
            val docVec = if (index != null && msg.id > 0L) {
                index.getOrCompute("msg:${msg.id}", searchable.hashCode()) {
                    embedder.embedDocument(searchable)
                }
            } else {
                embedder.embedDocument(searchable)
            } ?: continue

            val score = cosineSimilarity(queryVec, docVec)
            if (score >= minScore) {
                scored += ScoredMessage(msg.id, score, msg.createdAt)
            }
        }

        index?.flush()
        if (scored.isEmpty()) return lexicalIds

        val semanticIds = scored
            .sortedWith(
                compareByDescending<ScoredMessage> { it.score }
                    .thenByDescending { it.createdAt }
                    .thenByDescending { it.id },
            )
            .take(maxSemanticAdds)
            .map { it.id }

        return lexicalIds + semanticIds
    }

    private data class OversizedSource(
        val source: ProjectSourceEntity,
        val body: String,
        val alloc: Int,
        val allChunks: List<String>,
    )

    private data class ScoredChunk(
        val index: Int,
        val text: String,
        val score: Float,
    )

    private suspend fun buildSourceExcerpt(
        sourceId: Long,
        title: String,
        allChunks: List<String>,
        scored: List<ScoredChunk>,
        alloc: Int,
        queryVec: FloatArray,
        embedder: TextEmbedder,
        index: EmbeddingIndexStore?,
    ): String {
        val ranked = scored.sortedWith(
            compareByDescending<ScoredChunk> { it.score }
                .thenBy { it.index },
        )
        val best = ranked.first()
        if (best.text.length > alloc) {
            return refineChunkToBudget(
                sourceId = sourceId,
                title = title,
                chunkIndex = best.index,
                chunkTextBody = best.text,
                alloc = alloc,
                queryVec = queryVec,
                embedder = embedder,
                index = index,
            )
        }

        val chosen = mutableListOf<ScoredChunk>()
        var usedChars = 0

        for (candidate in ranked) {
            if (chosen.isNotEmpty() && candidate.score <= 0f) break
            if (chosen.any { abs(it.index - candidate.index) <= 1 }) continue
            val sepCost = if (chosen.isEmpty()) 0 else EXCERPT_SEPARATOR.length
            if (usedChars + sepCost + candidate.text.length <= alloc) {
                chosen += candidate
                usedChars += sepCost + candidate.text.length
            }
        }

        if (chosen.isEmpty()) {
            return refineChunkToBudget(
                sourceId = sourceId,
                title = title,
                chunkIndex = best.index,
                chunkTextBody = best.text,
                alloc = alloc,
                queryVec = queryVec,
                embedder = embedder,
                index = index,
            )
        }

        val hasIntro = chosen.any { it.index == 0 }
        val adjacentToIntro = chosen.any { it.index == 1 }
        if (!hasIntro && !adjacentToIntro && allChunks.isNotEmpty()) {
            val introScore = scored.firstOrNull { it.index == 0 }?.score ?: 0f
            val remaining = alloc - usedChars - EXCERPT_SEPARATOR.length
            if (introScore >= MIN_HELPFUL_INTRO_SCORE && remaining >= MIN_INTRO_REMAINING_CHARS) {
                val introCap = minOf(MAX_BRIEF_INTRO_CHARS, remaining)
                val introText = PromptFormat.clamp(allChunks[0], introCap).first
                if (introText.isNotEmpty()) {
                    chosen += ScoredChunk(index = 0, text = introText, score = introScore)
                }
            }
        }

        return chosen
            .sortedBy { it.index }
            .joinToString(EXCERPT_SEPARATOR) { it.text }
    }

    private suspend fun refineChunkToBudget(
        sourceId: Long,
        title: String,
        chunkIndex: Int,
        chunkTextBody: String,
        alloc: Int,
        queryVec: FloatArray,
        embedder: TextEmbedder,
        index: EmbeddingIndexStore?,
    ): String {
        if (alloc <= 0) return ""
        if (chunkTextBody.length <= alloc) return chunkTextBody
        if (alloc < MIN_REFINE_ALLOC_CHARS) {
            return PromptFormat.clamp(chunkTextBody, alloc).first
        }

        val subChunks = chunkText(
            text = chunkTextBody,
            maxChars = alloc,
            overlapChars = minOf(DEFAULT_CHUNK_OVERLAP, alloc / 3),
        )
        if (subChunks.size <= 1) {
            return PromptFormat.clamp(chunkTextBody, alloc).first
        }

        val sampled = sampleChunkIndices(subChunks.size, MAX_SUBCHUNK_PROBES)
        var bestSub: String? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for (subIdx in sampled) {
            val sub = subChunks[subIdx]
            val vec = if (index != null) {
                index.getOrCompute("src:$sourceId:sub:$chunkIndex:$alloc:$subIdx", sub.hashCode()) {
                    embedder.embedDocument(sub, title)
                }
            } else {
                embedder.embedDocument(sub, title)
            } ?: continue
            val score = cosineSimilarity(queryVec, vec)
            if (score > bestScore) {
                bestScore = score
                bestSub = sub
            }
        }
        return bestSub?.let { PromptFormat.clamp(it, alloc).first }
            ?: PromptFormat.clamp(chunkTextBody, alloc).first
    }

    private fun sampleChunkIndices(totalChunks: Int, maxKeep: Int): List<Int> {
        if (totalChunks <= 0 || maxKeep <= 0) return emptyList()
        if (totalChunks <= maxKeep) return (0 until totalChunks).toList()
        if (maxKeep == 1) return listOf(0)

        val picked = LinkedHashSet<Int>(maxKeep)
        picked += 0
        val last = totalChunks - 1
        for (k in 1 until maxKeep) {
            val idx = ((k.toLong() * last) / (maxKeep - 1)).toInt().coerceIn(0, last)
            picked += idx
        }
        return picked.sorted()
    }

    private fun allocateChunkSlots(chunkCounts: List<Int>): IntArray {
        val result = IntArray(chunkCounts.size)
        if (chunkCounts.isEmpty()) return result
        val sorted = chunkCounts.withIndex().sortedBy { it.value }
        var remainingBudget = MAX_CHUNKS_PER_QUERY
        var remainingCount = sorted.size
        for ((origIdx, count) in sorted) {
            if (remainingBudget <= 0) {
                result[origIdx] = 0
                remainingCount--
                continue
            }
            val fairShare = maxOf(1, remainingBudget / remainingCount).coerceAtMost(remainingBudget)
            val alloc = minOf(count, fairShare, MAX_CHUNKS_PER_SOURCE)
            result[origIdx] = alloc
            remainingBudget -= alloc
            remainingCount--
        }
        return result
    }

    private fun allocateSourceBudgets(lengths: List<Int>, totalBudget: Int): IntArray {
        val result = IntArray(lengths.size)
        if (lengths.isEmpty() || totalBudget <= 0) return result

        val floor = if (totalBudget >= lengths.size * MIN_SOURCE_FLOOR_CHARS) MIN_SOURCE_FLOOR_CHARS else 0
        val sorted = lengths.withIndex().sortedBy { it.value }
        var remainingBudget = totalBudget
        var remainingCount = sorted.size

        for ((origIdx, len) in sorted) {
            if (remainingBudget <= 0) {
                result[origIdx] = 0
                remainingCount--
                continue
            }
            val fairShare = maxOf(floor, remainingBudget / remainingCount).coerceAtMost(remainingBudget)
            val alloc = minOf(len, fairShare)
            result[origIdx] = alloc
            remainingBudget -= alloc
            remainingCount--
        }
        return result
    }

    internal fun buildSearchableMessageText(
        item: MessageWithAttachments,
        maxChars: Int = MAX_MESSAGE_EMBED_CHARS,
    ): String {
        val parts = mutableListOf<String>()
        val body = item.message.text.trim()
        if (body.isNotEmpty()) {
            parts += body
        }
        for (att in item.attachments) {
            if (att.isImage) continue
            val name = att.name.trim()
            val snippet = att.text?.trim().orEmpty()
            when {
                name.isNotEmpty() && snippet.isNotEmpty() -> parts += "[$name] $snippet"
                name.isNotEmpty() -> parts += "[$name]"
                snippet.isNotEmpty() -> parts += snippet
            }
        }
        if (parts.isEmpty()) return ""
        return PromptFormat.clamp(parts.joinToString("\n"), maxChars).first
    }

    private fun findSplitBoundary(text: String, start: Int, limit: Int, prevEnd: Int): Int {
        val minBoundary = maxOf(start + ((limit - start) * 0.55).toInt(), prevEnd + 1)
        if (minBoundary >= limit) return limit

        val paraBreak = text.lastIndexOf("\n\n", limit - 2)
        if (paraBreak >= minBoundary) {
            return paraBreak
        }

        val lineBreak = text.lastIndexOf('\n', limit - 1)
        if (lineBreak >= minBoundary) {
            return lineBreak
        }

        for (i in (limit - 1) downTo minBoundary) {
            val c = text[i]
            if ((c == '.' || c == '!' || c == '?') && i + 1 < limit && text[i + 1].isWhitespace()) {
                return i + 1
            }
        }

        for (i in (limit - 1) downTo minBoundary) {
            if (text[i].isWhitespace()) {
                return i
            }
        }

        return limit
    }

    private fun snapForwardToWordStart(text: String, rawStart: Int, maxBound: Int): Int {
        if (rawStart <= 0 || rawStart >= maxBound) return rawStart
        if (text[rawStart - 1].isWhitespace()) return rawStart
        var pos = rawStart
        while (pos < maxBound && !text[pos].isWhitespace()) {
            pos++
        }
        while (pos < maxBound && text[pos].isWhitespace()) {
            pos++
        }
        return if (pos < maxBound) pos else rawStart
    }

    private fun adjustSurrogateEnd(text: String, start: Int, rawLimit: Int): Int {
        if (rawLimit <= start || rawLimit >= text.length) return rawLimit
        return if (Character.isLowSurrogate(text[rawLimit]) && rawLimit - 1 > start) {
            rawLimit - 1
        } else {
            rawLimit
        }
    }
}
