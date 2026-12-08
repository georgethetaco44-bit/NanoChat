package dev.nanochat.ui.chat

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.nanochat.AppContainer
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ChatOptions
import dev.nanochat.ai.ContextUsage
import dev.nanochat.ai.IncrementalSentenceBuffer
import dev.nanochat.ai.MAX_IMAGES_PER_REQUEST
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.NotebookContext
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.embeddings.SemanticRetriever
import dev.nanochat.ai.estimateContextUsage
import dev.nanochat.ai.wiki.WikiArticlePage
import dev.nanochat.ai.wiki.WikiStatus
import dev.nanochat.chat.ChatGenerator
import dev.nanochat.chat.ContextCompactor
import dev.nanochat.chat.LiveReply
import dev.nanochat.chat.NotebookSyncManager
import dev.nanochat.chat.buildToolRegistry
import dev.nanochat.chat.formatConversationMarkdown
import dev.nanochat.chat.resolveSystemPrompt
import dev.nanochat.chat.suggestedFileName
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.ConversationEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.data.ProjectEntity
import dev.nanochat.data.ProjectOverview
import dev.nanochat.data.ProjectSourceEntity
import dev.nanochat.data.findMatchingMessageIds
import dev.nanochat.settings.BUILT_IN_PRESETS
import dev.nanochat.settings.PromptPreset
import dev.nanochat.settings.Settings
import dev.nanochat.ui.common.ModelStatusController
import dev.nanochat.ui.common.ModelUi
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val c: AppContainer,
    initialId: Long,
    initialProjectId: Long? = null,
    private val savedState: SavedStateHandle,
    initialSearchQuery: String? = null,
    initialIncognito: Boolean = false,
) : ViewModel() {
    private val resolvedIncognito = savedState.get<Boolean>(KEY_INCOGNITO) ?: initialIncognito
    private val _isIncognito = MutableStateFlow(resolvedIncognito)
    val isIncognito: StateFlow<Boolean> = _isIncognito.asStateFlow()

    private val initialConversationId = if (resolvedIncognito) {
        0L
    } else {
        savedState.get<Long>(KEY_CONVERSATION_ID)?.takeIf { it > 0L } ?: initialId
    }
    private val conversationId = MutableStateFlow(initialConversationId)
    private val initialDraftProjectId = if (resolvedIncognito) {
        null
    } else {
        savedState.get<Long>(KEY_DRAFT_PROJECT_ID)?.takeIf { it > 0L } ?: initialProjectId?.takeIf { it > 0L }
    }

    /** Options used before the first message creates the conversation (or during incognito mode). */
    private val draft = MutableStateFlow<ChatOptions?>(null)
    private val draftPresetId = MutableStateFlow<String?>(savedState.get<String>(KEY_DRAFT_PRESET_ID))
    private val draftProjectId = MutableStateFlow(initialDraftProjectId)

    private val _incognitoMessages = MutableStateFlow<List<MessageWithAttachments>>(emptyList())
    private val incognitoIdSeq = AtomicLong(0L)
    private val autoSpeakSeq = AtomicLong(-1_000_000L)

    private val conversationFlow = combine(isIncognito, conversationId) { incognito, cid ->
        if (incognito) 0L else cid
    }.flatMapLatest { if (it == 0L) flowOf(null) else c.repo.conversation(it) }

    val conversation: StateFlow<ConversationEntity?> = conversationFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val activeProjectId: StateFlow<Long?> = combine(isIncognito, conversation, draftProjectId) { incognito, conv, draftPid ->
        if (incognito) null else if (conv != null) conv.projectId else draftPid
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), initialDraftProjectId)

    val project: StateFlow<ProjectEntity?> = activeProjectId
        .flatMapLatest { pid -> if (pid == null) flowOf(null) else c.projects.observeProject(pid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val projectSources: StateFlow<List<ProjectSourceEntity>> = activeProjectId
        .flatMapLatest { pid -> if (pid == null) flowOf(emptyList()) else c.projects.observeSources(pid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val projectsList: StateFlow<List<ProjectOverview>> = c.projects.projects
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val syncingNotebook: StateFlow<Boolean> = combine(isIncognito, conversationId, c.notebookSync.syncingConversationIds) { incognito, cid, ids ->
        !incognito && cid > 0L && cid in ids
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val messages: StateFlow<List<MessageWithAttachments>> = combine(isIncognito, conversationId) { incognito, cid ->
        incognito to cid
    }.flatMapLatest { (incognito, cid) ->
        when {
            incognito -> _incognitoMessages
            cid == 0L -> flowOf(emptyList())
            else -> c.repo.messages(cid)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val settings: StateFlow<Settings> = c.settings.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Settings())

    val wikiStatus: StateFlow<WikiStatus> = c.wiki.status

    val presets: StateFlow<List<PromptPreset>> = c.presets.presets
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BUILT_IN_PRESETS)

    val activePreset: StateFlow<PromptPreset?> =
        combine(conversation, draftPresetId, presets) { conv, draftId, list ->
            val id = if (conv != null) conv.presetId else draftId
            id?.let { target -> list.firstOrNull { it.id == target } }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Effective mode, thinking, and web-search choice for this screen. */
    val options: StateFlow<ChatOptions> =
        combine(conversation, draft, settings) { conv, d, s ->
            resolveOptions(conv, d, s)
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            ChatOptions(NanoMode.FULL, false, false, false),
        )

    val savedMiniAppHtmls: StateFlow<Set<String>> = c.savedMiniApps.apps
        .map { list -> list.mapTo(HashSet()) { it.html } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Attachments picked but not sent yet. */
    private val _pending = MutableStateFlow<List<AttachmentEntity>>(emptyList())
    val pending: StateFlow<List<AttachmentEntity>> = _pending.asStateFlow()

    private val importCount = MutableStateFlow(0)
    val importing: StateFlow<Boolean> = importCount
        .map { it > 0 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** One-off messages for a snackbar. */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val notices: SharedFlow<String> = _notices.asSharedFlow()
    val voice get() = c.voice
    val voiceOutput get() = c.voiceOutput
    val speakingMessageId: StateFlow<Long?> = c.voiceOutput.speakingMessageId

    private val _live = MutableStateFlow<LiveReply?>(null)
    val live: StateFlow<LiveReply?> = _live.asStateFlow()

    private val _generating = MutableStateFlow(false)
    val generating: StateFlow<Boolean> = _generating.asStateFlow()

    val model = ModelStatusController(c.engine, c.settings, viewModelScope)

    val compacting: StateFlow<Boolean> = combine(isIncognito, conversationId, c.compactor.compactingConversationIds) { incognito, cid, ids ->
        !incognito && cid > 0L && cid in ids
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val canCompact: StateFlow<Boolean> = combine(
        isIncognito,
        conversation,
        messages,
        generating,
        compacting,
    ) { incognito, conv, msgs, gen, comp ->
        if (incognito || conv == null || conv.id <= 0L || gen || comp) {
            false
        } else {
            val active = ContextCompactor.filterMessagesAfterCompaction(msgs, conv.compactedBeforeMessageId)
            ContextCompactor.selectCompactionSplit(active) != null
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val initialQueryTrimmed = initialSearchQuery?.trim().orEmpty()
    private val _findOpen = MutableStateFlow(initialQueryTrimmed.isNotEmpty())
    val findOpen: StateFlow<Boolean> = _findOpen.asStateFlow()

    private val _findQuery = MutableStateFlow(initialQueryTrimmed)
    val findQuery: StateFlow<String> = _findQuery.asStateFlow()

    private val lexicalMatchingMessageIds = combine(findOpen, findQuery, messages) { open, q, msgs ->
        if (!open) emptyList() else findMatchingMessageIds(msgs, q)
    }

    private val _semanticSearchResult = MutableStateFlow<Pair<String, List<Long>>?>(null)

    val matchingMessageIds: StateFlow<List<Long>> = combine(
        findOpen,
        findQuery,
        lexicalMatchingMessageIds,
        _semanticSearchResult,
    ) { open, q, lexical, semantic ->
        if (!open) {
            emptyList()
        } else {
            val trimmed = q.trim()
            if (semantic != null && semantic.first == trimmed) semantic.second else lexical
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var preferNewestMatch = initialQueryTrimmed.isNotEmpty()
    private val _activeMatchIndex = MutableStateFlow(0)
    val activeMatchIndex: StateFlow<Int> = _activeMatchIndex.asStateFlow()

    val activeMatchMessageId: StateFlow<Long?> = combine(matchingMessageIds, activeMatchIndex) { matches, idx ->
        matches.getOrNull(idx)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _handsFreeActive = MutableStateFlow(false)

    private data class PromptEnv(
        val preset: PromptPreset?,
        val project: ProjectEntity?,
        val sources: List<ProjectSourceEntity>,
        val conversationId: Long,
        val conversation: ConversationEntity?,
        val wikiStatus: WikiStatus,
    )

    val contextUsage: StateFlow<ContextUsage> = combine(
        messages,
        options,
        model.state,
        settings,
        combine(
            activePreset,
            project,
            projectSources,
            combine(conversationId, conversation, ::Pair),
            wikiStatus,
        ) { preset, proj, sources, (cid, conv), status ->
            PromptEnv(preset, proj, sources, cid, conv, status)
        },
    ) { msgs, opts, modelUi, s, env ->
        val readyInfo = (modelUi as? ModelUi.Ready)?.info
        val conv = env.conversation
        val baseSystem = resolveSystemPrompt(env.preset?.systemPrompt, s.systemPrompt)
        val groundedBase = if (env.project != null) {
            NotebookContext.buildNotebookSystemPrompt(
                baseSystemPrompt = baseSystem,
                project = env.project,
                sources = env.sources,
                currentConversationId = env.conversationId,
                mode = opts.mode,
            )
        } else {
            baseSystem
        }
        val memoryBase = ContextCompactor.withCompactedMemory(groundedBase, conv?.compactedSummary)
        val activeTools = buildToolRegistry(s, opts.web, c.wiki, opts.mode)
        val effectiveSystem = when {
            readyInfo?.systemPromptAvailable == false -> null
            activeTools != null && readyInfo?.functionCallingAvailable != false ->
                PromptFormat.systemWithTools(memoryBase, activeTools.guidanceLines).ifBlank { null }
            else -> memoryBase
        }
        val activeMessages = ContextCompactor.filterMessagesAfterCompaction(msgs, conv?.compactedBeforeMessageId)
        var msgImageSlotsUsed = 0
        for (m in activeMessages.asReversed()) {
            if (m.message.status == MessageEntity.STATUS_ERROR ||
                (m.message.text.isBlank() && m.attachments.isEmpty())
            ) continue
            if (!m.message.isUser) continue
            val imgCount = m.attachments.count { it.isImage && !it.path.isNullOrBlank() }
            msgImageSlotsUsed = (msgImageSlotsUsed + imgCount).coerceAtMost(MAX_IMAGES_PER_REQUEST)
            if (msgImageSlotsUsed >= MAX_IMAGES_PER_REQUEST) break
        }
        val remainingSlots = (MAX_IMAGES_PER_REQUEST - msgImageSlotsUsed).coerceAtLeast(0)
        val extraImages = if (env.project != null) {
            NotebookContext.selectProjectImages(env.sources, env.conversationId, remainingSlots).size
        } else {
            0
        }
        estimateContextUsage(
            messages = msgs,
            mode = opts.mode,
            modelTokenLimit = readyInfo?.tokenLimit,
            systemPrompt = effectiveSystem,
            extraImageCount = extraImages,
            compactedBeforeMessageId = conv?.compactedBeforeMessageId,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        estimateContextUsage(emptyList(), NanoMode.FULL, null, null),
    )

    private var job: Job? = null
    private var checkedMode: NanoMode? = null

    init {
        savedState[KEY_INCOGNITO] = resolvedIncognito
        if (!resolvedIncognito) {
            if (initialConversationId > 0L) {
                savedState[KEY_CONVERSATION_ID] = initialConversationId
            }
            if (initialDraftProjectId != null) {
                savedState[KEY_DRAFT_PROJECT_ID] = initialDraftProjectId
            }
        }
        viewModelScope.launch {
            combine(conversationFlow, draft, c.settings.settings) { conv, d, s ->
                resolveOptions(conv, d, s)
            }.collect { (mode) ->
                if (mode != checkedMode) {
                    checkedMode = mode
                    model.check(mode)
                }
            }
        }
        viewModelScope.launch {
            matchingMessageIds.collect { matches ->
                if (matches.isEmpty()) {
                    _activeMatchIndex.value = 0
                } else if (preferNewestMatch) {
                    preferNewestMatch = false
                    _activeMatchIndex.value = matches.lastIndex
                } else {
                    _activeMatchIndex.update { it.coerceIn(0, matches.lastIndex) }
                }
            }
        }
        viewModelScope.launch {
            combine(findOpen, findQuery, messages) { open, q, msgs ->
                Triple(open, q.trim(), msgs)
            }.collectLatest { (open, q, msgs) ->
                if (!open || q.length < 3) {
                    _semanticSearchResult.value = null
                    return@collectLatest
                }
                delay(250L)
                val lexical = findMatchingMessageIds(msgs, q)
                val merged = withTimeoutOrNull(2_500L) {
                    runCatching {
                        SemanticRetriever.hybridRankMessageIds(
                            messages = msgs,
                            query = q,
                            lexicalIds = lexical,
                            embedder = c.embeddingClient,
                            index = c.embeddingIndex,
                        )
                    }.getOrNull()
                }
                if (merged != null && merged != lexical) {
                    _semanticSearchResult.value = q to merged
                } else {
                    _semanticSearchResult.value = null
                }
            }
        }
    }

    private fun resolveOptions(conv: ConversationEntity?, d: ChatOptions?, s: Settings): ChatOptions = when {
        conv != null -> ChatOptions(NanoMode.parse(conv.mode), conv.thinking, conv.webSearch, false)
        d != null -> d.copy(agent = false)
        else -> ChatOptions(s.defaultMode, s.defaultThinking, s.defaultWebSearch, false)
    }

    fun suppressBiometricLock() {
        c.biometricLock.suppressNextLock()
    }

    fun send(text: String) = sendInternal(text, overrideOptions = null)

    private fun sendInternal(text: String, overrideOptions: ChatOptions?) {
        if (_generating.value) return
        val prompt = text.trim()
        if (prompt.isEmpty() && _pending.value.isEmpty()) return
        val attachments = _pending.getAndUpdate { emptyList() }
        if (prompt.isEmpty() && attachments.isEmpty()) return

        if (_isIncognito.value) {
            val userMsgId = incognitoIdSeq.decrementAndGet()
            val userItem = MessageWithAttachments(
                message = MessageEntity(
                    id = userMsgId,
                    conversationId = 0L,
                    role = MessageEntity.ROLE_USER,
                    text = prompt,
                    createdAt = System.currentTimeMillis(),
                ),
                attachments = attachments.mapIndexed { idx, att ->
                    att.copy(id = -(idx + 1).toLong(), messageId = userMsgId)
                },
            )
            _incognitoMessages.update { it + userItem }
            streamIncognitoReply(overrideOptions)
            return
        }

        run { generator, onUpdate ->
            var persisted = false
            try {
                var id = conversationId.value
                if (id == 0L) {
                    val (mode, thinking, web, agent) = overrideOptions ?: options.value
                    id = c.repo.create(
                        prompt.ifEmpty { attachments.first().name },
                        mode,
                        thinking,
                        web,
                        presetId = draftPresetId.value,
                        projectId = activeProjectId.value,
                        agentMode = agent,
                    )
                    savedState[KEY_CONVERSATION_ID] = id
                    conversationId.value = id
                } else {
                    if (overrideOptions != null) {
                        c.repo.setOptions(id, overrideOptions.mode, overrideOptions.thinking, overrideOptions.web, false)
                    }
                }
                generator.send(
                    conversationId = id,
                    userText = prompt,
                    attachments = attachments,
                    onUserMessageSaved = { persisted = true },
                    onUpdate = onUpdate,
                )
            } finally {
                if (!persisted && attachments.isNotEmpty()) {
                    c.scope.launch { c.attachments.delete(attachments) }
                }
            }
        }
    }

    private fun streamIncognitoReply(overrideOptions: ChatOptions? = null) {
        val opts = overrideOptions ?: options.value
        val preset = activePreset.value
        run { generator, onUpdate ->
            generator.streamEphemeral(
                messages = _incognitoMessages.value,
                options = opts,
                preset = preset,
                onUpdate = onUpdate,
                onComplete = { replyMsg ->
                    val replyId = incognitoIdSeq.decrementAndGet()
                    _incognitoMessages.update { current ->
                        current + MessageWithAttachments(
                            message = replyMsg.copy(id = replyId, conversationId = 0L),
                            attachments = emptyList(),
                        )
                    }
                },
            )
        }
    }

    fun compactNow() {
        val cid = conversationId.value
        if (_isIncognito.value || cid <= 0L || _generating.value) return
        viewModelScope.launch {
            val compacted = c.compactor.compactNow(cid)
            _notices.tryEmit(
                if (compacted) "Compacted older messages into memory."
                else "Not enough messages to compact yet.",
            )
        }
    }

    fun syncNotebookSummary() {
        val cid = conversationId.value
        val pid = activeProjectId.value
        if (_isIncognito.value || cid <= 0L || pid == null || _generating.value) return
        viewModelScope.launch {
            when (c.notebookSync.syncNow(pid, cid)) {
                NotebookSyncManager.SyncOutcome.UPDATED_AI -> _notices.tryEmit("Updated notebook summary.")
                NotebookSyncManager.SyncOutcome.UPDATED_FALLBACK -> _notices.tryEmit("Saved quick digest to notebook.")
                NotebookSyncManager.SyncOutcome.SKIPPED -> _notices.tryEmit("Nothing to summarize yet.")
                NotebookSyncManager.SyncOutcome.FAILED -> _notices.tryEmit("Couldn't update notebook summary.")
            }
        }
    }

    /** Copies picked files into app storage and queues them for the next message. */
    fun addAttachments(uris: List<Uri>, cleanupFiles: List<File> = emptyList()) {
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
            try {
                val budget = PromptFormat.documentCharBudget(options.value.mode.historyCap)
                for (uri in uris) {
                    try {
                        val added = c.attachments.import(uri, budget)
                        var overflow = emptyList<AttachmentEntity>()
                        _pending.update { current ->
                            val (next, rejected) = partitionPendingAttachments(current, added)
                            overflow = rejected
                            next
                        }
                        if (overflow.isNotEmpty()) {
                            c.attachments.delete(overflow)
                            _notices.tryEmit("Nano can look at up to $MAX_IMAGES_PER_REQUEST images per message.")
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        _notices.tryEmit(e.message ?: "Couldn't attach that file.")
                    }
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

    fun removeAttachment(a: AttachmentEntity) {
        _pending.update { it - a }
        c.scope.launch { c.attachments.delete(listOf(a)) }
    }

    override fun onCleared() {
        val leftover = _pending.value
        if (leftover.isNotEmpty()) {
            c.scope.launch { c.attachments.delete(leftover) }
        }
        if (_isIncognito.value) {
            val incognitoAttachments = _incognitoMessages.value.flatMap { it.attachments }
            if (incognitoAttachments.isNotEmpty()) {
                c.scope.launch { c.attachments.delete(incognitoAttachments) }
            }
        }
    }

    fun regenerate() {
        if (_generating.value) return
        if (_isIncognito.value) {
            val snapshot = _incognitoMessages.value
            if (snapshot.isEmpty()) return
            val trimmed = if (!snapshot.last().message.isUser) snapshot.dropLast(1) else snapshot
            if (trimmed.isEmpty()) return
            _incognitoMessages.value = trimmed
            streamIncognitoReply()
            return
        }
        val id = conversationId.value
        if (id == 0L) return
        run { generator, onUpdate -> generator.regenerate(id, onUpdate) }
    }

    fun editAndRegenerate(messageId: Long, newText: String) {
        if (_generating.value) return
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return
        if (_isIncognito.value) {
            val current = _incognitoMessages.value
            val idx = current.indexOfFirst { it.message.id == messageId }
            if (idx < 0) return
            val removedAttachments = current.subList(idx + 1, current.size).flatMap { it.attachments }
            val updated = current.subList(0, idx + 1).mapIndexed { i, item ->
                if (i == idx) item.copy(message = item.message.copy(text = trimmed)) else item
            }
            _incognitoMessages.value = updated
            if (removedAttachments.isNotEmpty()) {
                c.scope.launch { c.attachments.delete(removedAttachments) }
            }
            streamIncognitoReply()
            return
        }
        val cid = conversationId.value
        if (cid <= 0L) return
        run { generator, onUpdate ->
            if (c.repo.editMessageAndTrimAfter(cid, messageId, trimmed)) {
                generator.regenerate(cid, onUpdate)
            }
        }
    }

    fun editAndFork(messageId: Long, newText: String, onOpenForked: (Long) -> Unit) {
        if (_isIncognito.value || _generating.value) return
        val cid = conversationId.value
        if (cid <= 0L) return
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val newId = c.repo.forkConversation(cid, messageId, overrideLastUserText = trimmed)
            if (newId != null) {
                onOpenForked(newId)
            } else {
                _notices.tryEmit("Couldn't fork conversation.")
            }
        }
    }

    fun forkFrom(messageId: Long, onOpenForked: (Long) -> Unit) {
        if (_isIncognito.value || _generating.value) return
        val cid = conversationId.value
        if (cid <= 0L) return
        viewModelScope.launch {
            val newId = c.repo.forkConversation(cid, messageId)
            if (newId != null) {
                onOpenForked(newId)
            } else {
                _notices.tryEmit("Couldn't fork conversation.")
            }
        }
    }

    fun deleteMessage(messageId: Long) {
        if (_generating.value) return
        if (_isIncognito.value) {
            val current = _incognitoMessages.value
            val target = current.firstOrNull { it.message.id == messageId } ?: return
            _incognitoMessages.value = current.filterNot { it.message.id == messageId }
            if (target.attachments.isNotEmpty()) {
                c.scope.launch { c.attachments.delete(target.attachments) }
            }
            return
        }
        val cid = conversationId.value
        if (cid <= 0L) return
        viewModelScope.launch {
            c.repo.deleteMessageWithFiles(cid, messageId)
        }
    }

    fun escalateLastReply() {
        if (_generating.value) return
        if (_isIncognito.value) {
            val snapshot = _incognitoMessages.value
            if (snapshot.isEmpty()) return
            val trimmed = if (!snapshot.last().message.isUser) snapshot.dropLast(1) else snapshot
            if (trimmed.isEmpty()) return
            draft.value = options.value.copy(mode = NanoMode.FULL, thinking = true)
            _incognitoMessages.value = trimmed
            streamIncognitoReply()
            return
        }
        val cid = conversationId.value
        if (cid <= 0L) return
        run { generator, onUpdate ->
            generator.regenerateWithOptions(cid, NanoMode.FULL, thinking = true, onUpdate = onUpdate)
        }
    }

    fun openFind(initial: String? = null) {
        _findOpen.value = true
        preferNewestMatch = true
        if (initial != null) {
            _findQuery.value = initial.trim()
        }
        val matches = matchingMessageIds.value
        if (matches.isNotEmpty()) {
            preferNewestMatch = false
            _activeMatchIndex.value = matches.lastIndex
        }
    }

    fun setFindQuery(q: String) {
        preferNewestMatch = true
        _findQuery.value = q
    }

    fun nextMatch() {
        val size = matchingMessageIds.value.size
        if (size <= 0) return
        preferNewestMatch = false
        _activeMatchIndex.update { (it + 1) % size }
    }

    fun prevMatch() {
        val size = matchingMessageIds.value.size
        if (size <= 0) return
        preferNewestMatch = false
        _activeMatchIndex.update { if (it <= 0) size - 1 else it - 1 }
    }

    fun closeFind() {
        _findOpen.value = false
        _findQuery.value = ""
        _activeMatchIndex.value = 0
        preferNewestMatch = false
    }

    fun setHandsFreeActive(active: Boolean) {
        _handsFreeActive.value = active
    }

    fun toggleSpeak(messageId: Long, text: String) {
        if (c.voiceOutput.speakingMessageId.value == messageId && c.voiceOutput.isSpeaking.value) {
            c.voiceOutput.stop()
        } else {
            val s = settings.value
            viewModelScope.launch {
                c.voiceOutput.speak(
                    text = text,
                    messageId = messageId,
                    rate = s.ttsRate,
                    voiceName = s.ttsVoiceName,
                )
            }
        }
    }

    fun stopSpeaking() {
        c.voiceOutput.stop()
    }

    fun setSpeechLocaleTag(tag: String) {
        viewModelScope.launch { c.settings.setSpeechLocaleTag(tag) }
    }

    fun saveVoiceMemoToNotebook(projectId: Long, title: String, transcript: String) {
        viewModelScope.launch {
            val id = c.projects.addNoteSource(projectId, title, transcript)
            _notices.tryEmit(
                if (id != null) "Saved voice memo to notebook." else "Couldn't save voice memo.",
            )
        }
    }

    private fun run(block: suspend (ChatGenerator, (LiveReply) -> Unit) -> Unit) {
        _generating.value = true
        val s = settings.value
        val autoSpeak = s.ttsAutoSpeak && !_handsFreeActive.value
        val sentenceBuffer = if (autoSpeak) IncrementalSentenceBuffer() else null
        val ttsChannel = if (autoSpeak) Channel<String>(Channel.UNLIMITED) else null
        val autoSpeakId = if (autoSpeak) autoSpeakSeq.decrementAndGet() else 0L
        if (ttsChannel != null) {
            viewModelScope.launch {
                for (sentence in ttsChannel) {
                    if (_handsFreeActive.value) break
                    c.voiceOutput.enqueueSentence(
                        sentence = sentence,
                        messageId = autoSpeakId,
                        rate = s.ttsRate,
                        voiceName = s.ttsVoiceName,
                    )
                }
            }
        }
        var latestText = ""
        val onUpdate: (LiveReply) -> Unit = { reply ->
            _live.value = reply
            if (sentenceBuffer != null && ttsChannel != null && reply.text.isNotEmpty() && !_handsFreeActive.value) {
                latestText = reply.text
                for (sentence in sentenceBuffer.pushFullText(reply.text)) {
                    ttsChannel.trySend(sentence)
                }
            }
        }

        val preRunLastMsgId = messages.value.lastOrNull()?.message?.id
        job = viewModelScope.launch {
            var cancelled = false
            try {
                block(c.generator, onUpdate)
            } catch (e: CancellationException) {
                cancelled = true
                ttsChannel?.close()
                if (autoSpeak) c.voiceOutput.stop()
                throw e
            } finally {
                if (!cancelled && sentenceBuffer != null && ttsChannel != null) {
                    withContext(NonCancellable) {
                        val latestMsg = if (_isIncognito.value) {
                            _incognitoMessages.value.lastOrNull()?.message
                        } else {
                            val cid = conversationId.value
                            if (cid > 0L) runCatching { c.repo.messagesOnce(cid) }.getOrNull()?.lastOrNull()?.message else null
                        }
                        val newReply = latestMsg?.takeIf { it.id != preRunLastMsgId }
                        val errored = newReply != null && !newReply.isUser && newReply.status == MessageEntity.STATUS_ERROR
                        if (errored || _handsFreeActive.value) {
                            ttsChannel.close()
                            c.voiceOutput.stop()
                        } else {
                            val finalText = newReply?.takeIf { !it.isUser && it.text.isNotBlank() }?.text ?: latestText
                            if (finalText.isNotBlank()) {
                                sentenceBuffer.flushRemaining(finalText)?.let { ttsChannel.trySend(it) }
                            }
                            ttsChannel.close()
                        }
                    }
                }
                _live.value = null
                _generating.value = false
            }
        }
    }

    fun stop() {
        job?.cancel()
        if (settings.value.ttsAutoSpeak && !_handsFreeActive.value) {
            c.voiceOutput.stop()
        }
    }

    fun setMode(mode: NanoMode) = updateOptions(options.value.copy(mode = mode))
    fun setThinking(on: Boolean) = updateOptions(options.value.copy(thinking = on))
    fun setWeb(on: Boolean) = updateOptions(options.value.copy(web = on))
    fun setOfflineWikiEnabled(on: Boolean) = viewModelScope.launch { c.settings.setOfflineWikiEnabled(on) }

    fun toggleSaveMiniApp(card: ActionCard) {
        val html = card.params["html"].orEmpty()
        if (html.isBlank()) return
        val title = card.params["title"]?.takeIf { it.isNotBlank() } ?: card.title.ifBlank { "Mini App" }
        viewModelScope.launch(Dispatchers.IO) {
            val existing = c.savedMiniApps.findByHtml(html)
            if (existing != null) {
                c.savedMiniApps.delete(existing.id)
                _notices.tryEmit("Removed mini-app from Apps.")
            } else {
                c.savedMiniApps.save(
                    title = title,
                    html = html,
                    sourceConversationId = conversationId.value.takeIf { it > 0L && !_isIncognito.value },
                )
                _notices.tryEmit("Saved mini-app to Apps.")
            }
        }
    }

    fun fixMiniAppError(card: ActionCard, errorMessage: String) {
        if (_generating.value) return
        val current = options.value
        val targetOptions = if (current.mode == NanoMode.FAST) {
            current.copy(mode = NanoMode.FULL, agent = false)
        } else {
            null
        }
        val title = card.title.ifBlank { "Mini App" }
        sendInternal(
            text = "Fix this JavaScript runtime error in the '$title' mini-app: ${errorMessage.take(300)}",
            overrideOptions = targetOptions,
        )
    }

    suspend fun readOfflineWikiArticle(
        title: String,
        section: String? = null,
        offsetChars: Int = 0,
    ): WikiArticlePage? = c.wiki.readArticle(title, section, offsetChars, maxChars = 12_000)

    fun selectPreset(preset: PromptPreset?) {
        savedState[KEY_DRAFT_PRESET_ID] = preset?.id
        draftPresetId.value = preset?.id
        val id = conversationId.value
        val current = options.value
        val s = settings.value
        val nextOptions = if (preset != null) {
            ChatOptions(
                mode = preset.defaultMode ?: current.mode,
                thinking = preset.defaultThinking ?: current.thinking,
                web = when (preset.defaultWebSearch) {
                    true -> s.braveApiKey.isNotBlank()
                    false -> false
                    null -> current.web
                },
                agent = current.agent,
            )
        } else null
        if (_isIncognito.value || id == 0L) {
            if (nextOptions != null) draft.value = nextOptions
        } else {
            viewModelScope.launch {
                c.repo.setPreset(id, preset?.id)
                if (nextOptions != null && nextOptions != current) {
                    c.repo.setOptions(id, nextOptions.mode, nextOptions.thinking, nextOptions.web, nextOptions.agent)
                }
            }
        }
    }

    private fun updateOptions(o: ChatOptions) {
        val id = conversationId.value
        if (_isIncognito.value || id == 0L) draft.value = o
        else viewModelScope.launch { c.repo.setOptions(id, o.mode, o.thinking, o.web, o.agent) }
    }

    fun recheckModel() = model.check(options.value.mode, refresh = true)
    fun download(mode: NanoMode) = model.download(mode)

    fun exportMarkdown(includeThoughts: Boolean = false): String {
        val msgs = messages.value
        if (msgs.isEmpty()) return ""
        val fallbackTitle = if (_isIncognito.value) "Temporary chat" else "New chat"
        val conv = conversation.value ?: options.value.let { (m, t, w, a) ->
            ConversationEntity(
                title = fallbackTitle,
                mode = m.name,
                thinking = t,
                webSearch = w,
                agentMode = a,
            )
        }
        return formatConversationMarkdown(conv, msgs, includeThoughts)
    }

    fun suggestedExportFileName(): String =
        suggestedFileName(conversation.value?.title ?: if (_isIncognito.value) "Temporary chat" else "New chat")

    companion object {
        const val KEY_CONVERSATION_ID = "conversation_id"
        const val KEY_DRAFT_PRESET_ID = "draft_preset_id"
        const val KEY_DRAFT_PROJECT_ID = "draft_project_id"
        const val KEY_INCOGNITO = "incognito"
    }
}

internal fun partitionPendingAttachments(
    current: List<AttachmentEntity>,
    added: List<AttachmentEntity>,
    maxImages: Int = MAX_IMAGES_PER_REQUEST,
): Pair<List<AttachmentEntity>, List<AttachmentEntity>> {
    var room = (maxImages - current.count { it.isImage }).coerceAtLeast(0)
    val accepted = ArrayList<AttachmentEntity>(added.size)
    val overflow = ArrayList<AttachmentEntity>()
    for (a in added) {
        if (!a.isImage) {
            accepted.add(a)
        } else if (room > 0) {
            accepted.add(a)
            room--
        } else {
            overflow.add(a)
        }
    }
    return (current + accepted) to overflow
}
