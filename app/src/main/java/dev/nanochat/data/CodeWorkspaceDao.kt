package dev.nanochat.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface CodeWorkspaceDao {
    @Query(
        """
        SELECT w.*,
               (SELECT COUNT(*) FROM conversations c WHERE c.workspaceId = w.id AND c.agentMode = 1) AS sessionCount
        FROM code_workspaces w
        ORDER BY w.updatedAt DESC, w.id DESC
        """,
    )
    fun observeWorkspaces(): Flow<List<CodeWorkspaceOverview>>

    @Query("SELECT * FROM code_workspaces ORDER BY updatedAt DESC, id DESC")
    suspend fun allWorkspaces(): List<CodeWorkspaceEntity>

    @Query("SELECT * FROM code_workspaces WHERE id = :id")
    fun observeWorkspace(id: Long): Flow<CodeWorkspaceEntity?>

    @Query("SELECT * FROM code_workspaces WHERE id = :id")
    suspend fun workspace(id: Long): CodeWorkspaceEntity?

    @Query("SELECT * FROM code_workspaces WHERE kind = :kind AND rootPath = :rootPath LIMIT 1")
    suspend fun findByKindAndRootPath(kind: String, rootPath: String): CodeWorkspaceEntity?

    @Insert
    suspend fun insert(workspace: CodeWorkspaceEntity): Long

    @Query("UPDATE code_workspaces SET name = :name, description = :description, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateDetails(id: Long, name: String, description: String, updatedAt: Long)

    @Query("UPDATE code_workspaces SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: Long, updatedAt: Long)

    @Query("UPDATE conversations SET workspaceId = NULL WHERE workspaceId = :workspaceId")
    suspend fun clearConversationWorkspaceLinks(workspaceId: Long)

    @Query("DELETE FROM code_workspaces WHERE id = :id")
    suspend fun deleteRow(id: Long)

    @Transaction
    suspend fun deleteWorkspaceAndDetachConversations(id: Long): CodeWorkspaceEntity? {
        val existing = workspace(id) ?: return null
        clearConversationWorkspaceLinks(id)
        deleteRow(id)
        return existing
    }
}
