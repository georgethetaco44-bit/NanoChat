package dev.nanochat.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProjectRepositoryTest {

    private class FakeProjectDao : ProjectDao {
        val projects = linkedMapOf<Long, ProjectEntity>()
        val sources = linkedMapOf<Long, ProjectSourceEntity>()
        val conversations = linkedMapOf<Long, ConversationEntity>()
        val chatAttachmentPathsByConversation = mutableMapOf<Long, MutableList<String>>()
        private var nextProjectId = 1L
        private var nextSourceId = 1L

        override fun observeProjectOverviews(): Flow<List<ProjectOverview>> = emptyFlow()
        override fun observeProject(id: Long): Flow<ProjectEntity?> = emptyFlow()
        override suspend fun project(id: Long): ProjectEntity? = projects[id]

        override suspend fun insertProject(project: ProjectEntity): Long {
            val id = if (project.id == 0L) nextProjectId++ else project.id
            projects[id] = project.copy(id = id)
            return id
        }

        override suspend fun updateProjectDetails(
            id: Long,
            name: String,
            description: String,
            instructions: String,
            updatedAt: Long,
        ) {
            projects[id]?.let {
                projects[id] = it.copy(
                    name = name,
                    description = description,
                    instructions = instructions,
                    updatedAt = updatedAt,
                )
            }
        }

        override suspend fun touchProject(id: Long, updatedAt: Long) {
            projects[id]?.let { projects[id] = it.copy(updatedAt = updatedAt) }
        }

        override suspend fun deleteProjectRow(id: Long) {
            projects.remove(id)
            sources.entries.removeAll { it.value.projectId == id }
        }

        override fun observeSources(projectId: Long): Flow<List<ProjectSourceEntity>> = emptyFlow()

        override suspend fun sources(projectId: Long): List<ProjectSourceEntity> =
            sources.values
                .filter { it.projectId == projectId }
                .sortedWith(compareBy<ProjectSourceEntity> { it.createdAt }.thenBy { it.id })

        override suspend fun enabledSources(projectId: Long): List<ProjectSourceEntity> =
            sources(projectId).filter { it.enabled }

        override suspend fun source(id: Long): ProjectSourceEntity? = sources[id]

        override suspend fun insertSource(source: ProjectSourceEntity): Long {
            val id = if (source.id == 0L) nextSourceId++ else source.id
            sources[id] = source.copy(id = id)
            return id
        }

        override suspend fun insertSources(sources: List<ProjectSourceEntity>): List<Long> =
            sources.map { insertSource(it) }

        override suspend fun updateSourceContent(id: Long, title: String, text: String?, updatedAt: Long) {
            sources[id]?.let {
                sources[id] = it.copy(title = title, text = text, updatedAt = updatedAt)
            }
        }

        override suspend fun updateSourceEnabled(id: Long, enabled: Boolean, updatedAt: Long) {
            sources[id]?.let {
                sources[id] = it.copy(enabled = enabled, updatedAt = updatedAt)
            }
        }

        override suspend fun deleteSourceRow(id: Long) {
            sources.remove(id)
        }

        override suspend fun sourcePath(id: Long): String? = sources[id]?.path

        override suspend fun allSourceImagePaths(): List<String> = sources.values.mapNotNull { it.path }

        override fun observeProjectConversations(projectId: Long): Flow<List<ConversationEntity>> = emptyFlow()

        override suspend fun conversation(id: Long): ConversationEntity? = conversations[id]

        override suspend fun findChatSummary(projectId: Long, conversationId: Long): ProjectSourceEntity? =
            sources.values.firstOrNull {
                it.projectId == projectId &&
                    it.sourceConversationId == conversationId &&
                    it.kind == ProjectSourceEntity.KIND_CHAT_SUMMARY
            }

        override suspend fun updateChatSummary(id: Long, title: String, text: String, updatedAt: Long) {
            sources[id]?.let {
                sources[id] = it.copy(title = title, text = text, updatedAt = updatedAt)
            }
        }

        override suspend fun projectSourceImagePaths(projectId: Long): List<String> =
            sources.values.filter { it.projectId == projectId }.mapNotNull { it.path }

        override suspend fun projectChatAttachmentPaths(projectId: Long): List<String> =
            conversations.values
                .filter { it.projectId == projectId }
                .flatMap { chatAttachmentPathsByConversation[it.id].orEmpty() }

        override suspend fun deleteProjectConversations(projectId: Long) {
            val removedIds = conversations.values.filter { it.projectId == projectId }.map { it.id }.toSet()
            removedIds.forEach {
                conversations.remove(it)
                chatAttachmentPathsByConversation.remove(it)
            }
            sources.entries.removeAll { it.value.sourceConversationId in removedIds }
        }

        override suspend fun allProjects(): List<ProjectEntity> =
            projects.values.sortedBy { it.id }

        override suspend fun allSources(): List<ProjectSourceEntity> =
            sources.values.sortedBy { it.id }

        override suspend fun clearAllProjects() {
            projects.clear()
            sources.clear()
        }

        override suspend fun insertProjects(items: List<ProjectEntity>) {
            items.forEach { item ->
                val id = if (item.id == 0L) nextProjectId++ else item.id
                if (id >= nextProjectId) nextProjectId = id + 1
                projects[id] = item.copy(id = id)
            }
        }

        override suspend fun insertSourcesReplace(items: List<ProjectSourceEntity>) {
            items.forEach { item ->
                val id = if (item.id == 0L) nextSourceId++ else item.id
                if (id >= nextSourceId) nextSourceId = id + 1
                sources[id] = item.copy(id = id)
            }
        }
    }

    @Test fun createAndUpdateProjectTrimFieldsAndGuardBlankNames() = runTest {
        val dao = FakeProjectDao()
        val repo = ProjectRepository(dao)

        assertNull(repo.createProject("   ", "desc", "inst"))
        assertTrue(dao.projects.isEmpty())

        val id = repo.createProject("  Research  ", "  Q4 notes  ", "  Be concise  ")
        assertNotNull(id)
        val created = repo.projectOnce(id!!)!!
        assertEquals("Research", created.name)
        assertEquals("Q4 notes", created.description)
        assertEquals("Be concise", created.instructions)

        repo.updateProject(id, "   ", "ignored", "ignored")
        assertEquals("Research", repo.projectOnce(id)!!.name)

        repo.updateProject(id, "  Research v2 ", " Updated ", " Cite sources ")
        val updated = repo.projectOnce(id)!!
        assertEquals("Research v2", updated.name)
        assertEquals("Updated", updated.description)
        assertEquals("Cite sources", updated.instructions)
    }

    @Test fun deleteProjectDeletesSourceImagesAndProjectChatAttachmentsOnDisk() = runTest {
        val attachmentsDir = Files.createTempDirectory("nanochat-proj-test-").toFile()
        try {
            val dao = FakeProjectDao()
            val repo = ProjectRepository(dao, attachmentsDir)
            val projectId = repo.createProject("Cleanup Project")!!

            val sourceImg = File(attachmentsDir, "source-diagram.jpg").apply { writeText("img1") }
            val chatImg = File(attachmentsDir, "chat-photo.jpg").apply { writeText("img2") }
            val unrelatedImg = File(attachmentsDir, "other-chat.jpg").apply { writeText("img3") }

            repo.addImportedSources(
                projectId,
                listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "diagram.jpg", path = "source-diagram.jpg")),
            )

            dao.conversations[10L] = ConversationEntity(
                id = 10L,
                title = "Project chat",
                mode = "FULL",
                thinking = false,
                projectId = projectId,
            )
            dao.chatAttachmentPathsByConversation[10L] = mutableListOf("chat-photo.jpg")

            dao.conversations[11L] = ConversationEntity(
                id = 11L,
                title = "Standalone chat",
                mode = "FULL",
                thinking = false,
                projectId = null,
            )
            dao.chatAttachmentPathsByConversation[11L] = mutableListOf("other-chat.jpg")

            assertEquals(listOf("source-diagram.jpg"), repo.allSourceImagePaths())

            repo.deleteProject(projectId)

            assertNull(repo.projectOnce(projectId))
            assertTrue(repo.sourcesOnce(projectId).isEmpty())
            assertNull(dao.conversations[10L])
            assertNotNull(dao.conversations[11L])
            assertFalse(sourceImg.exists())
            assertFalse(chatImg.exists())
            assertTrue(unrelatedImg.exists())
        } finally {
            attachmentsDir.deleteRecursively()
        }
    }

    @Test fun addNoteSourceGuardsBlankTextAndDerivesTitleWhenBlank() = runTest {
        val dao = FakeProjectDao()
        val repo = ProjectRepository(dao)
        val projectId = repo.createProject("Notes")!!

        assertNull(repo.addNoteSource(projectId, "Empty", "   "))

        val noteId = repo.addNoteSource(projectId, "   ", "  First line heading\nBody details  ")
        assertNotNull(noteId)
        val stored = repo.sourcesOnce(projectId).single()
        assertEquals(ProjectSourceEntity.KIND_NOTE, stored.kind)
        assertEquals("First line heading", stored.title)
        assertEquals("First line heading\nBody details", stored.text)
        assertTrue(stored.enabled)
    }

    @Test fun addImportedSourcesPreservesPathTextAndTruncated() = runTest {
        val dao = FakeProjectDao()
        val repo = ProjectRepository(dao)
        val projectId = repo.createProject("Imports")!!

        val ids = repo.addImportedSources(
            projectId,
            listOf(
                AttachmentEntity(
                    kind = AttachmentEntity.KIND_DOCUMENT,
                    name = "spec.pdf",
                    text = "Extracted PDF text",
                    truncated = true,
                ),
                AttachmentEntity(
                    kind = AttachmentEntity.KIND_IMAGE,
                    name = "whiteboard.png",
                    path = "wb-123.jpg",
                    truncated = false,
                ),
            ),
        )

        assertEquals(2, ids.size)
        val sources = repo.sourcesOnce(projectId)
        assertEquals(ProjectSourceEntity.KIND_DOCUMENT, sources[0].kind)
        assertEquals("spec.pdf", sources[0].title)
        assertEquals("Extracted PDF text", sources[0].text)
        assertNull(sources[0].path)
        assertTrue(sources[0].truncated)

        assertEquals(ProjectSourceEntity.KIND_IMAGE, sources[1].kind)
        assertEquals("whiteboard.png", sources[1].title)
        assertNull(sources[1].text)
        assertEquals("wb-123.jpg", sources[1].path)
        assertFalse(sources[1].truncated)
    }

    @Test fun addSourcesReturnsEmptyWhenProjectDoesNotExist() = runTest {
        val dao = FakeProjectDao()
        val repo = ProjectRepository(dao)

        assertNull(repo.addNoteSource(999L, "Orphan", "Some text"))
        val importedIds = repo.addImportedSources(
            999L,
            listOf(AttachmentEntity(kind = AttachmentEntity.KIND_DOCUMENT, name = "a.txt", text = "hello")),
        )
        assertTrue(importedIds.isEmpty())
        assertTrue(dao.sources.isEmpty())
    }

    @Test fun setSourceEnabledAndUpdateSourceContentModifySource() = runTest {
        val dao = FakeProjectDao()
        val repo = ProjectRepository(dao)
        val projectId = repo.createProject("Toggle Test")!!
        val noteId = repo.addNoteSource(projectId, "Initial", "Body v1")!!

        repo.setSourceEnabled(noteId, false)
        assertTrue(repo.enabledSourcesOnce(projectId).isEmpty())
        assertFalse(repo.sourcesOnce(projectId).single().enabled)

        repo.updateSourceContent(noteId, "  Renamed  ", "  Body v2  ")
        val updated = repo.sourcesOnce(projectId).single()
        assertEquals("Renamed", updated.title)
        assertEquals("Body v2", updated.text)
        assertFalse(updated.enabled)
    }

    @Test fun upsertChatSummaryCreatesEnabledTrueAndPreservesEnabledFalseOnUpdate() = runTest {
        val dao = FakeProjectDao()
        val repo = ProjectRepository(dao)
        val projectId = repo.createProject("Notebook")!!
        dao.conversations[20L] = ConversationEntity(
            id = 20L,
            title = "Architecture Chat",
            mode = "FULL",
            thinking = false,
            projectId = projectId,
        )

        val summaryId = repo.upsertChatSummary(projectId, 20L, "Architecture Chat", "Key decision: Room v4")
        assertNotNull(summaryId)
        val created = repo.findChatSummary(projectId, 20L)!!
        assertEquals(summaryId, created.id)
        assertEquals(ProjectSourceEntity.KIND_CHAT_SUMMARY, created.kind)
        assertEquals("Architecture Chat", created.title)
        assertEquals("Key decision: Room v4", created.text)
        assertEquals(20L, created.sourceConversationId)
        assertTrue(created.enabled)

        // User disables the summary; subsequent syncs must preserve enabled = false.
        repo.setSourceEnabled(summaryId!!, false)
        assertFalse(repo.findChatSummary(projectId, 20L)!!.enabled)

        val updatedId = repo.upsertChatSummary(projectId, 20L, "Architecture Chat v2", "Updated summary text")
        assertEquals(summaryId, updatedId)
        val updated = repo.findChatSummary(projectId, 20L)!!
        assertEquals("Architecture Chat v2", updated.title)
        assertEquals("Updated summary text", updated.text)
        assertFalse(updated.enabled)
    }

    @Test fun upsertChatSummaryRejectsMissingOrMismatchedProjectOrConversation() = runTest {
        val dao = FakeProjectDao()
        val repo = ProjectRepository(dao)
        val projectA = repo.createProject("Project A")!!
        val projectB = repo.createProject("Project B")!!
        dao.conversations[30L] = ConversationEntity(
            id = 30L,
            title = "Chat in A",
            mode = "FULL",
            thinking = false,
            projectId = projectA,
        )

        assertNull(repo.upsertChatSummary(999L, 30L, "Title", "Summary"))
        assertNull(repo.upsertChatSummary(projectA, 999L, "Title", "Summary"))
        assertNull(repo.upsertChatSummary(projectB, 30L, "Title", "Summary"))
        assertNull(repo.upsertChatSummary(projectA, 30L, "Title", "   "))
        assertTrue(dao.sources.isEmpty())
    }

    @Test fun deleteSourceRemovesRowAndDeletesRelativeImageFile() = runTest {
        val attachmentsDir = Files.createTempDirectory("nanochat-src-del-").toFile()
        try {
            val dao = FakeProjectDao()
            val repo = ProjectRepository(dao, attachmentsDir)
            val projectId = repo.createProject("Image Sources")!!
            val imgFile = File(attachmentsDir, "diagram-rel.jpg").apply { writeText("bytes") }

            val srcId = repo.addImportedSources(
                projectId,
                listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "diagram.jpg", path = "diagram-rel.jpg")),
            ).single()

            repo.deleteSource(srcId)

            assertTrue(repo.sourcesOnce(projectId).isEmpty())
            assertFalse(imgFile.exists())
        } finally {
            attachmentsDir.deleteRecursively()
        }
    }
}
