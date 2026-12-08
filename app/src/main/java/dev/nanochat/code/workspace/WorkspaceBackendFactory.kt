package dev.nanochat.code.workspace

import android.content.Context
import android.net.Uri
import dev.nanochat.chat.seedPriorWorkspaceFiles
import dev.nanochat.data.CodeWorkspaceEntity
import dev.nanochat.data.CodeWorkspaceRepository
import dev.nanochat.data.MessageWithAttachments

/**
 * Opens the appropriate [CodeWorkspaceBackend] for a persisted [CodeWorkspaceEntity] and
 * provisions/seeds a managed workspace when a Code Mode session does not yet have one.
 */
class WorkspaceBackendFactory(
    private val context: Context,
    private val repo: CodeWorkspaceRepository,
) {
    fun open(workspace: CodeWorkspaceEntity): CodeWorkspaceBackend =
        if (workspace.isSaf) {
            SafWorkspaceBackend(
                context = context,
                workspaceId = workspace.id,
                displayName = workspace.name,
                treeUri = Uri.parse(workspace.rootPath),
            )
        } else {
            ManagedWorkspaceBackend(
                workspaceId = workspace.id,
                displayName = workspace.name,
                rootDir = repo.resolveManagedDir(workspace),
            )
        }

    suspend fun ensureWorkspaceForConversation(
        @Suppress("UNUSED_PARAMETER") conversationId: Long,
        workspaceId: Long?,
        priorMessages: List<MessageWithAttachments>,
        titleHint: String,
    ): CodeWorkspaceEntity {
        if (workspaceId != null) {
            repo.workspaceOnce(workspaceId)?.let { return it }
        }

        val workspaceName = titleHint
            .trim()
            .take(40)
            .trim()
            .ifEmpty { "Scratch workspace" }

        val created = repo.createManagedWorkspace(name = workspaceName)
        val seededFiles = seedPriorWorkspaceFiles(priorMessages)
        if (seededFiles.isNotEmpty()) {
            val backend = open(created)
            for ((rawPath, content) in seededFiles) {
                val rel = CodePathPolicy.normalizeRelativePath(rawPath, allowHidden = false) ?: continue
                if (CodePathPolicy.isLikelyBinary(rel)) continue
                runCatching { backend.writeFile(rel, content) }
            }
        }
        return created
    }
}
