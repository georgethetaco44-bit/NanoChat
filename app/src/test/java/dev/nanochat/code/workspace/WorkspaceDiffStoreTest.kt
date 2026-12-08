package dev.nanochat.code.workspace

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceDiffStoreTest {
    @Test fun unifiedDiffAndStatsHandleCreateEditDeleteAndIdentical() {
        assertEquals("", computeUnifiedDiff("a.txt", "same\n", "same\n"))
        assertEquals(0 to 0, countDiffStats("same\n", "same\n"))

        // Create
        val createDiff = computeUnifiedDiff("hello.py", null, "print('a')\nprint('b')\n")
        assertTrue(createDiff.startsWith("--- /dev/null\n+++ b/hello.py\n@@ -0,0 +1,2 @@\n+print('a')\n+print('b')"))
        assertEquals(2 to 0, countDiffStats(null, "print('a')\nprint('b')\n"))

        // Delete
        val deleteDiff = computeUnifiedDiff("old.txt", "x\ny\n", null)
        assertTrue(deleteDiff.startsWith("--- a/old.txt\n+++ /dev/null\n@@ -1,2 +0,0 @@\n-x\n-y"))
        assertEquals(0 to 2, countDiffStats("x\ny\n", null))

        // Edit in middle with context
        val before = (1..10).joinToString("\n") { "line$it" }
        val after = (1..10).joinToString("\n") { if (it == 5) "LINE_FIVE" else "line$it" }
        val editDiff = computeUnifiedDiff("doc.txt", before, after, contextLines = 2)
        val expected = """
            --- a/doc.txt
            +++ b/doc.txt
            @@ -3,5 +3,5 @@
             line3
             line4
            -line5
            +LINE_FIVE
             line6
             line7
        """.trimIndent()
        assertEquals(expected, editDiff)
        assertEquals(1 to 1, countDiffStats(before, after))
    }

    @Test fun unifiedDiffSplitsDistantEditsIntoMultipleHunksAndHandlesLargeFiles() {
        val before = (1..20).joinToString("\n") { "row$it" }
        val after = (1..20).joinToString("\n") {
            when (it) {
                2 -> "ROW_2"
                18 -> "ROW_18"
                else -> "row$it"
            }
        }
        val diff = computeUnifiedDiff("rows.txt", before, after, contextLines = 1)
        val hunkHeaders = diff.lines().filter { it.startsWith("@@ ") }
        assertEquals(2, hunkHeaders.size)
        assertEquals(2 to 2, countDiffStats(before, after))

        // Large file (> 2500 lines) falls back gracefully without OOM/slowdown.
        val largeBefore = (1..2_700).joinToString("\n") { "item_$it" }
        val largeAfter = (1..2_700).joinToString("\n") { if (it == 1_350) "MODIFIED_1350" else "item_$it" }
        val largeDiff = computeUnifiedDiff("big.txt", largeBefore, largeAfter, contextLines = 2)
        assertTrue(largeDiff.contains("-item_1350"))
        assertTrue(largeDiff.contains("+MODIFIED_1350"))
        assertEquals(1 to 1, countDiffStats(largeBefore, largeAfter))
    }

    @Test fun snapshotStorePersistsCapsAtTwentyMarksRevertedAndRecoversFromCorruptJson() = runTest {
        val tempDir = Files.createTempDirectory("turn-snap-store").toFile()
        try {
            val store = TurnSnapshotStore(tempDir)
            val convId = 7L

            for (i in 1..25) {
                store.save(
                    TurnChangeSnapshot(
                        id = "snap-$i",
                        conversationId = convId,
                        workspaceId = if (i % 2 == 0) 10L else null,
                        timestamp = 1_000L + i,
                        summary = "Turn $i",
                        changes = listOf(
                            FileChangeSnapshot(
                                path = "f$i.txt",
                                operation = FileChangeSnapshot.OP_CREATE,
                                beforeContent = if (i == 25) "" else null,
                                afterContent = "content $i",
                                addedLines = 1,
                                removedLines = 0,
                                diff = computeUnifiedDiff("f$i.txt", null, "content $i"),
                            ),
                        ),
                    ),
                )
            }

            val loaded = store.loadAll(convId)
            assertEquals(TurnSnapshotStore.MAX_SNAPSHOTS_PER_CONVERSATION, loaded.size)
            assertEquals("snap-25", loaded.first().id)
            assertEquals("snap-6", loaded.last().id)
            // Verify empty string vs null distinction persisted cleanly.
            assertEquals("", loaded.first().changes.single().beforeContent)
            assertNull(loaded[1].changes.single().beforeContent)
            assertEquals(10L, loaded[1].workspaceId)
            assertNull(loaded.first().workspaceId)

            store.markReverted(convId, "snap-25")
            val afterMark = store.loadAll(convId)
            assertTrue(afterMark.first { it.id == "snap-25" }.reverted)
            assertFalse(afterMark.first { it.id == "snap-24" }.reverted)

            store.deleteForConversation(convId)
            assertTrue(store.loadAll(convId).isEmpty())

            // Corrupt JSON degrades gracefully.
            File(tempDir, "conv_99.json").writeText("{not valid json", Charsets.UTF_8)
            assertTrue(store.loadAll(99L).isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun revertSnapshotRestoresEditsDeletesCreatedAndRecoversDeletedFiles() = runTest {
        val tempDir = Files.createTempDirectory("turn-snap-revert").toFile()
        val wsDir = Files.createTempDirectory("turn-snap-ws").toFile()
        try {
            val store = TurnSnapshotStore(tempDir)
            val backend = ManagedWorkspaceBackend(1L, "App", wsDir)

            // Simulate post-turn workspace state:
            // - "src/App.kt" was edited from v1 -> v2
            // - "src/New.kt" was created
            // - "src/Old.kt" was deleted
            backend.writeFile("src/App.kt", "val version = 2\n")
            backend.writeFile("src/New.kt", "val created = true\n")

            val snapshot = TurnChangeSnapshot(
                id = "turn-1",
                conversationId = 42L,
                workspaceId = 1L,
                timestamp = 5_000L,
                summary = "Refactor app",
                changes = listOf(
                    FileChangeSnapshot(
                        path = "src/App.kt",
                        operation = FileChangeSnapshot.OP_EDIT,
                        beforeContent = "val version = 1\n",
                        afterContent = "val version = 2\n",
                        addedLines = 1,
                        removedLines = 1,
                        diff = computeUnifiedDiff("src/App.kt", "val version = 1\n", "val version = 2\n"),
                    ),
                    FileChangeSnapshot(
                        path = "src/New.kt",
                        operation = FileChangeSnapshot.OP_CREATE,
                        beforeContent = null,
                        afterContent = "val created = true\n",
                        addedLines = 1,
                        removedLines = 0,
                        diff = computeUnifiedDiff("src/New.kt", null, "val created = true\n"),
                    ),
                    FileChangeSnapshot(
                        path = "src/Old.kt",
                        operation = FileChangeSnapshot.OP_DELETE,
                        beforeContent = "val legacy = 0\n",
                        afterContent = null,
                        addedLines = 0,
                        removedLines = 1,
                        diff = computeUnifiedDiff("src/Old.kt", "val legacy = 0\n", null),
                    ),
                ),
            )
            store.save(snapshot)

            val restoredCount = store.revertSnapshot(snapshot, backend)
            assertEquals(3, restoredCount)
            assertEquals("val version = 1\n", backend.readFile("src/App.kt"))
            assertFalse(backend.exists("src/New.kt"))
            assertEquals("val legacy = 0\n", backend.readFile("src/Old.kt"))

            val reloaded = store.loadAll(42L)
            assertEquals(1, reloaded.size)
            assertTrue(reloaded.single().reverted)
        } finally {
            tempDir.deleteRecursively()
            wsDir.deleteRecursively()
        }
    }
}
