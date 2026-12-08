package dev.nanochat.ai.embeddings

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Persistent, thread-safe binary LRU vector cache keyed by `(key, contentHash)`.
 *
 * Lazily loads from disk on first access, writes atomically via a `.tmp` file on [flush],
 * recovers gracefully from corrupt or truncated files, and avoids flushing on every individual [put].
 */
class EmbeddingIndexStore(
    private val file: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    constructor(context: Context) : this(File(context.filesDir, FILE_NAME))

    private class Entry(
        val contentHash: Int,
        var updatedAt: Long,
        val vector: FloatArray,
    )

    private val mutex = Mutex()
    private val entries = HashMap<String, Entry>()
    private var loaded = false
    private var dirty = false
    private var lastTimestamp = 0L

    /** Returns a copy of the cached embedding if [key] exists with matching [contentHash], refreshing LRU recency. */
    suspend fun get(key: String, contentHash: Int): FloatArray? = mutex.withLock {
        ensureLoadedLocked()
        val entry = entries[key] ?: return@withLock null
        if (entry.contentHash != contentHash) return@withLock null
        entry.updatedAt = nextTimestampLocked()
        entry.vector.copyOf()
    }

    /** Inserts or updates [key] with [contentHash] and [vector], evicting oldest entries if over capacity. */
    suspend fun put(
        key: String,
        contentHash: Int,
        vector: FloatArray,
        flushImmediately: Boolean = false,
    ) {
        if (vector.isEmpty() || vector.any { !it.isFinite() }) return
        mutex.withLock {
            ensureLoadedLocked()
            if (maxEntries <= 0) {
                if (entries.isNotEmpty()) {
                    entries.clear()
                    dirty = true
                }
                if (flushImmediately && dirty) flushLocked()
                return@withLock
            }
            entries[key] = Entry(
                contentHash = contentHash,
                updatedAt = nextTimestampLocked(),
                vector = vector.copyOf(),
            )
            evictIfNeededLocked()
            dirty = true
            if (flushImmediately) {
                flushLocked()
            }
        }
    }

    /**
     * Returns a cached vector for `(key, contentHash)` when present, or runs [compute] outside the
     * store lock, caches the resulting vector in memory, and returns a copy.
     */
    suspend fun getOrCompute(
        key: String,
        contentHash: Int,
        compute: suspend () -> FloatArray?,
    ): FloatArray? {
        get(key, contentHash)?.let { return it }
        val computed = compute() ?: return null
        if (computed.isEmpty() || computed.any { !it.isFinite() }) return null
        put(key, contentHash, computed)
        return computed.copyOf()
    }

    /** Atomically writes pending changes to disk if dirty. */
    suspend fun flush() {
        mutex.withLock {
            if (!loaded || !dirty) return@withLock
            flushLocked()
        }
    }

    /** Clears all cached entries in memory and removes the backing file from disk. */
    suspend fun clear() {
        mutex.withLock {
            entries.clear()
            loaded = true
            dirty = false
            withContext(Dispatchers.IO) {
                runCatching { if (file.exists()) file.delete() }
                runCatching {
                    val tmp = tempFileFor(file)
                    if (tmp.exists()) tmp.delete()
                }
            }
        }
    }

    /** Returns the number of cached vectors currently stored. */
    suspend fun size(): Int = mutex.withLock {
        ensureLoadedLocked()
        entries.size
    }

    private suspend fun ensureLoadedLocked() {
        if (loaded) return
        val loadedEntries = withContext(Dispatchers.IO) { readFromDisk(file) }
        entries.clear()
        var maxTs = lastTimestamp
        for ((k, v) in loadedEntries) {
            entries[k] = v
            if (v.updatedAt > maxTs) maxTs = v.updatedAt
        }
        lastTimestamp = maxTs
        evictIfNeededLocked()
        loaded = true
        dirty = false
    }

    private suspend fun flushLocked() {
        val snapshot = entries.entries.map { (k, v) -> k to v }
        withContext(Dispatchers.IO) {
            writeToDisk(file, snapshot)
        }
        dirty = false
    }

    private fun evictIfNeededLocked() {
        val cap = maxEntries.coerceAtLeast(0)
        if (entries.size <= cap) return
        if (cap == 0) {
            entries.clear()
            return
        }
        val toRemove = entries.size - cap
        val oldestKeys = entries.entries
            .sortedBy { it.value.updatedAt }
            .take(toRemove)
            .map { it.key }
        for (k in oldestKeys) {
            entries.remove(k)
        }
    }

    private fun nextTimestampLocked(): Long {
        val now = System.currentTimeMillis()
        lastTimestamp = if (now > lastTimestamp) now else lastTimestamp + 1L
        return lastTimestamp
    }

    private fun readFromDisk(target: File): Map<String, Entry> {
        if (!target.exists() || !target.isFile || target.length() == 0L) return emptyMap()
        return try {
            DataInputStream(BufferedInputStream(target.inputStream())).use { input ->
                val magic = input.readInt()
                if (magic != MAGIC) return emptyMap()
                val version = input.readInt()
                if (version != VERSION) return emptyMap()
                val count = input.readInt()
                if (count < 0 || count > MAX_FILE_ENTRIES) return emptyMap()

                val parsed = HashMap<String, Entry>(minOf(count, maxEntries.coerceAtLeast(16)))
                for (i in 0 until count) {
                    val key = input.readUTF()
                    val contentHash = input.readInt()
                    val updatedAt = input.readLong()
                    val dim = input.readInt()
                    if (dim <= 0 || dim > MAX_VECTOR_DIM) return emptyMap()
                    val vec = FloatArray(dim)
                    var finite = true
                    for (j in 0 until dim) {
                        val f = input.readFloat()
                        if (!f.isFinite()) finite = false
                        vec[j] = f
                    }
                    if (finite) {
                        parsed[key] = Entry(contentHash, updatedAt, vec)
                    }
                }
                parsed
            }
        } catch (_: IOException) {
            emptyMap()
        } catch (_: RuntimeException) {
            emptyMap()
        }
    }

    private fun writeToDisk(target: File, snapshot: List<Pair<String, Entry>>) {
        val absTarget = target.absoluteFile
        absTarget.parentFile?.mkdirs()
        val tmp = tempFileFor(absTarget)
        try {
            DataOutputStream(BufferedOutputStream(tmp.outputStream())).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeInt(snapshot.size)
                for ((key, entry) in snapshot) {
                    out.writeUTF(key)
                    out.writeInt(entry.contentHash)
                    out.writeLong(entry.updatedAt)
                    out.writeInt(entry.vector.size)
                    for (v in entry.vector) {
                        out.writeFloat(v)
                    }
                }
                out.flush()
            }
            if (!tmp.renameTo(absTarget)) {
                tmp.copyTo(absTarget, overwrite = true)
                tmp.delete()
            }
        } catch (e: IOException) {
            runCatching { tmp.delete() }
            throw e
        }
    }

    private fun tempFileFor(target: File): File = File("${target.absolutePath}.tmp")

    companion object {
        const val MAGIC = 0x4E434549 // "NCEI"
        const val VERSION = 1
        const val DEFAULT_MAX_ENTRIES = 2000
        const val FILE_NAME = "embedding_index.bin"
        private const val MAX_FILE_ENTRIES = 100_000
        private const val MAX_VECTOR_DIM = 65_536
    }
}
