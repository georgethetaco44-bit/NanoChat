package dev.nanochat.data

import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Manages persisted Code Mode workspaces: in-app multi-file directories under [workspacesDir]
 * as well as linked external device folders via Android SAF tree URIs.
 */
class CodeWorkspaceRepository(
    private val dao: CodeWorkspaceDao,
    private val workspacesDir: File,
) {
    val workspaces: Flow<List<CodeWorkspaceOverview>> = dao.observeWorkspaces()

    fun observeWorkspace(id: Long): Flow<CodeWorkspaceEntity?> = dao.observeWorkspace(id)

    suspend fun workspaceOnce(id: Long): CodeWorkspaceEntity? = dao.workspace(id)

    suspend fun allWorkspacesOnce(): List<CodeWorkspaceEntity> = dao.allWorkspaces()

    suspend fun createManagedWorkspace(
        name: String,
        description: String = "",
    ): CodeWorkspaceEntity = withContext(Dispatchers.IO) {
        val cleanName = name.trim().ifEmpty { "Scratch workspace" }
        val folderKey = UUID.randomUUID().toString()
        val dir = File(workspacesDir, folderKey)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Couldn't create workspace folder.")
        }
        val now = System.currentTimeMillis()
        val entity = CodeWorkspaceEntity(
            name = cleanName,
            kind = CodeWorkspaceEntity.KIND_MANAGED,
            rootPath = folderKey,
            description = description.trim(),
            createdAt = now,
            updatedAt = now,
        )
        val id = try {
            dao.insert(entity)
        } catch (e: Throwable) {
            runCatching { dir.deleteRecursively() }
            throw e
        }
        if (id <= 0L) {
            runCatching { dir.deleteRecursively() }
            throw IOException("Couldn't save workspace.")
        }
        entity.copy(id = id)
    }

    suspend fun linkSafWorkspace(
        treeUriString: String,
        displayName: String,
        description: String = "",
    ): CodeWorkspaceEntity {
        val cleanUri = treeUriString.trim()
        require(cleanUri.isNotEmpty()) { "SAF tree URI cannot be blank." }
        val existing = dao.findByKindAndRootPath(CodeWorkspaceEntity.KIND_SAF, cleanUri)
        val now = System.currentTimeMillis()
        if (existing != null) {
            dao.touch(existing.id, now)
            return existing.copy(updatedAt = now)
        }
        val cleanName = displayName.trim().ifEmpty { "Linked folder" }
        val entity = CodeWorkspaceEntity(
            name = cleanName,
            kind = CodeWorkspaceEntity.KIND_SAF,
            rootPath = cleanUri,
            description = description.trim(),
            createdAt = now,
            updatedAt = now,
        )
        val id = dao.insert(entity)
        return entity.copy(id = id)
    }

    suspend fun renameWorkspace(id: Long, name: String, description: String? = null) {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "Workspace name is required." }
        val existing = dao.workspace(id)
            ?: throw IllegalStateException("Workspace no longer exists.")
        dao.updateDetails(
            id = id,
            name = cleanName,
            description = description?.trim() ?: existing.description,
            updatedAt = System.currentTimeMillis(),
        )
    }

    suspend fun touch(id: Long) {
        dao.touch(id, System.currentTimeMillis())
    }

    fun resolveManagedDir(workspace: CodeWorkspaceEntity): File {
        require(!workspace.isSaf) { "SAF workspace does not have a local managed dir" }
        val rootCanonical = workspacesDir.canonicalFile
        val target = File(rootCanonical, workspace.rootPath).canonicalFile
        require(target == rootCanonical || target.toPath().startsWith(rootCanonical.toPath())) {
            "Invalid managed workspace path: ${workspace.rootPath}"
        }
        return target
    }

    suspend fun deleteWorkspace(id: Long) {
        val deleted = dao.deleteWorkspaceAndDetachConversations(id) ?: return
        if (!deleted.isSaf && deleted.rootPath.isNotBlank()) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val dir = resolveManagedDir(deleted)
                    if (dir.exists() && dir != workspacesDir.canonicalFile) {
                        dir.deleteRecursively()
                    }
                }
            }
        }
    }
}
