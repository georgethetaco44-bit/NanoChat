package dev.nanochat.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ChatDao {
    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updatedAt DESC")
    fun observeConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE agentMode = 0 ORDER BY pinned DESC, updatedAt DESC")
    fun observeChatConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE agentMode = 1 ORDER BY pinned DESC, updatedAt DESC")
    fun observeCodeConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE workspaceId = :workspaceId AND agentMode = 1 ORDER BY pinned DESC, updatedAt DESC")
    fun observeWorkspaceConversations(workspaceId: Long): Flow<List<ConversationEntity>>

    @Query("""
        SELECT c.* FROM conversations c
        WHERE c.agentMode = 0
          AND (
              c.title LIKE :likeQuery ESCAPE '\'
              OR EXISTS (
                  SELECT 1 FROM messages m
                  JOIN messages_fts ON m.id = messages_fts.rowid
                  WHERE m.conversationId = c.id
                    AND messages_fts MATCH :ftsQuery
              )
              OR EXISTS (
                  SELECT 1 FROM attachments a
                  JOIN messages m ON a.messageId = m.id
                  WHERE m.conversationId = c.id
                    AND (a.name LIKE :likeQuery ESCAPE '\' OR a.text LIKE :likeQuery ESCAPE '\')
              )
          )
        ORDER BY c.pinned DESC, c.updatedAt DESC
    """)
    fun searchChatConversations(ftsQuery: String, likeQuery: String): Flow<List<ConversationEntity>>

    @Query("""
        SELECT c.* FROM conversations c
        WHERE c.agentMode = 0
          AND (
              c.title LIKE :likeQuery ESCAPE '\'
              OR EXISTS (
                  SELECT 1 FROM messages m
                  WHERE m.conversationId = c.id
                    AND m.text LIKE :likeQuery ESCAPE '\'
              )
              OR EXISTS (
                  SELECT 1 FROM attachments a
                  JOIN messages m ON a.messageId = m.id
                  WHERE m.conversationId = c.id
                    AND (a.name LIKE :likeQuery ESCAPE '\' OR a.text LIKE :likeQuery ESCAPE '\')
              )
          )
        ORDER BY c.pinned DESC, c.updatedAt DESC
    """)
    fun searchChatConversationsLikeOnly(likeQuery: String): Flow<List<ConversationEntity>>

    @Query("""
        SELECT c.* FROM conversations c
        WHERE c.agentMode = 1
          AND (
              c.title LIKE :likeQuery ESCAPE '\'
              OR EXISTS (
                  SELECT 1 FROM messages m
                  JOIN messages_fts ON m.id = messages_fts.rowid
                  WHERE m.conversationId = c.id
                    AND messages_fts MATCH :ftsQuery
              )
              OR EXISTS (
                  SELECT 1 FROM attachments a
                  JOIN messages m ON a.messageId = m.id
                  WHERE m.conversationId = c.id
                    AND (a.name LIKE :likeQuery ESCAPE '\' OR a.text LIKE :likeQuery ESCAPE '\')
              )
          )
        ORDER BY c.pinned DESC, c.updatedAt DESC
    """)
    fun searchCodeConversations(ftsQuery: String, likeQuery: String): Flow<List<ConversationEntity>>

    @Query("""
        SELECT c.* FROM conversations c
        WHERE c.agentMode = 1
          AND (
              c.title LIKE :likeQuery ESCAPE '\'
              OR EXISTS (
                  SELECT 1 FROM messages m
                  WHERE m.conversationId = c.id
                    AND m.text LIKE :likeQuery ESCAPE '\'
              )
              OR EXISTS (
                  SELECT 1 FROM attachments a
                  JOIN messages m ON a.messageId = m.id
                  WHERE m.conversationId = c.id
                    AND (a.name LIKE :likeQuery ESCAPE '\' OR a.text LIKE :likeQuery ESCAPE '\')
              )
          )
        ORDER BY c.pinned DESC, c.updatedAt DESC
    """)
    fun searchCodeConversationsLikeOnly(likeQuery: String): Flow<List<ConversationEntity>>

    @Query("""
        SELECT c.* FROM conversations c
        WHERE c.title LIKE :likeQuery ESCAPE '\'
           OR EXISTS (
               SELECT 1 FROM messages m
               JOIN messages_fts ON m.id = messages_fts.rowid
               WHERE m.conversationId = c.id
                 AND messages_fts MATCH :ftsQuery
           )
           OR EXISTS (
               SELECT 1 FROM attachments a
               JOIN messages m ON a.messageId = m.id
               WHERE m.conversationId = c.id
                 AND (a.name LIKE :likeQuery ESCAPE '\' OR a.text LIKE :likeQuery ESCAPE '\')
           )
        ORDER BY c.pinned DESC, c.updatedAt DESC
    """)
    fun searchConversations(ftsQuery: String, likeQuery: String): Flow<List<ConversationEntity>>

    @Query("""
        SELECT c.* FROM conversations c
        WHERE c.title LIKE :likeQuery ESCAPE '\'
           OR EXISTS (
               SELECT 1 FROM messages m
               WHERE m.conversationId = c.id
                 AND m.text LIKE :likeQuery ESCAPE '\'
           )
           OR EXISTS (
               SELECT 1 FROM attachments a
               JOIN messages m ON a.messageId = m.id
               WHERE m.conversationId = c.id
                 AND (a.name LIKE :likeQuery ESCAPE '\' OR a.text LIKE :likeQuery ESCAPE '\')
           )
        ORDER BY c.pinned DESC, c.updatedAt DESC
    """)
    fun searchConversationsLikeOnly(likeQuery: String): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    fun observeConversation(id: Long): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun conversation(id: Long): ConversationEntity?

    @Insert
    suspend fun insert(conversation: ConversationEntity): Long

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteConversation(id: Long)

    @Transaction
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY createdAt, id")
    fun observeMessages(conversationId: Long): Flow<List<MessageWithAttachments>>

    @Transaction
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY createdAt, id")
    suspend fun messages(conversationId: Long): List<MessageWithAttachments>

    @Insert
    suspend fun insertAttachments(attachments: List<AttachmentEntity>)

    @Query("""SELECT a.path FROM attachments a JOIN messages m ON a.messageId = m.id
              WHERE m.conversationId = :conversationId AND a.path IS NOT NULL""")
    suspend fun attachmentPaths(conversationId: Long): List<String>

    @Query("SELECT path FROM attachments WHERE path IS NOT NULL")
    suspend fun allAttachmentPaths(): List<String>

    @Query("SELECT a.path FROM attachments a WHERE a.messageId = :messageId AND a.path IS NOT NULL")
    suspend fun attachmentPathsForMessage(messageId: Long): List<String>

    @Query("SELECT id FROM messages WHERE conversationId = :conversationId ORDER BY createdAt, id")
    suspend fun orderedMessageIds(conversationId: Long): List<Long>

    @Query("DELETE FROM messages WHERE id IN (:ids)")
    suspend fun deleteMessagesByIds(ids: List<Long>)

    @Query("SELECT path FROM attachments WHERE messageId IN (:messageIds) AND path IS NOT NULL")
    suspend fun attachmentPathsForMessages(messageIds: List<Long>): List<String>

    @Insert
    suspend fun insert(message: MessageEntity): Long

    @Query("UPDATE messages SET text = :text WHERE id = :id")
    suspend fun updateMessageText(id: Long, text: String)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteMessage(id: Long)

    @Query("SELECT * FROM messages WHERE role = 'model' AND status != 'error' AND TRIM(text) != '' ORDER BY createdAt DESC, id DESC LIMIT 1")
    fun observeLatestReply(): Flow<MessageEntity?>

    @Query("UPDATE conversations SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: Long, title: String)

    @Query("UPDATE conversations SET title = :title, titleCustomized = 1 WHERE id = :id")
    suspend fun updateTitleCustomized(id: Long, title: String)

    @Query("UPDATE conversations SET title = :title, titleAutoGenerated = 1 WHERE id = :id")
    suspend fun updateTitleAutoGenerated(id: Long, title: String)

    @Query("UPDATE conversations SET compactedSummary = :summary, compactedBeforeMessageId = :beforeMessageId WHERE id = :id")
    suspend fun updateCompaction(id: Long, summary: String?, beforeMessageId: Long?)

    @Query("UPDATE conversations SET mode = :mode, thinking = :thinking, webSearch = :webSearch, agentMode = :agentMode WHERE id = :id")
    suspend fun updateOptions(id: Long, mode: String, thinking: Boolean, webSearch: Boolean, agentMode: Boolean)

    @Query(
        """
        UPDATE conversations
        SET mode = :mode,
            thinking = :thinking,
            webSearch = :webSearch,
            codeInteractionMode = :codeInteractionMode,
            reviewEditsOverride = :reviewEditsOverride
        WHERE id = :id
        """,
    )
    suspend fun updateCodeOptions(
        id: Long,
        mode: String,
        thinking: Boolean,
        webSearch: Boolean,
        codeInteractionMode: String,
        reviewEditsOverride: Boolean?,
    )

    @Query("UPDATE conversations SET workspaceId = :workspaceId WHERE id = :id")
    suspend fun updateWorkspaceId(id: Long, workspaceId: Long?)

    @Query("UPDATE conversations SET updatedAt = :updatedAt, preview = :preview WHERE id = :id")
    suspend fun updatePreview(id: Long, updatedAt: Long, preview: String)

    @Query("UPDATE conversations SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateTimestamp(id: Long, updatedAt: Long)

    @Query("UPDATE conversations SET pinned = :pinned WHERE id = :id")
    suspend fun updatePinned(id: Long, pinned: Boolean)

    @Query("UPDATE conversations SET presetId = :presetId WHERE id = :id")
    suspend fun updatePreset(id: Long, presetId: String?)

    @Query("UPDATE projects SET updatedAt = :updatedAt WHERE id = :projectId")
    suspend fun touchProject(projectId: Long, updatedAt: Long)

    @Query("UPDATE project_sources SET title = :title, updatedAt = :updatedAt WHERE sourceConversationId = :conversationId AND kind = '${ProjectSourceEntity.KIND_CHAT_SUMMARY}'")
    suspend fun updateSummaryTitleForConversation(conversationId: Long, title: String, updatedAt: Long)

    @Query("SELECT * FROM conversations ORDER BY id")
    suspend fun allConversations(): List<ConversationEntity>

    @Query("SELECT * FROM messages ORDER BY id")
    suspend fun allMessages(): List<MessageEntity>

    @Query("SELECT * FROM attachments ORDER BY id")
    suspend fun allAttachments(): List<AttachmentEntity>

    @Query("DELETE FROM conversations")
    suspend fun clearAllConversations()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertConversations(items: List<ConversationEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessages(items: List<MessageEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAttachmentsReplace(items: List<AttachmentEntity>)

    @Transaction
    suspend fun renameConversation(id: Long, title: String, updatedAt: Long) {
        updateTitleCustomized(id, title)
        updateSummaryTitleForConversation(id, title, updatedAt)
    }

    @Transaction
    suspend fun applyAutoTitleIfUncustomized(id: Long, title: String, updatedAt: Long) {
        val conv = conversation(id) ?: return
        if (conv.titleCustomized) return
        updateTitleAutoGenerated(id, title)
        updateSummaryTitleForConversation(id, title, updatedAt)
    }

    @Transaction
    suspend fun attachmentPathsAfter(conversationId: Long, messageId: Long): List<String> {
        val ids = orderedMessageIds(conversationId)
        val idx = ids.indexOf(messageId)
        if (idx < 0 || idx >= ids.lastIndex) return emptyList()
        val afterIds = ids.subList(idx + 1, ids.size)
        return afterIds.chunked(500).flatMap { attachmentPathsForMessages(it) }
    }

    @Transaction
    suspend fun deleteMessagesAfter(conversationId: Long, messageId: Long) {
        val ids = orderedMessageIds(conversationId)
        val idx = ids.indexOf(messageId)
        if (idx < 0 || idx >= ids.lastIndex) return
        val afterIds = ids.subList(idx + 1, ids.size)
        afterIds.chunked(500).forEach { deleteMessagesByIds(it) }
    }

    @Transaction
    suspend fun deleteMessagesAfterAndCollectPaths(conversationId: Long, messageId: Long): List<String> {
        val paths = attachmentPathsAfter(conversationId, messageId)
        deleteMessagesAfter(conversationId, messageId)
        return paths
    }

    @Transaction
    suspend fun deleteMessageAndCollectPaths(messageId: Long): List<String> {
        val paths = attachmentPathsForMessage(messageId)
        deleteMessage(messageId)
        return paths
    }

    @Transaction
    suspend fun insertForkedConversation(
        conversation: ConversationEntity,
        messagesWithAttachments: List<MessageWithAttachments>,
        compactedSummary: String?,
        oldCompactedBeforeMessageId: Long?,
    ): Long {
        val newConvId = insertConversation(conversation)
        var remappedCutoffId: Long? = null
        for (item in messagesWithAttachments) {
            val newMsgId = insert(item.message.copy(id = 0, conversationId = newConvId))
            if (oldCompactedBeforeMessageId != null && item.message.id == oldCompactedBeforeMessageId) {
                remappedCutoffId = newMsgId
            }
            if (item.attachments.isNotEmpty()) {
                insertAttachments(item.attachments.map { it.copy(id = 0, messageId = newMsgId) })
            }
        }
        if (compactedSummary != null && remappedCutoffId != null) {
            updateCompaction(newConvId, compactedSummary, remappedCutoffId)
        }
        return newConvId
    }

    @Transaction
    suspend fun insertConversation(conversation: ConversationEntity): Long {
        val id = insert(conversation)
        conversation.projectId?.let { touchProject(it, conversation.updatedAt) }
        return id
    }

    @Transaction
    suspend fun insertMessageWithAttachments(
        message: MessageEntity,
        attachments: List<AttachmentEntity>,
        updatedAt: Long,
        preview: String?,
    ): Long? {
        val conv = conversation(message.conversationId) ?: return null
        val id = insert(message)
        if (attachments.isNotEmpty()) {
            insertAttachments(attachments.map { it.copy(messageId = id) })
        }
        if (preview != null) {
            updatePreview(message.conversationId, updatedAt, preview)
        } else {
            updateTimestamp(message.conversationId, updatedAt)
        }
        conv.projectId?.let { touchProject(it, updatedAt) }
        return id
    }

    @Transaction
    suspend fun deleteConversationAndCollectPaths(id: Long): List<String> {
        val paths = attachmentPaths(id)
        deleteConversation(id)
        return paths
    }
}
