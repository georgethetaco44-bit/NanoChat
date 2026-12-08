package dev.nanochat.data

import dev.nanochat.ai.NanoMode
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

class ChatRepository(private val dao: ChatDao, private val attachmentsDir: File? = null) {
    val conversations: Flow<List<ConversationEntity>> = dao.observeConversations()
    val chatConversations: Flow<List<ConversationEntity>> = dao.observeChatConversations()
    val codeConversations: Flow<List<ConversationEntity>> = dao.observeCodeConversations()
    val latestReply: Flow<MessageEntity?> = dao.observeLatestReply()

    fun observeWorkspaceConversations(workspaceId: Long) = dao.observeWorkspaceConversations(workspaceId)

    fun conversation(id: Long) = dao.observeConversation(id)
    fun messages(conversationId: Long) = dao.observeMessages(conversationId)
    suspend fun messagesOnce(conversationId: Long) = dao.messages(conversationId)
    suspend fun conversationOnce(id: Long) = dao.conversation(id)
    suspend fun allAttachmentPaths(): List<String> = dao.allAttachmentPaths()

    suspend fun create(
        firstMessage: String,
        mode: NanoMode,
        thinking: Boolean,
        webSearch: Boolean = false,
        presetId: String? = null,
        projectId: Long? = null,
        agentMode: Boolean = false,
        workspaceId: Long? = null,
        codeInteractionMode: String = "CODE",
        reviewEditsOverride: Boolean? = null,
    ): Long =
        dao.insertConversation(
            ConversationEntity(
                title = titleFrom(firstMessage),
                mode = mode.name,
                thinking = thinking,
                webSearch = webSearch,
                presetId = presetId,
                projectId = projectId,
                agentMode = agentMode,
                workspaceId = workspaceId,
                codeInteractionMode = codeInteractionMode,
                reviewEditsOverride = reviewEditsOverride,
            ),
        )

    fun search(query: String): Flow<List<ConversationEntity>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return conversations
        val likeQuery = escapeLikeQuery(trimmed)
        val ftsQuery = buildFtsMatchQuery(trimmed)
        return if (ftsQuery != null) {
            dao.searchConversations(ftsQuery = ftsQuery, likeQuery = likeQuery)
        } else {
            dao.searchConversationsLikeOnly(likeQuery = likeQuery)
        }
    }

    fun searchChats(query: String): Flow<List<ConversationEntity>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return chatConversations
        val likeQuery = escapeLikeQuery(trimmed)
        val ftsQuery = buildFtsMatchQuery(trimmed)
        return if (ftsQuery != null) {
            dao.searchChatConversations(ftsQuery = ftsQuery, likeQuery = likeQuery)
        } else {
            dao.searchChatConversationsLikeOnly(likeQuery = likeQuery)
        }
    }

    fun searchCodeSessions(query: String): Flow<List<ConversationEntity>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return codeConversations
        val likeQuery = escapeLikeQuery(trimmed)
        val ftsQuery = buildFtsMatchQuery(trimmed)
        return if (ftsQuery != null) {
            dao.searchCodeConversations(ftsQuery = ftsQuery, likeQuery = likeQuery)
        } else {
            dao.searchCodeConversationsLikeOnly(likeQuery = likeQuery)
        }
    }

    suspend fun setPinned(id: Long, pinned: Boolean) = dao.updatePinned(id, pinned)

    suspend fun setPreset(id: Long, presetId: String?) = dao.updatePreset(id, presetId)

    suspend fun setCompaction(id: Long, summary: String?, beforeMessageId: Long?) {
        val cleanSummary = summary?.trim()?.takeIf { it.isNotEmpty() }
        dao.updateCompaction(id, cleanSummary, if (cleanSummary == null) null else beforeMessageId)
    }

    suspend fun applyAutoTitle(id: Long, title: String) {
        val trimmed = title.trim()
        if (trimmed.isNotEmpty()) {
            dao.applyAutoTitleIfUncustomized(id, trimmed, System.currentTimeMillis())
        }
    }

    suspend fun addMessage(message: MessageEntity, attachments: List<AttachmentEntity> = emptyList()): Long? {
        val preview = messagePreview(message, attachments)
        return dao.insertMessageWithAttachments(message, attachments, System.currentTimeMillis(), preview)
    }

    suspend fun deleteMessage(id: Long) = dao.deleteMessage(id)

    suspend fun deleteMessageWithFiles(conversationId: Long, messageId: Long) {
        val conv = dao.conversation(conversationId) ?: return
        val messages = dao.messages(conversationId)
        val targetIndex = messages.indexOfFirst { it.message.id == messageId }
        if (targetIndex < 0) return
        val paths = dao.deleteMessageAndCollectPaths(messageId)
        clearCompactionIfAffected(conv, messages, targetIndex)
        refreshPreview(conversationId, conv.projectId)
        deleteFiles(paths)
    }

    suspend fun editMessageAndTrimAfter(conversationId: Long, messageId: Long, newText: String): Boolean {
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return false
        val conv = dao.conversation(conversationId) ?: return false
        val messages = dao.messages(conversationId)
        val targetIndex = messages.indexOfFirst { it.message.id == messageId }
        if (targetIndex < 0) return false
        dao.updateMessageText(messageId, trimmed)
        val deletedPaths = dao.deleteMessagesAfterAndCollectPaths(conversationId, messageId)
        clearCompactionIfAffected(conv, messages, targetIndex)
        refreshPreview(conversationId, conv.projectId)
        deleteFiles(deletedPaths)
        return true
    }

    suspend fun forkConversation(
        sourceConversationId: Long,
        upToMessageId: Long,
        overrideLastUserText: String? = null,
    ): Long? {
        val src = dao.conversation(sourceConversationId) ?: return null
        val allMessages = dao.messages(sourceConversationId)
        val upToIndex = allMessages.indexOfFirst { it.message.id == upToMessageId }
        if (upToIndex < 0) return null
        val slice = allMessages.subList(0, upToIndex + 1)
        val overrideText = overrideLastUserText?.trim()?.takeIf { it.isNotEmpty() }

        val copiedFiles = mutableListOf<File>()
        val copiedItems = try {
            withContext(Dispatchers.IO) {
                slice.mapIndexed { index, item ->
                    val effectiveText = if (index == slice.lastIndex && overrideText != null) {
                        overrideText
                    } else {
                        item.message.text
                    }
                    val copiedAttachments = item.attachments.map { att ->
                        if (att.isImage && att.path != null) {
                            val srcFile = resolveAttachmentFile(att.path)
                            if (srcFile.exists() && srcFile.isFile) {
                                val (newPath, dstFile) = duplicateImageFile(srcFile)
                                copiedFiles.add(dstFile)
                                att.copy(id = 0, messageId = 0, path = newPath)
                            } else {
                                att.copy(id = 0, messageId = 0)
                            }
                        } else {
                            att.copy(id = 0, messageId = 0)
                        }
                    }
                    MessageWithAttachments(
                        message = item.message.copy(text = effectiveText),
                        attachments = copiedAttachments,
                    )
                }
            }
        } catch (t: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                copiedFiles.forEach { runCatching { it.delete() } }
            }
            throw t
        }

        val now = System.currentTimeMillis()
        val forkedConversation = ConversationEntity(
            title = forkTitleFrom(src.title),
            mode = src.mode,
            thinking = src.thinking,
            webSearch = src.webSearch,
            pinned = false,
            presetId = src.presetId,
            projectId = src.projectId,
            preview = computeConversationPreview(copiedItems),
            createdAt = now,
            updatedAt = now,
            compactedSummary = null,
            compactedBeforeMessageId = null,
            titleCustomized = src.titleCustomized,
            titleAutoGenerated = src.titleAutoGenerated,
            agentMode = src.agentMode,
            workspaceId = src.workspaceId,
            codeInteractionMode = src.codeInteractionMode,
            reviewEditsOverride = src.reviewEditsOverride,
        )
        return try {
            dao.insertForkedConversation(
                conversation = forkedConversation,
                messagesWithAttachments = copiedItems,
                compactedSummary = src.compactedSummary,
                oldCompactedBeforeMessageId = src.compactedBeforeMessageId,
            )
        } catch (t: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                copiedFiles.forEach { runCatching { it.delete() } }
            }
            throw t
        }
    }

    suspend fun rename(id: Long, title: String) {
        val trimmed = title.trim()
        if (trimmed.isNotEmpty()) dao.renameConversation(id, trimmed, System.currentTimeMillis())
    }

    suspend fun setOptions(id: Long, mode: NanoMode, thinking: Boolean, webSearch: Boolean, agentMode: Boolean = false) {
        dao.updateOptions(id, mode.name, thinking, webSearch, agentMode)
    }

    suspend fun setCodeOptions(
        id: Long,
        mode: NanoMode,
        thinking: Boolean,
        webSearch: Boolean,
        codeInteractionMode: String,
        reviewEditsOverride: Boolean?,
    ) {
        dao.updateCodeOptions(id, mode.name, thinking, webSearch, codeInteractionMode, reviewEditsOverride)
    }

    suspend fun setWorkspaceId(id: Long, workspaceId: Long?) {
        dao.updateWorkspaceId(id, workspaceId)
    }

    /** Deletes the conversation and the image files its messages referenced. */
    suspend fun delete(id: Long) {
        val files = dao.deleteConversationAndCollectPaths(id)
        deleteFiles(files)
    }

    private suspend fun clearCompactionIfAffected(
        conv: ConversationEntity,
        messages: List<MessageWithAttachments>,
        affectedIndex: Int,
    ) {
        val cutoffId = conv.compactedBeforeMessageId ?: return
        val cutoffIndex = messages.indexOfFirst { it.message.id == cutoffId }
        val affected = cutoffIndex < 0 || affectedIndex <= cutoffIndex
        if (affected) {
            dao.updateCompaction(conv.id, null, null)
        }
    }

    private suspend fun refreshPreview(conversationId: Long, projectId: Long?) {
        val remaining = dao.messages(conversationId)
        val now = System.currentTimeMillis()
        dao.updatePreview(conversationId, now, computeConversationPreview(remaining))
        projectId?.let { dao.touchProject(it, now) }
    }

    private fun messagePreview(message: MessageEntity, attachments: List<AttachmentEntity>): String? = when {
        message.status == MessageEntity.STATUS_ERROR && message.text.isBlank() -> null
        message.text.isNotBlank() -> message.text.take(160)
        attachments.isNotEmpty() -> attachments.first().name.take(160)
        else -> null
    }

    private fun computeConversationPreview(messages: List<MessageWithAttachments>): String {
        for (i in messages.indices.reversed()) {
            val item = messages[i]
            val p = messagePreview(item.message, item.attachments)
            if (p != null) return p
        }
        return ""
    }

    private fun resolveAttachmentFile(path: String): File =
        if (File(path).isAbsolute || attachmentsDir == null) File(path) else File(attachmentsDir, path)

    private fun duplicateImageFile(srcFile: File): Pair<String, File> {
        val fileName = "${UUID.randomUUID()}.jpg"
        return if (attachmentsDir != null) {
            attachmentsDir.mkdirs()
            val dstFile = File(attachmentsDir, fileName)
            srcFile.copyTo(dstFile, overwrite = false)
            fileName to dstFile
        } else {
            val dstDir = srcFile.parentFile ?: File(".")
            dstDir.mkdirs()
            val dstFile = File(dstDir, fileName)
            srcFile.copyTo(dstFile, overwrite = false)
            dstFile.absolutePath to dstFile
        }
    }

    private suspend fun deleteFiles(paths: List<String>) {
        if (paths.isEmpty()) return
        withContext(Dispatchers.IO) {
            paths.forEach {
                val file = resolveAttachmentFile(it)
                runCatching { file.delete() }
            }
        }
    }

    private fun titleFrom(text: String): String {
        val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        return if (line.length <= 48) line.ifEmpty { "New chat" } else line.take(47).trimEnd() + "…"
    }

    private fun forkTitleFrom(title: String): String {
        val clean = title.trim().ifEmpty { "New chat" }
        val base = if (clean.length <= 72) clean else clean.take(71).trimEnd() + "…"
        return "$base (fork)"
    }
}
