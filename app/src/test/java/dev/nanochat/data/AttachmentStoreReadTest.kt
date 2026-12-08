package dev.nanochat.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class AttachmentStoreReadTest {
    @Test fun emptyStreamReturnsEmptyAndNotTruncated() {
        val (bytes, truncated) = AttachmentStore.readBoundedBytes(ByteArrayInputStream(ByteArray(0)), 100)
        assertEquals(0, bytes.size)
        assertFalse(truncated)
    }

    @Test fun exactMaxBytesIsNotTruncated() {
        val data = ByteArray(100) { (it % 127).toByte() }
        val (bytes, truncated) = AttachmentStore.readBoundedBytes(ByteArrayInputStream(data), 100)
        assertArrayEquals(data, bytes)
        assertFalse(truncated)
    }

    @Test fun maxBytesPlusOneIsTruncatedAndReturnsExactMaxBytes() {
        val data = ByteArray(101) { (it % 127).toByte() }
        val (bytes, truncated) = AttachmentStore.readBoundedBytes(ByteArrayInputStream(data), 100)
        assertEquals(100, bytes.size)
        assertArrayEquals(data.copyOf(100), bytes)
        assertTrue(truncated)
    }

    @Test fun multiChunkLargeStreamExceeding8KB() {
        val exactLarge = ByteArray(20_000) { ((it * 31) and 0x7F).toByte() }
        val (bytesExact, truncatedExact) = AttachmentStore.readBoundedBytes(ByteArrayInputStream(exactLarge), 20_000)
        assertArrayEquals(exactLarge, bytesExact)
        assertFalse(truncatedExact)

        val overLarge = ByteArray(25_000) { ((it * 31) and 0x7F).toByte() }
        val (bytesOver, truncatedOver) = AttachmentStore.readBoundedBytes(ByteArrayInputStream(overLarge), 20_000)
        assertEquals(20_000, bytesOver.size)
        assertArrayEquals(overLarge.copyOf(20_000), bytesOver)
        assertTrue(truncatedOver)
    }

    @Test fun zeroMaxBytesHandlesEmptyAndNonEmptyStreams() {
        val (emptyBytes, emptyTruncated) = AttachmentStore.readBoundedBytes(ByteArrayInputStream(ByteArray(0)), 0)
        assertEquals(0, emptyBytes.size)
        assertFalse(emptyTruncated)

        val (nonEmptyBytes, nonEmptyTruncated) = AttachmentStore.readBoundedBytes(ByteArrayInputStream(byteArrayOf(42)), 0)
        assertEquals(0, nonEmptyBytes.size)
        assertTrue(nonEmptyTruncated)
    }

    @Test fun pruneOrphanFilesDeletesOldUnreferencedAndKeepsReferencedOrRecentAndPrunesCameraCache() {
        val root = Files.createTempDirectory("nanochat-prune-test").toFile()
        try {
            val attachmentsDir = File(root, "attachments").apply { mkdirs() }
            val cameraDir = File(root, "camera").apply { mkdirs() }
            val now = 1_000_000_000L

            val keptRelative = File(attachmentsDir, "kept-relative.jpg").apply {
                writeText("img1")
                setLastModified(now - 500_000L)
            }
            val keptAbsolute = File(attachmentsDir, "kept-absolute.jpg").apply {
                writeText("img2")
                setLastModified(now - 500_000L)
            }
            val recentOrphan = File(attachmentsDir, "recent-orphan.jpg").apply {
                writeText("img3")
                setLastModified(now - 10_000L)
            }
            val staleOrphan = File(attachmentsDir, "stale-orphan.jpg").apply {
                writeText("img4")
                setLastModified(now - 120_000L)
            }
            val staleCamera = File(cameraDir, "cap-old.jpg").apply {
                writeText("cam1")
                setLastModified(now - 4_000_000L)
            }
            val freshCamera = File(cameraDir, "cap-fresh.jpg").apply {
                writeText("cam2")
                setLastModified(now - 100_000L)
            }

            AttachmentStore.pruneOrphanFiles(
                attachmentsDir = attachmentsDir,
                cameraDir = cameraDir,
                referencedPaths = setOf("kept-relative.jpg", "/data/user/0/dev.nanochat/files/attachments/kept-absolute.jpg"),
                nowMs = now,
                minAgeMs = 60_000L,
                cameraMaxAgeMs = 3_600_000L,
            )

            assertTrue(keptRelative.exists())
            assertTrue(keptAbsolute.exists())
            assertTrue(recentOrphan.exists())
            assertFalse(staleOrphan.exists())
            assertFalse(staleCamera.exists())
            assertTrue(freshCamera.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
