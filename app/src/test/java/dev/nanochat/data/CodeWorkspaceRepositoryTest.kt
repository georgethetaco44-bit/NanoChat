package dev.nanochat.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeWorkspaceRepositoryTest {

    private class FakeCodeWorkspaceDao : CodeWorkspaceDao {
        val rows = linkedMapOf<Long, CodeWorkspaceEntity>()
        var nextId = 1L
        var insertOverride: ((CodeWorkspaceEntity) -> Long)? = null

        override fun observeWorkspaces(): Flow<List<CodeWorkspaceOverview>> = emptyFlow()
        override suspend fun allWorkspaces(): List<CodeWorkspaceEntity> = rows.values.toList()
        override fun observeWorkspace(id: Long): Flow<CodeWorkspaceEntity?> = emptyFlow()
        override suspend fun workspace(id: Long): CodeWorkspaceEntity? = rows[id]
        override suspend fun findByKindAndRootPath(kind: String, rootPath: String): CodeWorkspaceEntity? =
            rows.values.firstOrNull { it.kind == kind && it.rootPath == rootPath }

        override suspend fun insert(workspace: CodeWorkspaceEntity): Long {
            insertOverride?.let { return it(workspace) }
            val id = if (workspace.id == 0L) nextId++ else workspace.id
            rows[id] = workspace.copy(id = id)
            return id
        }

        override suspend fun updateDetails(id: Long, name: String, description: String, updatedAt: Long) {
            rows[id]?.let {
                rows[id] = it.copy(name = name, description = description, updatedAt = updatedAt)
            }
        }

        override suspend fun touch(id: Long, updatedAt: Long) {
            rows[id]?.let { rows[id] = it.copy(updatedAt = updatedAt) }
        }

        override suspend fun clearConversationWorkspaceLinks(workspaceId: Long) = Unit
        override suspend fun deleteRow(id: Long) {
            rows.remove(id)
        }
    }

    @Test
    fun createManagedWorkspacePersistsRowAndDirectory() = runTest {
        val root = Files.createTempDirectory("ws_repo_test").toFile()
        try {
            val dao = FakeCodeWorkspaceDao()
            val repo = CodeWorkspaceRepository(dao, root)

            val created = repo.createManagedWorkspace("  My App  ", "  Desc  ")

            assertEquals(1L, created.id)
            assertEquals("My App", created.name)
            assertEquals("Desc", created.description)
            assertTrue(File(root, created.rootPath).isDirectory)
            assertEquals(created, dao.rows[1L])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun createManagedWorkspaceCleansUpDirectoryWhenInsertFails() = runTest {
        val root = Files.createTempDirectory("ws_repo_fail").toFile()
        try {
            val dao = FakeCodeWorkspaceDao().apply {
                insertOverride = { throw IllegalStateException("DB write failed") }
            }
            val repo = CodeWorkspaceRepository(dao, root)

            val error = runCatching {
                repo.createManagedWorkspace("Broken", "")
            }.exceptionOrNull()

            assertTrue(error is IllegalStateException)
            assertTrue(root.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun createManagedWorkspaceThrowsWhenDirectoryCannotBeCreated() = runTest {
        val blocker = Files.createTempFile("ws_repo_blocker", ".tmp").toFile()
        try {
            val dao = FakeCodeWorkspaceDao()
            val repo = CodeWorkspaceRepository(dao, blocker)

            val error = runCatching {
                repo.createManagedWorkspace("Blocked", "")
            }.exceptionOrNull()

            assertTrue(error is IOException)
            assertTrue(dao.rows.isEmpty())
        } finally {
            blocker.delete()
        }
    }

    @Test
    fun renameWorkspaceRejectsBlankNameAndMissingRow() = runTest {
        val root = Files.createTempDirectory("ws_repo_rename").toFile()
        try {
            val dao = FakeCodeWorkspaceDao()
            val repo = CodeWorkspaceRepository(dao, root)
            val created = repo.createManagedWorkspace("Initial", "")

            val blankErr = runCatching { repo.renameWorkspace(created.id, "   ", null) }.exceptionOrNull()
            assertTrue(blankErr is IllegalArgumentException)

            val missingErr = runCatching { repo.renameWorkspace(999L, "Valid", null) }.exceptionOrNull()
            assertTrue(missingErr is IllegalStateException)

            repo.renameWorkspace(created.id, "Updated", "New desc")
            assertEquals("Updated", dao.rows[created.id]?.name)
            assertEquals("New desc", dao.rows[created.id]?.description)
            assertFalse(dao.rows.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
