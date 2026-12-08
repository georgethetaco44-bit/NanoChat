package dev.nanochat.ui.projects

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.nanochat.AppContainer
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.chat.NotebookSyncManager
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.ConversationEntity
import dev.nanochat.data.ProjectEntity
import dev.nanochat.data.ProjectSourceEntity
import dev.nanochat.widget.NanoWidget
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProjectDetailViewModel(
    private val c: AppContainer,
    private val projectId: Long,
) : ViewModel() {

    val project: StateFlow<ProjectEntity?> = c.projects.observeProject(projectId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val sources: StateFlow<List<ProjectSourceEntity>> = c.projects.observeSources(projectId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val conversations: StateFlow<List<ConversationEntity>> = c.projects.observeProjectConversations(projectId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val syncingIds: StateFlow<Set<Long>> = c.notebookSync.syncingConversationIds

    private val importCount = MutableStateFlow(0)
    val importing: StateFlow<Boolean> = importCount
        .map { it > 0 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    fun addNote(title: String, text: String) {
        viewModelScope.launch {
            val id = c.projects.addNoteSource(projectId, title, text)
            if (id != null) {
                _notices.tryEmit("Added note to notebook.")
            } else {
                _notices.tryEmit("Couldn't add note.")
            }
        }
    }

    fun importFiles(uris: List<Uri>, cleanupFiles: List<File> = emptyList()) {
        if (uris.isEmpty()) {
            if (cleanupFiles.isNotEmpty()) {
                viewModelScope.launch(Dispatchers.IO) {
                    cleanupFiles.forEach { runCatching { it.delete() } }
                }
            }
            return
        }
        viewModelScope.launch {
            importCount.update { it + 1 }
            var totalAdded = 0
            var lastError: String? = null
            try {
                for (uri in uris) {
                    var imported: List<AttachmentEntity> = emptyList()
                    var persisted = false
                    try {
                        imported = c.attachments.import(uri, SOURCE_DOC_CHAR_BUDGET)
                        if (imported.isNotEmpty()) {
                            val ids = c.projects.addImportedSources(projectId, imported)
                            if (ids.isNotEmpty()) {
                                persisted = true
                                totalAdded += ids.size
                            } else {
                                lastError = "Couldn't add source to notebook."
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e.message ?: "Couldn't import that file."
                    } finally {
                        if (!persisted && imported.isNotEmpty()) {
                            withContext(NonCancellable) {
                                runCatching { c.attachments.delete(imported) }
                            }
                        }
                    }
                }
                when {
                    totalAdded > 0 && lastError != null ->
                        _notices.tryEmit("Added $totalAdded source(s); some files couldn't be imported.")
                    totalAdded > 0 ->
                        _notices.tryEmit("Added $totalAdded source(s) to notebook.")
                    lastError != null ->
                        _notices.tryEmit(lastError)
                }
            } finally {
                importCount.update { (it - 1).coerceAtLeast(0) }
                if (cleanupFiles.isNotEmpty()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        cleanupFiles.forEach { runCatching { it.delete() } }
                    }
                }
            }
        }
    }

    fun updateSource(sourceId: Long, title: String, text: String) {
        viewModelScope.launch {
            c.projects.updateSourceContent(sourceId, title, text)
        }
    }

    fun setSourceEnabled(sourceId: Long, enabled: Boolean) {
        viewModelScope.launch {
            c.projects.setSourceEnabled(sourceId, enabled)
        }
    }

    fun deleteSource(sourceId: Long) {
        viewModelScope.launch {
            c.projects.deleteSource(sourceId)
        }
    }

    fun refreshChatSummary(conversationId: Long) {
        viewModelScope.launch {
            val outcome = try {
                c.notebookSync.syncNow(projectId, conversationId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NotebookSyncManager.SyncOutcome.FAILED
            }
            val message = when (outcome) {
                NotebookSyncManager.SyncOutcome.UPDATED_AI -> "Updated chat summary."
                NotebookSyncManager.SyncOutcome.UPDATED_FALLBACK -> "Saved quick digest (Nano busy/unavailable)."
                NotebookSyncManager.SyncOutcome.SKIPPED -> "Chat needs a reply before summarizing."
                NotebookSyncManager.SyncOutcome.FAILED -> "Couldn't update summary."
            }
            _notices.tryEmit(message)
        }
    }

    fun updateProject(name: String, description: String, instructions: String) {
        viewModelScope.launch {
            c.projects.updateProject(projectId, name, description, instructions)
        }
    }

    fun deleteProject(onDeleted: () -> Unit) {
        viewModelScope.launch {
            conversations.value.forEach { c.notebookSync.cancelForConversation(it.id) }
            c.projects.deleteProject(projectId)
            runCatching { NanoWidget.refresh(c.appContext) }
            withContext(Dispatchers.Main.immediate) {
                onDeleted()
            }
        }
    }

    fun setPinned(convId: Long, pinned: Boolean) {
        viewModelScope.launch {
            c.repo.setPinned(convId, pinned)
        }
    }

    fun renameChat(convId: Long, title: String) {
        viewModelScope.launch {
            c.repo.rename(convId, title)
        }
    }

    fun deleteChat(convId: Long) {
        viewModelScope.launch {
            c.notebookSync.cancelForConversation(convId)
            c.repo.delete(convId)
            runCatching { NanoWidget.refresh(c.appContext) }
        }
    }

    companion object {
        val SOURCE_DOC_CHAR_BUDGET = PromptFormat.documentCharBudget(NanoMode.FULL.historyCap)
    }
}
