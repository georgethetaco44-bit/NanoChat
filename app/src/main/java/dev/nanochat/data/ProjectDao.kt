package dev.nanochat.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ProjectDao {
    @Query(
        """
        SELECT p.*,
               (SELECT COUNT(*) FROM project_sources s WHERE s.projectId = p.id) AS sourceCount,
               (SELECT COUNT(*) FROM project_sources s WHERE s.projectId = p.id AND s.enabled = 1) AS enabledSourceCount,
               (SELECT COUNT(*) FROM conversations c WHERE c.projectId = p.id) AS chatCount
        FROM projects p
        ORDER BY p.updatedAt DESC, p.id DESC
        """,
    )
    fun observeProjectOverviews(): Flow<List<ProjectOverview>>

    @Query("SELECT * FROM projects WHERE id = :id")
    fun observeProject(id: Long): Flow<ProjectEntity?>

    @Query("SELECT * FROM projects WHERE id = :id")
    suspend fun project(id: Long): ProjectEntity?

    @Insert
    suspend fun insertProject(project: ProjectEntity): Long

    @Query("UPDATE projects SET name = :name, description = :description, instructions = :instructions, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateProjectDetails(
        id: Long,
        name: String,
        description: String,
        instructions: String,
        updatedAt: Long,
    )

    @Query("UPDATE projects SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touchProject(id: Long, updatedAt: Long)

    @Query("DELETE FROM projects WHERE id = :id")
    suspend fun deleteProjectRow(id: Long)

    @Query("SELECT * FROM project_sources WHERE projectId = :projectId ORDER BY updatedAt DESC, id DESC")
    fun observeSources(projectId: Long): Flow<List<ProjectSourceEntity>>

    @Query("SELECT * FROM project_sources WHERE projectId = :projectId ORDER BY createdAt ASC, id ASC")
    suspend fun sources(projectId: Long): List<ProjectSourceEntity>

    @Query("SELECT * FROM project_sources WHERE projectId = :projectId AND enabled = 1 ORDER BY createdAt ASC, id ASC")
    suspend fun enabledSources(projectId: Long): List<ProjectSourceEntity>

    @Query("SELECT * FROM project_sources WHERE id = :id")
    suspend fun source(id: Long): ProjectSourceEntity?

    @Insert
    suspend fun insertSource(source: ProjectSourceEntity): Long

    @Insert
    suspend fun insertSources(sources: List<ProjectSourceEntity>): List<Long>

    @Query("UPDATE project_sources SET title = :title, text = :text, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateSourceContent(id: Long, title: String, text: String?, updatedAt: Long)

    @Query("UPDATE project_sources SET enabled = :enabled, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateSourceEnabled(id: Long, enabled: Boolean, updatedAt: Long)

    @Query("DELETE FROM project_sources WHERE id = :id")
    suspend fun deleteSourceRow(id: Long)

    @Query("SELECT path FROM project_sources WHERE id = :id")
    suspend fun sourcePath(id: Long): String?

    @Query("SELECT path FROM project_sources WHERE path IS NOT NULL")
    suspend fun allSourceImagePaths(): List<String>

    @Query("SELECT * FROM conversations WHERE projectId = :projectId ORDER BY pinned DESC, updatedAt DESC")
    fun observeProjectConversations(projectId: Long): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun conversation(id: Long): ConversationEntity?

    @Query(
        """
        SELECT * FROM project_sources
        WHERE projectId = :projectId
          AND sourceConversationId = :conversationId
          AND kind = '${ProjectSourceEntity.KIND_CHAT_SUMMARY}'
        LIMIT 1
        """,
    )
    suspend fun findChatSummary(projectId: Long, conversationId: Long): ProjectSourceEntity?

    @Query("UPDATE project_sources SET title = :title, text = :text, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateChatSummary(id: Long, title: String, text: String, updatedAt: Long)

    @Query("SELECT path FROM project_sources WHERE projectId = :projectId AND path IS NOT NULL")
    suspend fun projectSourceImagePaths(projectId: Long): List<String>

    @Query(
        """
        SELECT a.path FROM attachments a
        JOIN messages m ON a.messageId = m.id
        JOIN conversations c ON m.conversationId = c.id
        WHERE c.projectId = :projectId AND a.path IS NOT NULL
        """,
    )
    suspend fun projectChatAttachmentPaths(projectId: Long): List<String>

    @Query("DELETE FROM conversations WHERE projectId = :projectId")
    suspend fun deleteProjectConversations(projectId: Long)

    @Query("SELECT * FROM projects ORDER BY id")
    suspend fun allProjects(): List<ProjectEntity>

    @Query("SELECT * FROM project_sources ORDER BY id")
    suspend fun allSources(): List<ProjectSourceEntity>

    @Query("DELETE FROM projects")
    suspend fun clearAllProjects()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertProjects(items: List<ProjectEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSourcesReplace(items: List<ProjectSourceEntity>)

    @Transaction
    suspend fun addSourcesIfProjectExists(
        projectId: Long,
        sources: List<ProjectSourceEntity>,
        now: Long,
    ): List<Long> {
        if (sources.isEmpty() || project(projectId) == null) return emptyList()
        val ids = insertSources(sources.map { it.copy(projectId = projectId, createdAt = now, updatedAt = now) })
        touchProject(projectId, now)
        return ids
    }

    @Transaction
    suspend fun upsertChatSummary(
        projectId: Long,
        conversationId: Long,
        title: String,
        summaryText: String,
        now: Long,
    ): Long? {
        if (project(projectId) == null) return null
        val conv = conversation(conversationId) ?: return null
        if (conv.projectId != projectId) return null
        val existing = findChatSummary(projectId, conversationId)
        val id = if (existing != null) {
            updateChatSummary(existing.id, title, summaryText, now)
            existing.id
        } else {
            insertSource(
                ProjectSourceEntity(
                    projectId = projectId,
                    kind = ProjectSourceEntity.KIND_CHAT_SUMMARY,
                    title = title,
                    text = summaryText,
                    sourceConversationId = conversationId,
                    enabled = true,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        touchProject(projectId, now)
        return id
    }

    @Transaction
    suspend fun deleteSourceAndCollectPath(sourceId: Long): String? {
        val existing = source(sourceId) ?: return null
        deleteSourceRow(sourceId)
        touchProject(existing.projectId, System.currentTimeMillis())
        return existing.path
    }

    @Transaction
    suspend fun deleteProjectAndCollectPaths(projectId: Long): List<String> {
        val paths = projectSourceImagePaths(projectId) + projectChatAttachmentPaths(projectId)
        deleteProjectConversations(projectId)
        deleteProjectRow(projectId)
        return paths
    }
}
