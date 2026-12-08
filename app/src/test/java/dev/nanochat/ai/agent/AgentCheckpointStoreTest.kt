package dev.nanochat.ai.agent

import dev.nanochat.ai.NanoMode
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AgentCheckpointStoreTest {
    @Test fun roundTripSaveLoadDeleteAndCorruptHandling() {
        val tempDir = Files.createTempDirectory("agent-cp-test").toFile()
        try {
            val store = AgentCheckpointStore(tempDir)
            val cp = AgentCheckpoint(
                conversationId = 42L,
                userGoal = "Solve linear system",
                backgroundContext = "Use fractions",
                mode = NanoMode.FULL,
                steps = listOf(
                    AgentPlanStep("1", "Setup", "Build matrix", "Assert det != 0", needsCode = true, depth = 0),
                    AgentPlanStep("2", "Mini UI", "Build interactive HTML widget", "Verify DOM IDs", needsCode = false, depth = 0, createsApp = true),
                ),
                nextStepIndex = 1,
                traces = listOf(
                    AgentStepTrace("1", "Setup", AgentStepState.PASSED, attempts = 1, summary = "det = 5", durationMs = 20L),
                ),
                verifiedNotes = listOf("[1] Setup: det = 5"),
                compactedMemory = null,
                workspaceFiles = mapOf("matrix.py" to "A = [[2, 1], [1, 3]]"),
                splitsUsed = 0,
                callsUsedSoFar = 3,
                userImages = listOf("/tmp/screen1.jpg", "/tmp/screen2.jpg"),
                createdAt = 123_456L,
            )

            store.save(cp)
            val loaded = store.load(42L)
            assertNotNull(loaded)
            assertEquals(cp, loaded)

            store.delete(42L)
            assertNull(store.load(42L))

            // Corrupt JSON returns null gracefully
            File(tempDir, "conv_77.json").writeText("{broken json", Charsets.UTF_8)
            assertNull(store.load(77L))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
