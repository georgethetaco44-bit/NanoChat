package dev.nanochat.data

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

class ProjectRepository(private val dao: ProjectDao, private val attachmentsDir: File? = null) {
    val projects: Flow<List<ProjectOverview>> = dao.observeProjectOverviews()

    fun observeProject(id: Long): Flow<ProjectEntity?> = dao.observeProject(id)

    suspend fun projectOnce(id: Long): ProjectEntity? = dao.project(id)

    fun observeSources(projectId: Long): Flow<List<ProjectSourceEntity>> = dao.observeSources(projectId)

    suspend fun sourcesOnce(projectId: Long): List<ProjectSourceEntity> = dao.sources(projectId)

    suspend fun enabledSourcesOnce(projectId: Long): List<ProjectSourceEntity> = dao.enabledSources(projectId)

    fun observeProjectConversations(projectId: Long): Flow<List<ConversationEntity>> =
        dao.observeProjectConversations(projectId)

    suspend fun allSourceImagePaths(): List<String> = dao.allSourceImagePaths()

    suspend fun createProject(
        name: String,
        description: String = "",
        instructions: String = "",
    ): Long? {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) return null
        val now = System.currentTimeMillis()
        return dao.insertProject(
            ProjectEntity(
                name = trimmedName,
                description = description.trim(),
                instructions = instructions.trim(),
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    suspend fun updateProject(
        id: Long,
        name: String,
        description: String,
        instructions: String,
    ) {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) return
        dao.updateProjectDetails(
            id = id,
            name = trimmedName,
            description = description.trim(),
            instructions = instructions.trim(),
            updatedAt = System.currentTimeMillis(),
        )
    }

    /** Deletes the project, its chats, its sources, and all associated image files on disk. */
    suspend fun deleteProject(id: Long) {
        val files = dao.deleteProjectAndCollectPaths(id)
        deleteFiles(files)
    }

    suspend fun addNoteSource(projectId: Long, title: String, text: String): Long? {
        val trimmedText = text.trim()
        if (trimmedText.isEmpty()) return null
        val resolvedTitle = title.trim().ifEmpty { titleFrom(trimmedText) }
        val now = System.currentTimeMillis()
        return dao.addSourcesIfProjectExists(
            projectId = projectId,
            sources = listOf(
                ProjectSourceEntity(
                    projectId = projectId,
                    kind = ProjectSourceEntity.KIND_NOTE,
                    title = resolvedTitle,
                    text = trimmedText,
                    enabled = true,
                    createdAt = now,
                    updatedAt = now,
                ),
            ),
            now = now,
        ).firstOrNull()
    }

    suspend fun addImportedSources(projectId: Long, attachments: List<AttachmentEntity>): List<Long> {
        if (attachments.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val sources = attachments.map { att ->
            ProjectSourceEntity(
                projectId = projectId,
                kind = if (att.isImage) ProjectSourceEntity.KIND_IMAGE else ProjectSourceEntity.KIND_DOCUMENT,
                title = att.name.trim().ifEmpty { "Untitled source" },
                text = att.text,
                path = att.path,
                enabled = true,
                truncated = att.truncated,
                createdAt = now,
                updatedAt = now,
            )
        }
        return dao.addSourcesIfProjectExists(projectId, sources, now)
    }

    suspend fun updateSourceContent(id: Long, title: String, text: String?) {
        val existing = dao.source(id) ?: return
        val trimmedTitle = title.trim().ifEmpty { existing.title }
        val resolvedText = if (existing.isImage) existing.text else text?.trim()
        if (!existing.isImage && resolvedText.isNullOrEmpty()) return
        val now = System.currentTimeMillis()
        dao.updateSourceContent(id, trimmedTitle, resolvedText, now)
        dao.touchProject(existing.projectId, now)
    }

    suspend fun setSourceEnabled(id: Long, enabled: Boolean) {
        val existing = dao.source(id) ?: return
        val now = System.currentTimeMillis()
        dao.updateSourceEnabled(id, enabled, now)
        dao.touchProject(existing.projectId, now)
    }

    /** Deletes a single source and any backing image file on disk. */
    suspend fun deleteSource(id: Long) {
        val path = dao.deleteSourceAndCollectPath(id)
        if (path != null) {
            deleteFiles(listOf(path))
        }
    }

    suspend fun findChatSummary(projectId: Long, conversationId: Long): ProjectSourceEntity? =
        dao.findChatSummary(projectId, conversationId)

    suspend fun upsertChatSummary(
        projectId: Long,
        conversationId: Long,
        title: String,
        summaryText: String,
    ): Long? {
        val trimmedText = summaryText.trim()
        if (trimmedText.isEmpty()) return null
        val resolvedTitle = title.trim().ifEmpty { "Chat summary" }
        return dao.upsertChatSummary(
            projectId = projectId,
            conversationId = conversationId,
            title = resolvedTitle,
            summaryText = trimmedText,
            now = System.currentTimeMillis(),
        )
    }

    private suspend fun deleteFiles(paths: List<String>) {
        if (paths.isEmpty()) return
        withContext(Dispatchers.IO) {
            paths.forEach {
                val file = if (File(it).isAbsolute || attachmentsDir == null) File(it) else File(attachmentsDir, it)
                runCatching { file.delete() }
            }
        }
    }

    private fun titleFrom(text: String): String {
        val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        return if (line.length <= 48) line.ifEmpty { "Note" } else line.take(47).trimEnd() + "…"
    }
}
