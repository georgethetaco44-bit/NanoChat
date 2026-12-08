package dev.nanochat.data

import dev.nanochat.ai.NanoMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatRepositoryTest {

    private class FakeChatDao : ChatDao {
        val conversations = linkedMapOf<Long, ConversationEntity>()
        val messages = linkedMapOf<Long, MessageEntity>()
        val attachments = mutableListOf<AttachmentEntity>()
        private var nextConvId = 1L
        private var nextMsgId = 1L
        private var nextAttId = 1L

        val conversationsFlow: Flow<List<ConversationEntity>> = emptyFlow()
        var lastFtsQuery: String? = null
        var lastLikeQuery: String? = null
        var searchConversationsCalls = 0
        var searchConversationsLikeOnlyCalls = 0
        val touchedProjects = mutableListOf<Pair<Long, Long>>()
        val renamedSummaries = mutableListOf<Triple<Long, String, Long>>()

        override fun observeConversations(): Flow<List<ConversationEntity>> = conversationsFlow
        override fun observeChatConversations(): Flow<List<ConversationEntity>> =
            flowOf(conversations.values.filter { !it.agentMode })
        override fun observeCodeConversations(): Flow<List<ConversationEntity>> =
            flowOf(conversations.values.filter { it.agentMode })
        override fun observeWorkspaceConversations(workspaceId: Long): Flow<List<ConversationEntity>> =
            flowOf(conversations.values.filter { it.agentMode && it.workspaceId == workspaceId })

        override fun searchConversations(ftsQuery: String, likeQuery: String): Flow<List<ConversationEntity>> {
            searchConversationsCalls++
            lastFtsQuery = ftsQuery
            lastLikeQuery = likeQuery
            return flowOf(conversations.values.toList())
        }

        override fun searchConversationsLikeOnly(likeQuery: String): Flow<List<ConversationEntity>> {
            searchConversationsLikeOnlyCalls++
            lastLikeQuery = likeQuery
            return flowOf(conversations.values.toList())
        }

        override fun searchChatConversations(ftsQuery: String, likeQuery: String): Flow<List<ConversationEntity>> {
            searchConversationsCalls++
            lastFtsQuery = ftsQuery
            lastLikeQuery = likeQuery
            return flowOf(conversations.values.filter { !it.agentMode })
        }

        override fun searchChatConversationsLikeOnly(likeQuery: String): Flow<List<ConversationEntity>> {
            searchConversationsLikeOnlyCalls++
            lastLikeQuery = likeQuery
            return flowOf(conversations.values.filter { !it.agentMode })
        }

        override fun searchCodeConversations(ftsQuery: String, likeQuery: String): Flow<List<ConversationEntity>> {
            searchConversationsCalls++
            lastFtsQuery = ftsQuery
            lastLikeQuery = likeQuery
            return flowOf(conversations.values.filter { it.agentMode })
        }

        override fun searchCodeConversationsLikeOnly(likeQuery: String): Flow<List<ConversationEntity>> {
            searchConversationsLikeOnlyCalls++
            lastLikeQuery = likeQuery
            return flowOf(conversations.values.filter { it.agentMode })
        }

        override fun observeConversation(id: Long): Flow<ConversationEntity?> = emptyFlow()
        override suspend fun conversation(id: Long): ConversationEntity? = conversations[id]

        override suspend fun insert(conversation: ConversationEntity): Long {
            val id = if (conversation.id == 0L) nextConvId++ else conversation.id
            conversations[id] = conversation.copy(id = id)
            return id
        }

        override suspend fun update(conversation: ConversationEntity) {
            if (conversations.containsKey(conversation.id)) {
                conversations[conversation.id] = conversation
            }
        }

        override suspend fun deleteConversation(id: Long) {
            conversations.remove(id)
            val removedMsgIds = messages.values.filter { it.conversationId == id }.map { it.id }.toSet()
            removedMsgIds.forEach { messages.remove(it) }
            attachments.removeAll { it.messageId in removedMsgIds }
        }

        override fun observeMessages(conversationId: Long): Flow<List<MessageWithAttachments>> = emptyFlow()

        override suspend fun messages(conversationId: Long): List<MessageWithAttachments> =
            messages.values
                .filter { it.conversationId == conversationId }
                .sortedWith(compareBy<MessageEntity> { it.createdAt }.thenBy { it.id })
                .map { msg ->
                    MessageWithAttachments(
                        message = msg,
                        attachments = attachments.filter { it.messageId == msg.id },
                    )
                }

        override suspend fun insertAttachments(attachments: List<AttachmentEntity>) {
            attachments.forEach { att ->
                val id = if (att.id == 0L) nextAttId++ else att.id
                this.attachments.add(att.copy(id = id))
            }
        }

        override suspend fun attachmentPaths(conversationId: Long): List<String> {
            val msgIds = messages.values.filter { it.conversationId == conversationId }.map { it.id }.toSet()
            return attachments.filter { it.messageId in msgIds }.mapNotNull { it.path }
        }

        override suspend fun allAttachmentPaths(): List<String> =
            attachments.mapNotNull { it.path }

        override suspend fun attachmentPathsForMessage(messageId: Long): List<String> =
            attachments.filter { it.messageId == messageId }.mapNotNull { it.path }

        override suspend fun orderedMessageIds(conversationId: Long): List<Long> =
            messages.values
                .filter { it.conversationId == conversationId }
                .sortedWith(compareBy<MessageEntity> { it.createdAt }.thenBy { it.id })
                .map { it.id }

        override suspend fun deleteMessagesByIds(ids: List<Long>) {
            val idSet = ids.toSet()
            idSet.forEach { messages.remove(it) }
            attachments.removeAll { it.messageId in idSet }
        }

        override suspend fun attachmentPathsForMessages(messageIds: List<Long>): List<String> {
            val idSet = messageIds.toSet()
            return attachments.filter { it.messageId in idSet }.mapNotNull { it.path }
        }

        override suspend fun insert(message: MessageEntity): Long {
            val id = if (message.id == 0L) nextMsgId++ else message.id
            messages[id] = message.copy(id = id)
            return id
        }

        override suspend fun updateMessageText(id: Long, text: String) {
            messages[id]?.let { messages[id] = it.copy(text = text) }
        }

        override suspend fun deleteMessage(id: Long) {
            messages.remove(id)
            attachments.removeAll { it.messageId == id }
        }

        override fun observeLatestReply(): Flow<MessageEntity?> = emptyFlow()

        override suspend fun updateTitle(id: Long, title: String) {
            conversations[id]?.let { conversations[id] = it.copy(title = title) }
        }

        override suspend fun updateTitleCustomized(id: Long, title: String) {
            conversations[id]?.let { conversations[id] = it.copy(title = title, titleCustomized = true) }
        }

        override suspend fun updateTitleAutoGenerated(id: Long, title: String) {
            conversations[id]?.let { conversations[id] = it.copy(title = title, titleAutoGenerated = true) }
        }

        override suspend fun updateCompaction(id: Long, summary: String?, beforeMessageId: Long?) {
            conversations[id]?.let {
                conversations[id] = it.copy(compactedSummary = summary, compactedBeforeMessageId = beforeMessageId)
            }
        }

        override suspend fun updateOptions(id: Long, mode: String, thinking: Boolean, webSearch: Boolean, agentMode: Boolean) {
            conversations[id]?.let {
                conversations[id] = it.copy(mode = mode, thinking = thinking, webSearch = webSearch, agentMode = agentMode)
            }
        }

        override suspend fun updateCodeOptions(
            id: Long,
            mode: String,
            thinking: Boolean,
            webSearch: Boolean,
            codeInteractionMode: String,
            reviewEditsOverride: Boolean?,
        ) {
            conversations[id]?.let {
                conversations[id] = it.copy(
                    mode = mode,
                    thinking = thinking,
                    webSearch = webSearch,
                    codeInteractionMode = codeInteractionMode,
                    reviewEditsOverride = reviewEditsOverride,
                )
            }
        }

        override suspend fun updateWorkspaceId(id: Long, workspaceId: Long?) {
            conversations[id]?.let {
                conversations[id] = it.copy(workspaceId = workspaceId)
            }
        }

        override suspend fun updatePreview(id: Long, updatedAt: Long, preview: String) {
            conversations[id]?.let {
                conversations[id] = it.copy(updatedAt = updatedAt, preview = preview)
            }
        }

        override suspend fun updateTimestamp(id: Long, updatedAt: Long) {
            conversations[id]?.let {
                conversations[id] = it.copy(updatedAt = updatedAt)
            }
        }

        override suspend fun updatePinned(id: Long, pinned: Boolean) {
            conversations[id]?.let {
                conversations[id] = it.copy(pinned = pinned)
            }
        }

        override suspend fun updatePreset(id: Long, presetId: String?) {
            conversations[id]?.let {
                conversations[id] = it.copy(presetId = presetId)
            }
        }

        override suspend fun touchProject(projectId: Long, updatedAt: Long) {
            touchedProjects.add(projectId to updatedAt)
        }

        override suspend fun updateSummaryTitleForConversation(conversationId: Long, title: String, updatedAt: Long) {
            renamedSummaries.add(Triple(conversationId, title, updatedAt))
        }

        override suspend fun allConversations(): List<ConversationEntity> =
            conversations.values.sortedBy { it.id }

        override suspend fun allMessages(): List<MessageEntity> =
            messages.values.sortedBy { it.id }

        override suspend fun allAttachments(): List<AttachmentEntity> =
            attachments.sortedBy { it.id }

        override suspend fun clearAllConversations() {
            conversations.clear()
            messages.clear()
            attachments.clear()
        }

        override suspend fun insertConversations(items: List<ConversationEntity>) {
            items.forEach { item ->
                val id = if (item.id == 0L) nextConvId++ else item.id
                if (id >= nextConvId) nextConvId = id + 1
                conversations[id] = item.copy(id = id)
            }
        }

        override suspend fun insertMessages(items: List<MessageEntity>) {
            items.forEach { item ->
                val id = if (item.id == 0L) nextMsgId++ else item.id
                if (id >= nextMsgId) nextMsgId = id + 1
                messages[id] = item.copy(id = id)
            }
        }

        override suspend fun insertAttachmentsReplace(items: List<AttachmentEntity>) {
            items.forEach { item ->
                val id = if (item.id == 0L) nextAttId++ else item.id
                if (id >= nextAttId) nextAttId = id + 1
                attachments.removeAll { it.id == id }
                attachments.add(item.copy(id = id))
            }
        }
    }

    @Test fun addMessageReturnsNullAndInsertsNoOrphansWhenConversationAbsent() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)

        val result = repo.addMessage(
            MessageEntity(conversationId = 999L, role = MessageEntity.ROLE_USER, text = "Hello"),
            listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "pic.jpg", path = "/tmp/pic.jpg")),
        )

        assertNull(result)
        assertTrue(dao.messages.isEmpty())
        assertTrue(dao.attachments.isEmpty())
    }

    @Test fun emptyErrorReplyPreservesExistingPreview() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("Initial question", NanoMode.FULL, thinking = true, webSearch = false)

        repo.addMessage(MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "First prompt"))
        assertEquals("First prompt", repo.conversationOnce(convId)?.preview)

        val errId = repo.addMessage(
            MessageEntity(
                conversationId = convId,
                role = MessageEntity.ROLE_MODEL,
                text = "",
                status = MessageEntity.STATUS_ERROR,
                error = "Busy",
            )
        )
        assertNotNull(errId)
        assertEquals("First prompt", repo.conversationOnce(convId)?.preview)
    }

    @Test fun attachmentOnlyMessageSetsPreviewToFilename() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("New chat", NanoMode.FAST, thinking = false)

        val msgId = repo.addMessage(
            MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = ""),
            listOf(AttachmentEntity(kind = AttachmentEntity.KIND_DOCUMENT, name = "report.pdf", text = "PDF contents")),
        )
        assertNotNull(msgId)
        assertEquals("report.pdf", repo.conversationOnce(convId)?.preview)
    }

    @Test fun renameIgnoresBlankAndDoesNotClobberOptionsOrPreview() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("Original Title", NanoMode.FULL, thinking = true, webSearch = true)
        repo.addMessage(MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "Preview text"))

        repo.rename(convId, "   ")
        val afterBlank = repo.conversationOnce(convId)!!
        assertEquals("Original Title", afterBlank.title)
        assertEquals("Preview text", afterBlank.preview)

        repo.rename(convId, "  Updated Title  ")
        val afterRename = repo.conversationOnce(convId)!!
        assertEquals("Updated Title", afterRename.title)
        assertEquals(NanoMode.FULL.name, afterRename.mode)
        assertTrue(afterRename.thinking)
        assertTrue(afterRename.webSearch)
        assertEquals("Preview text", afterRename.preview)
    }

    @Test fun setOptionsDoesNotClobberTitleOrPreview() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("Kept Title", NanoMode.FULL, thinking = false, webSearch = false)
        repo.addMessage(MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "Kept Preview"))

        repo.setOptions(convId, NanoMode.FAST, thinking = true, webSearch = true, agentMode = true)

        val updated = repo.conversationOnce(convId)!!
        assertEquals("Kept Title", updated.title)
        assertEquals("Kept Preview", updated.preview)
        assertEquals(NanoMode.FAST.name, updated.mode)
        assertTrue(updated.thinking)
        assertTrue(updated.webSearch)
        assertTrue(updated.agentMode)
    }

    @Test fun deleteRemovesConversationAndDeletesBackingTempFiles() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("To Delete", NanoMode.FULL, thinking = false)

        val tempFile = File.createTempFile("nanochat-test-att-", ".jpg")
        assertTrue(tempFile.exists())

        try {
            repo.addMessage(
                MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "Look at this"),
                listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "photo.jpg", path = tempFile.absolutePath)),
            )

            repo.delete(convId)

            assertNull(repo.conversationOnce(convId))
            assertTrue(repo.messagesOnce(convId).isEmpty())
            assertFalse(tempFile.exists())
        } finally {
            tempFile.delete()
        }
    }

    @Test fun deleteResolvesRelativeAttachmentPathsAgainstAttachmentsDir() = runTest {
        val attachmentsDir = java.nio.file.Files.createTempDirectory("nanochat-repo-att-").toFile()
        try {
            val dao = FakeChatDao()
            val repo = ChatRepository(dao, attachmentsDir)
            val convId = repo.create("Relative Path Delete", NanoMode.FULL, thinking = false)

            val relFile = File(attachmentsDir, "rel-photo.jpg").apply { writeText("jpeg-bytes") }
            assertTrue(relFile.exists())

            repo.addMessage(
                MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "Relative image"),
                listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "photo.jpg", path = "rel-photo.jpg")),
            )
            assertEquals(listOf("rel-photo.jpg"), repo.allAttachmentPaths())

            repo.delete(convId)

            assertNull(repo.conversationOnce(convId))
            assertFalse(relFile.exists())
        } finally {
            attachmentsDir.deleteRecursively()
        }
    }

    @Test fun setPinnedTogglesWithoutClobberingOtherFields() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("Pin Test", NanoMode.FULL, thinking = true, webSearch = true, presetId = "coder")
        repo.addMessage(MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "Pinned message"))

        assertFalse(repo.conversationOnce(convId)!!.pinned)

        repo.setPinned(convId, true)
        val pinned = repo.conversationOnce(convId)!!
        assertTrue(pinned.pinned)
        assertEquals("Pin Test", pinned.title)
        assertEquals(NanoMode.FULL.name, pinned.mode)
        assertTrue(pinned.thinking)
        assertTrue(pinned.webSearch)
        assertEquals("coder", pinned.presetId)
        assertEquals("Pinned message", pinned.preview)

        repo.setPinned(convId, false)
        assertFalse(repo.conversationOnce(convId)!!.pinned)
    }

    @Test fun setPresetUpdatesAndClearsWithoutClobberingOtherFields() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("Preset Test", NanoMode.FAST, thinking = false, webSearch = true)
        repo.setPinned(convId, true)

        assertNull(repo.conversationOnce(convId)!!.presetId)

        repo.setPreset(convId, "tutor")
        val withPreset = repo.conversationOnce(convId)!!
        assertEquals("tutor", withPreset.presetId)
        assertEquals("Preset Test", withPreset.title)
        assertTrue(withPreset.pinned)
        assertTrue(withPreset.webSearch)

        repo.setPreset(convId, null)
        assertNull(repo.conversationOnce(convId)!!.presetId)
        assertTrue(repo.conversationOnce(convId)!!.pinned)
    }

    @Test fun createStoresOptionalPresetId() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)

        val defaultId = repo.create("No preset", NanoMode.FULL, thinking = false)
        assertNull(repo.conversationOnce(defaultId)!!.presetId)

        val presetConvId = repo.create("With preset", NanoMode.FULL, thinking = true, webSearch = false, presetId = "concise")
        assertEquals("concise", repo.conversationOnce(presetConvId)!!.presetId)
    }

    @Test fun searchBlankReturnsConversationsFlowWithoutCallingSearchDao() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)

        val flow = repo.search("   ")
        assertSame(repo.conversations, flow)
        assertEquals(0, dao.searchConversationsCalls)
        assertEquals(0, dao.searchConversationsLikeOnlyCalls)
    }

    @Test fun searchNormalQueryCallsFtsAndEscapedLike() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        repo.create("Kotlin 100%", NanoMode.FULL, thinking = false)

        val results = repo.search("  Kotlin 100%  ").first()
        assertEquals(1, results.size)
        assertEquals(1, dao.searchConversationsCalls)
        assertEquals(0, dao.searchConversationsLikeOnlyCalls)
        assertEquals("kotlin* 100*", dao.lastFtsQuery)
        assertEquals("%Kotlin 100\\%%", dao.lastLikeQuery)
    }

    @Test fun searchPunctuationOnlyFallsBackToLikeOnly() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        repo.create("C++ Notes", NanoMode.FULL, thinking = false)

        val results = repo.search("++").first()
        assertEquals(1, results.size)
        assertEquals(0, dao.searchConversationsCalls)
        assertEquals(1, dao.searchConversationsLikeOnlyCalls)
        assertNull(dao.lastFtsQuery)
        assertEquals("%++%", dao.lastLikeQuery)
    }

    @Test fun createStoresOptionalProjectIdAndTouchesProject() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)

        val standaloneId = repo.create("Standalone", NanoMode.FULL, thinking = false)
        assertNull(repo.conversationOnce(standaloneId)!!.projectId)
        assertTrue(dao.touchedProjects.isEmpty())

        val projectConvId = repo.create("Notebook chat", NanoMode.FULL, thinking = true, projectId = 42L)
        assertEquals(42L, repo.conversationOnce(projectConvId)!!.projectId)
        assertEquals(1, dao.touchedProjects.size)
        assertEquals(42L, dao.touchedProjects.single().first)
    }

    @Test fun addMessageTouchesOwningProject() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("Project chat", NanoMode.FULL, thinking = false, projectId = 7L)
        dao.touchedProjects.clear()

        val msgId = repo.addMessage(MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "Hello"))
        assertNotNull(msgId)
        assertEquals(1, dao.touchedProjects.size)
        assertEquals(7L, dao.touchedProjects.single().first)
    }

    @Test fun renameSyncsLinkedChatSummaryTitle() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("Draft Chat", NanoMode.FULL, thinking = false, projectId = 5L)

        repo.rename(convId, "   ")
        assertTrue(dao.renamedSummaries.isEmpty())

        repo.rename(convId, "  Final Summary Title  ")
        assertEquals("Final Summary Title", repo.conversationOnce(convId)!!.title)
        assertEquals(1, dao.renamedSummaries.size)
        assertEquals(convId, dao.renamedSummaries.single().first)
        assertEquals("Final Summary Title", dao.renamedSummaries.single().second)
    }

    @Test fun setCompactionTrimsAndNormalizesBlankSummaryToNull() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("Compaction test", NanoMode.FULL, thinking = false)
        val m1 = repo.addMessage(MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "One"))!!

        repo.setCompaction(convId, "  Summary text  ", m1)
        val compacted = repo.conversationOnce(convId)!!
        assertEquals("Summary text", compacted.compactedSummary)
        assertEquals(m1, compacted.compactedBeforeMessageId)

        repo.setCompaction(convId, "   ", m1)
        val cleared = repo.conversationOnce(convId)!!
        assertNull(cleared.compactedSummary)
        assertNull(cleared.compactedBeforeMessageId)
    }

    @Test fun applyAutoTitleRespectsManualRenameAndIgnoresBlank() = runTest {
        val dao = FakeChatDao()
        val repo = ChatRepository(dao)
        val convId = repo.create("Initial prompt", NanoMode.FULL, thinking = false, projectId = 9L)

        repo.applyAutoTitle(convId, "   ")
        assertEquals("Initial prompt", repo.conversationOnce(convId)!!.title)
        assertFalse(repo.conversationOnce(convId)!!.titleAutoGenerated)
        assertTrue(dao.renamedSummaries.isEmpty())

        repo.applyAutoTitle(convId, "  Auto Generated Title  ")
        val autoTitled = repo.conversationOnce(convId)!!
        assertEquals("Auto Generated Title", autoTitled.title)
        assertTrue(autoTitled.titleAutoGenerated)
        assertFalse(autoTitled.titleCustomized)
        assertEquals(1, dao.renamedSummaries.size)
        assertEquals("Auto Generated Title", dao.renamedSummaries.single().second)

        repo.rename(convId, "User Custom Title")
        val renamed = repo.conversationOnce(convId)!!
        assertEquals("User Custom Title", renamed.title)
        assertTrue(renamed.titleCustomized)

        // Subsequent auto-title must not overwrite a manually customized title.
        repo.applyAutoTitle(convId, "Later Auto Title")
        assertEquals("User Custom Title", repo.conversationOnce(convId)!!.title)
        assertEquals(2, dao.renamedSummaries.size)
    }

    @Test fun editMessageAndTrimAfterValidatesInputsDeletesTrailingFilesAndHandlesCompaction() = runTest {
        val attachmentsDir = java.nio.file.Files.createTempDirectory("nanochat-edit-trim-").toFile()
        try {
            val dao = FakeChatDao()
            val repo = ChatRepository(dao, attachmentsDir)
            val convId = repo.create("Edit test", NanoMode.FULL, thinking = false, projectId = 3L)
            val otherConvId = repo.create("Other chat", NanoMode.FULL, thinking = false)

            val keptFile = File(attachmentsDir, "kept.jpg").apply { writeText("keep") }
            val trimmedFile = File(attachmentsDir, "trimmed.jpg").apply { writeText("drop") }

            val m1 = repo.addMessage(
                MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "Msg 1", createdAt = 100L),
                listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "kept.jpg", path = "kept.jpg")),
            )!!
            val m2 = repo.addMessage(
                MessageEntity(conversationId = convId, role = MessageEntity.ROLE_MODEL, text = "Reply 1", createdAt = 200L),
            )!!
            val m3 = repo.addMessage(
                MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "Msg 2", createdAt = 300L),
            )!!
            val m4 = repo.addMessage(
                MessageEntity(conversationId = convId, role = MessageEntity.ROLE_MODEL, text = "Reply 2", createdAt = 400L),
                listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "trimmed.jpg", path = "trimmed.jpg")),
            )!!
            val otherMsg = repo.addMessage(
                MessageEntity(conversationId = otherConvId, role = MessageEntity.ROLE_USER, text = "Other"),
            )!!

            assertFalse(repo.editMessageAndTrimAfter(convId, m1, "   "))
            assertFalse(repo.editMessageAndTrimAfter(999L, m1, "Valid"))
            assertFalse(repo.editMessageAndTrimAfter(convId, otherMsg, "Cross conv"))

            // Compaction cutoff at m2: editing m3 (after cutoff) preserves compaction.
            repo.setCompaction(convId, "Earlier summary", m2)
            assertTrue(repo.editMessageAndTrimAfter(convId, m3, "  Edited Msg 2  "))
            assertEquals("Edited Msg 2", repo.messagesOnce(convId).last().message.text)
            assertEquals(listOf(m1, m2, m3), repo.messagesOnce(convId).map { it.message.id })
            assertEquals("Edited Msg 2", repo.conversationOnce(convId)!!.preview)
            assertFalse(trimmedFile.exists())
            assertTrue(keptFile.exists())
            assertEquals("Earlier summary", repo.conversationOnce(convId)!!.compactedSummary)
            assertEquals(m2, repo.conversationOnce(convId)!!.compactedBeforeMessageId)

            // Editing m1 (before cutoff m2) clears compaction and trims m2, m3.
            assertTrue(repo.editMessageAndTrimAfter(convId, m1, "Edited Msg 1"))
            val remaining = repo.messagesOnce(convId)
            assertEquals(listOf(m1), remaining.map { it.message.id })
            assertEquals("Edited Msg 1", remaining.single().message.text)
            assertEquals("Edited Msg 1", repo.conversationOnce(convId)!!.preview)
            assertTrue(keptFile.exists())
            assertNull(repo.conversationOnce(convId)!!.compactedSummary)
            assertNull(repo.conversationOnce(convId)!!.compactedBeforeMessageId)
            assertNotNull(repo.messagesOnce(otherConvId).singleOrNull())
            assertEquals(m4, m4) // keep explicit check structure clear
        } finally {
            attachmentsDir.deleteRecursively()
        }
    }

    @Test fun deleteMessageWithFilesDeletesFilesRefreshesPreviewAndClearsAffectedCompaction() = runTest {
        val attachmentsDir = java.nio.file.Files.createTempDirectory("nanochat-del-msg-").toFile()
        try {
            val dao = FakeChatDao()
            val repo = ChatRepository(dao, attachmentsDir)
            val convId = repo.create("Delete Msg", NanoMode.FULL, thinking = false)
            val otherConvId = repo.create("Other", NanoMode.FULL, thinking = false)

            val file1 = File(attachmentsDir, "one.jpg").apply { writeText("1") }
            val file2 = File(attachmentsDir, "two.jpg").apply { writeText("2") }

            val m1 = repo.addMessage(
                MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "First", createdAt = 100L),
                listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "one.jpg", path = "one.jpg")),
            )!!
            val m2 = repo.addMessage(
                MessageEntity(conversationId = convId, role = MessageEntity.ROLE_MODEL, text = "Second", createdAt = 200L),
            )!!
            val m3 = repo.addMessage(
                MessageEntity(conversationId = convId, role = MessageEntity.ROLE_USER, text = "Third", createdAt = 300L),
                listOf(AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "two.jpg", path = "two.jpg")),
            )!!
            val otherMsg = repo.addMessage(
                MessageEntity(conversationId = otherConvId, role = MessageEntity.ROLE_USER, text = "Untouched"),
            )!!

            // Wrong conversationId must not delete another conversation's message.
            repo.deleteMessageWithFiles(convId, otherMsg)
            assertEquals(1, repo.messagesOnce(otherConvId).size)

            // Deleting m3 (after cutoff m2) removes file2, updates preview to m2, preserves compaction.
            repo.setCompaction(convId, "Summary before m2", m2)
            repo.deleteMessageWithFiles(convId, m3)
            assertFalse(file2.exists())
            assertTrue(file1.exists())
            assertEquals("Second", repo.conversationOnce(convId)!!.preview)
            assertEquals("Summary before m2", repo.conversationOnce(convId)!!.compactedSummary)

            // Deleting m2 (the cutoff itself) clears compaction and reverts preview to m1.
            repo.deleteMessageWithFiles(convId, m2)
            assertEquals("First", repo.conversationOnce(convId)!!.preview)
            assertNull(repo.conversationOnce(convId)!!.compactedSummary)
            assertNull(repo.conversationOnce(convId)!!.compactedBeforeMessageId)

            // Deleting m1 deletes file1 and empties preview.
            repo.deleteMessageWithFiles(convId, m1)
            assertFalse(file1.exists())
            assertTrue(repo.messagesOnce(convId).isEmpty())
            assertEquals("", repo.conversationOnce(convId)!!.preview)
        } finally {
            attachmentsDir.deleteRecursively()
        }
    }

    @Test fun forkConversationDuplicatesImagesRemapsCompactionAndAppliesOverrideText() = runTest {
        val attachmentsDir = java.nio.file.Files.createTempDirectory("nanochat-fork-").toFile()
        try {
            val dao = FakeChatDao()
            val repo = ChatRepository(dao, attachmentsDir)
            val srcId = repo.create(
                firstMessage = "Source Chat",
                mode = NanoMode.FAST,
                thinking = true,
                webSearch = true,
                presetId = "reviewer",
                projectId = 12L,
            )
            repo.setPinned(srcId, true)
            repo.rename(srcId, "Architecture Review")

            val srcImg = File(attachmentsDir, "orig.jpg").apply { writeText("image-data") }
            val m1 = repo.addMessage(
                MessageEntity(conversationId = srcId, role = MessageEntity.ROLE_USER, text = "Prompt 1", createdAt = 100L),
                listOf(
                    AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = "orig.jpg", path = "orig.jpg"),
                    AttachmentEntity(kind = AttachmentEntity.KIND_DOCUMENT, name = "doc.txt", text = "Doc body"),
                ),
            )!!
            val m2 = repo.addMessage(
                MessageEntity(conversationId = srcId, role = MessageEntity.ROLE_MODEL, text = "Reply 1", createdAt = 200L),
            )!!
            val m3 = repo.addMessage(
                MessageEntity(conversationId = srcId, role = MessageEntity.ROLE_USER, text = "Prompt 2", createdAt = 300L),
            )!!
            val m4 = repo.addMessage(
                MessageEntity(conversationId = srcId, role = MessageEntity.ROLE_MODEL, text = "Reply 2", createdAt = 400L),
            )!!

            assertNull(repo.forkConversation(999L, m1))
            assertNull(repo.forkConversation(srcId, 999L))

            // Fork up through m3 with compaction cutoff at m2 (inside slice) and override text.
            repo.setCompaction(srcId, "Compacted m1", m2)
            val forkId = repo.forkConversation(srcId, m3, overrideLastUserText = "  Revised Prompt 2  ")!!

            val forked = repo.conversationOnce(forkId)!!
            assertEquals("Architecture Review (fork)", forked.title)
            assertFalse(forked.pinned)
            assertEquals(NanoMode.FAST.name, forked.mode)
            assertTrue(forked.thinking)
            assertTrue(forked.webSearch)
            assertEquals("reviewer", forked.presetId)
            assertEquals(12L, forked.projectId)
            assertTrue(forked.titleCustomized)
            assertEquals("Revised Prompt 2", forked.preview)

            val forkedMessages = repo.messagesOnce(forkId)
            assertEquals(3, forkedMessages.size)
            assertEquals(listOf("Prompt 1", "Reply 1", "Revised Prompt 2"), forkedMessages.map { it.message.text })
            assertEquals("Compacted m1", forked.compactedSummary)
            assertEquals(forkedMessages[1].message.id, forked.compactedBeforeMessageId)
            assertTrue(forkedMessages[1].message.id != m2)

            val forkedAtts = forkedMessages[0].attachments
            assertEquals(2, forkedAtts.size)
            val forkedImgPath = forkedAtts[0].path!!
            assertTrue(forkedImgPath != "orig.jpg")
            assertTrue(forkedImgPath.endsWith(".jpg"))
            val forkedImgFile = File(attachmentsDir, forkedImgPath)
            assertTrue(forkedImgFile.exists())
            assertEquals("image-data", forkedImgFile.readText())
            assertEquals("Doc body", forkedAtts[1].text)

            // Fork before compaction cutoff (m1 only, cutoff was m2) clears compaction.
            val earlyForkId = repo.forkConversation(srcId, m1)!!
            val earlyFork = repo.conversationOnce(earlyForkId)!!
            assertNull(earlyFork.compactedSummary)
            assertNull(earlyFork.compactedBeforeMessageId)
            assertEquals(1, repo.messagesOnce(earlyForkId).size)
            assertEquals(m4, repo.messagesOnce(srcId).last().message.id)

            // Deleting source conversation leaves forked image files intact.
            repo.delete(srcId)
            assertFalse(srcImg.exists())
            assertTrue(forkedImgFile.exists())
        } finally {
            attachmentsDir.deleteRecursively()
        }
    }
}
