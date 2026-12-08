package dev.nanochat.ai.embeddings

import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddingIndexStoreTest {
    private fun withTempFile(block: suspend (File) -> Unit) = runTest {
        val dir = Files.createTempDirectory("emb-index-test").toFile()
        try {
            block(File(dir, "embedding_index.bin"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun roundTripBinarySaveAndLoadPreservesVectorsAndDefensiveCopies() = withTempFile { file ->
        val store = EmbeddingIndexStore(file)
        val v1 = floatArrayOf(0.5f, -0.25f, 1.0f, 0.0f)
        val v2 = floatArrayOf(-1.0f, 0.125f, 0.75f, 0.25f)

        store.put("src:1:0", 111, v1)
        store.put("msg:42", 222, v2)
        // Batch put does not write eagerly until flush().
        assertFalse(file.exists())
        assertEquals(2, store.size())

        store.flush()
        assertTrue(file.exists())

        // Mutating caller's copy must not affect stored vectors.
        v1[0] = 999f

        val reloaded = EmbeddingIndexStore(file)
        assertEquals(2, reloaded.size())
        val got1 = reloaded.get("src:1:0", 111)
        val got2 = reloaded.get("msg:42", 222)
        assertNotNull(got1)
        assertNotNull(got2)
        assertArrayEquals(floatArrayOf(0.5f, -0.25f, 1.0f, 0.0f), got1, 1e-6f)
        assertArrayEquals(v2, got2, 1e-6f)

        // Mutating returned array does not affect subsequent reads.
        got1!![0] = -123f
        assertArrayEquals(floatArrayOf(0.5f, -0.25f, 1.0f, 0.0f), reloaded.get("src:1:0", 111), 1e-6f)
    }

    @Test fun contentHashMismatchInvalidatesAndRecomputes() = withTempFile { file ->
        val store = EmbeddingIndexStore(file)
        val oldVec = floatArrayOf(1f, 0f, 0f)
        val newVec = floatArrayOf(0f, 1f, 0f)
        store.put("src:7:0", "old content".hashCode(), oldVec)

        assertNull(store.get("src:7:0", "new content".hashCode()))
        assertArrayEquals(oldVec, store.get("src:7:0", "old content".hashCode()), 1e-6f)

        val calls = AtomicInteger(0)
        val computed = store.getOrCompute("src:7:0", "new content".hashCode()) {
            calls.incrementAndGet()
            newVec
        }
        assertArrayEquals(newVec, computed, 1e-6f)
        assertEquals(1, calls.get())

        val cached = store.getOrCompute("src:7:0", "new content".hashCode()) {
            calls.incrementAndGet()
            floatArrayOf(0f, 0f, 1f)
        }
        assertArrayEquals(newVec, cached, 1e-6f)
        assertEquals(1, calls.get())
    }

    @Test fun lruEvictionKeepsMostRecentlyUsedEntriesAtMaxEntries() = withTempFile { file ->
        val store = EmbeddingIndexStore(file, maxEntries = 3)
        store.put("a", 1, floatArrayOf(1f, 0f))
        store.put("b", 2, floatArrayOf(2f, 0f))
        store.put("c", 3, floatArrayOf(3f, 0f))

        // Refresh "a" so "b" becomes the least recently used entry.
        assertNotNull(store.get("a", 1))

        store.put("d", 4, floatArrayOf(4f, 0f))
        assertEquals(3, store.size())
        assertNotNull(store.get("a", 1))
        assertNull(store.get("b", 2))
        assertNotNull(store.get("c", 3))
        assertNotNull(store.get("d", 4))

        store.flush()
        val reloaded = EmbeddingIndexStore(file, maxEntries = 3)
        assertEquals(3, reloaded.size())
        assertNull(reloaded.get("b", 2))
        assertNotNull(reloaded.get("a", 1))
        assertNotNull(reloaded.get("c", 3))
        assertNotNull(reloaded.get("d", 4))
    }

    @Test fun corruptAndTruncatedFilesRecoverGracefully() = withTempFile { file ->
        // 1. Wrong magic header
        DataOutputStream(file.outputStream()).use {
            it.writeInt(0x12345678)
            it.writeInt(EmbeddingIndexStore.VERSION)
            it.writeInt(1)
        }
        assertEquals(0, EmbeddingIndexStore(file).size())

        // 2. Unsupported version
        DataOutputStream(file.outputStream()).use {
            it.writeInt(EmbeddingIndexStore.MAGIC)
            it.writeInt(99)
            it.writeInt(1)
        }
        assertEquals(0, EmbeddingIndexStore(file).size())

        // 3. Absurd vector dimension / truncated body (must not OOM)
        DataOutputStream(file.outputStream()).use {
            it.writeInt(EmbeddingIndexStore.MAGIC)
            it.writeInt(EmbeddingIndexStore.VERSION)
            it.writeInt(1)
            it.writeUTF("bad")
            it.writeInt(1)
            it.writeLong(1000L)
            it.writeInt(Int.MAX_VALUE)
        }
        assertEquals(0, EmbeddingIndexStore(file).size())

        // 4. Random garbage / empty file
        file.writeBytes(byteArrayOf(0x01, 0x02, 0x03))
        assertEquals(0, EmbeddingIndexStore(file).size())
        file.writeBytes(byteArrayOf())
        assertEquals(0, EmbeddingIndexStore(file).size())

        // Recovery: writing and flushing afterwards works cleanly.
        val recovered = EmbeddingIndexStore(file)
        recovered.put("ok", 5, floatArrayOf(0.25f, 0.75f), flushImmediately = true)
        assertArrayEquals(floatArrayOf(0.25f, 0.75f), EmbeddingIndexStore(file).get("ok", 5), 1e-6f)
    }

    @Test fun getOrComputeHandlesNullAndClearRemovesDiskFile() = withTempFile { file ->
        val store = EmbeddingIndexStore(file)
        val missed = store.getOrCompute("empty", 1) { null }
        assertNull(missed)
        assertEquals(0, store.size())

        val calls = AtomicInteger(0)
        val vec = floatArrayOf(0.6f, 0.8f)
        assertArrayEquals(vec, store.getOrCompute("k1", 10) {
            calls.incrementAndGet()
            vec
        }, 1e-6f)
        assertArrayEquals(vec, store.getOrCompute("k1", 10) {
            calls.incrementAndGet()
            floatArrayOf(0f, 0f)
        }, 1e-6f)
        assertEquals(1, calls.get())

        store.flush()
        assertTrue(file.exists())

        store.clear()
        assertFalse(file.exists())
        assertEquals(0, store.size())
        assertEquals(0, EmbeddingIndexStore(file).size())
    }

    @Test fun concurrentReadsWritesAndFlushesRemainConsistent() = withTempFile { file ->
        val store = EmbeddingIndexStore(file, maxEntries = 100)
        withContext(Dispatchers.Default) {
            (1..30).map { i ->
                async {
                    val vec = floatArrayOf(i.toFloat(), 1f)
                    store.getOrCompute("k:$i", i) { vec }
                    store.get("k:$i", i)
                    if (i % 5 == 0) store.flush()
                }
            }.awaitAll()
        }
        store.flush()

        val reloaded = EmbeddingIndexStore(file, maxEntries = 100)
        assertEquals(30, reloaded.size())
        assertArrayEquals(floatArrayOf(17f, 1f), reloaded.get("k:17", 17), 1e-6f)
    }
}
