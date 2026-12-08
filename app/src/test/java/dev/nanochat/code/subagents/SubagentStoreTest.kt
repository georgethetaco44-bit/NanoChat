package dev.nanochat.code.subagents

import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SubagentStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun initIncludesBuiltInsAndEmptyCustom() {
        val file = File(tempFolder.root, "custom_subagents.json")
        val store = SubagentStore(file)

        assertTrue(store.customSubagents.value.isEmpty())
        assertEquals(BUILT_IN_SUBAGENTS, store.allSubagents.value)
        assertNotNull(store.findByHandle("explore"))
        assertNotNull(store.findByHandle("@EXPLORE"))
        assertNotNull(store.findByHandle("miniapp"))
        assertNull(store.findByHandle("nonexistent"))
    }

    @Test
    fun upsertPersistsAtomicallyAndReloadsFromDisk() = runTest {
        val file = File(tempFolder.root, "nested/custom_subagents.json")
        val store = SubagentStore(file)

        val saved = store.upsertCustom(
            SubagentDefinition(
                id = "",
                handle = "@SQL_Auditor",
                displayName = "SQL Auditor",
                description = "Checks SQL queries for injection and indexes.",
                instructions = "Inspect SQL statements carefully.",
                permissionTier = SubagentPermissionTier.READ_ONLY,
                modelChoice = SubagentModelChoice.FAST,
                maxToolRounds = 4,
                builtIn = true, // Must be forced to false
            ),
        ).getOrThrow()

        assertTrue(saved.id.isNotBlank())
        assertEquals("sql_auditor", saved.handle)
        assertFalse(saved.builtIn)
        assertEquals(1, store.customSubagents.value.size)
        assertEquals(BUILT_IN_SUBAGENTS.size + 1, store.allSubagents.value.size)
        assertEquals(saved, store.findByHandle("sql_auditor"))

        // Reload in a fresh store instance
        val reloaded = SubagentStore(file)
        assertEquals(1, reloaded.customSubagents.value.size)
        val loaded = reloaded.findByHandle("@sql_auditor")
        assertNotNull(loaded)
        assertEquals(saved.id, loaded!!.id)
        assertEquals("SQL Auditor", loaded.displayName)
        assertEquals(SubagentModelChoice.FAST, loaded.modelChoice)
        assertEquals(4, loaded.maxToolRounds)
        assertFalse(loaded.builtIn)
    }

    @Test
    fun upsertRejectsReservedAndInvalidHandlesAndBlankInstructions() = runTest {
        val store = SubagentStore(File(tempFolder.root, "custom_subagents.json"))

        for (reserved in listOf("explore", "coder", "reviewer", "miniapp", "all", "coordinator", "@Coder")) {
            val res = store.upsertCustom(
                SubagentDefinition(
                    id = "",
                    handle = reserved,
                    displayName = "Bad",
                    description = "Desc",
                    instructions = "Do work",
                ),
            )
            assertTrue("Expected failure for reserved handle $reserved", res.isFailure)
        }

        for (invalid in listOf("", "a", "1abc", "bad handle", "bad.name", "a".repeat(25))) {
            val res = store.upsertCustom(
                SubagentDefinition(
                    id = "",
                    handle = invalid,
                    displayName = "Bad",
                    description = "Desc",
                    instructions = "Do work",
                ),
            )
            assertTrue("Expected failure for invalid handle '$invalid'", res.isFailure)
        }

        val blankInstr = store.upsertCustom(
            SubagentDefinition(
                id = "",
                handle = "doc_writer",
                displayName = "Docs",
                description = "Writes docs",
                instructions = "   ",
            ),
        )
        assertTrue(blankInstr.isFailure)
        assertTrue(store.customSubagents.value.isEmpty())
    }

    @Test
    fun upsertUpdatesExistingAndDeleteRemovesFromDisk() = runTest {
        val file = File(tempFolder.root, "custom_subagents.json")
        val store = SubagentStore(file)

        val first = store.upsertCustom(
            SubagentDefinition(
                id = "",
                handle = "perf_check",
                displayName = "Perf Check",
                description = "Old description",
                instructions = "Check allocations",
                maxToolRounds = 99,
            ),
        ).getOrThrow()
        assertEquals(10, first.maxToolRounds)

        val updated = store.upsertCustom(
            first.copy(
                description = "Updated description",
                permissionTier = SubagentPermissionTier.READ_WRITE,
            ),
        ).getOrThrow()
        assertEquals(first.id, updated.id)
        assertEquals(1, store.customSubagents.value.size)
        assertEquals("Updated description", store.findByHandle("perf_check")?.description)
        assertEquals(SubagentPermissionTier.READ_WRITE, store.findByHandle("perf_check")?.permissionTier)

        assertFalse(store.deleteCustom("unknown-id"))
        assertTrue(store.deleteCustom(first.id))
        assertTrue(store.customSubagents.value.isEmpty())
        assertNull(store.findByHandle("perf_check"))

        val reloaded = SubagentStore(file)
        assertTrue(reloaded.customSubagents.value.isEmpty())
    }

    @Test
    fun corruptJsonFileRecoversGracefully() {
        val file = File(tempFolder.root, "custom_subagents.json")
        file.writeText("{not valid json[[[")
        val store = SubagentStore(file)
        assertTrue(store.customSubagents.value.isEmpty())
        assertEquals(BUILT_IN_SUBAGENTS.size, store.allSubagents.value.size)
    }
}
