package dev.nanochat.ui.code

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.nanochat.AppContainer
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.ai.ContextUsage
import dev.nanochat.ai.MAX_IMAGES_PER_REQUEST
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.ai.embeddings.SemanticRetriever
import dev.nanochat.ai.estimateContextUsage
import dev.nanochat.ai.sandbox.CodeExecutionRequest
import dev.nanochat.chat.ContextCompactor
import dev.nanochat.chat.formatConversationMarkdown
import dev.nanochat.chat.formatTokensPerSecond
import dev.nanochat.chat.suggestedFileName
import dev.nanochat.code.agent.CodeAgentRunner
import dev.nanochat.code.agent.CodeLiveUpdate
import dev.nanochat.code.agent.CodePlan
import dev.nanochat.code.agent.CodePlanJson
import dev.nanochat.code.agent.CodePlanStep
import dev.nanochat.code.agent.CodeRunnerConfig
import dev.nanochat.code.agent.CodeTurnOutcome
import dev.nanochat.code.agent.CodeTurnRequest
import dev.nanochat.code.agent.EditApprovalDecision
import dev.nanochat.code.agent.EditApprovalHandler
import dev.nanochat.code.agent.NanoCodeLlm
import dev.nanochat.code.agent.PendingEditApproval
import dev.nanochat.code.agent.RunSummaryJson
import dev.nanochat.code.subagents.SubagentDefinition
import dev.nanochat.code.workspace.CodePathPolicy
import dev.nanochat.code.workspace.CodeWorkspaceBackend
import dev.nanochat.code.workspace.FileChangeSnapshot
import dev.nanochat.code.workspace.TurnChangeSnapshot
import dev.nanochat.code.workspace.WorkspaceFileEntry
import dev.nanochat.code.workspace.computeUnifiedDiff
import dev.nanochat.code.workspace.countDiffStats
import dev.nanochat.data.ActionCardsJson
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.AttachmentStore
import dev.nanochat.data.CodeWorkspaceEntity
import dev.nanochat.data.CodeWorkspaceOverview
import dev.nanochat.data.ConversationEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.data.SourcesJson
import dev.nanochat.data.findMatchingMessageIds
import dev.nanochat.settings.Settings
import dev.nanochat.ui.chat.partitionPendingAttachments
import dev.nanochat.ui.common.ModelStatusController
import dev.nanochat.ui.common.ModelUi
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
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
class CodeViewModel(
    private val c: AppContainer,
    initialId: Long,
    initialWorkspaceId: Long? = null,
    private val savedState: SavedStateHandle,
    initialSearchQuery: String? = null,
    val initialBuildApp: Boolean = false,
) : ViewModel() {

    private val initialConversationId =
        savedState.get<Long>(KEY_CONVERSATION_ID)?.takeIf { it > 0L } ?: initialId
    private val initialDraftWorkspaceId =
        savedState.get<Long>(KEY_WORKSPACE_ID)?.takeIf { it > 0L } ?: initialWorkspaceId?.takeIf { it > 0L }

    private val conversationId = MutableStateFlow(initialConversationId)
    private val draftWorkspaceId = MutableStateFlow(initialDraftWorkspaceId)

    private val draftInteractionMode = MutableStateFlow(CodeInteractionMode.CODE)
    private val draftMode = MutableStateFlow<NanoMode?>(null)
    private val draftThinking = MutableStateFlow<Boolean?>(null)
    private val draftWeb = MutableStateFlow<Boolean?>(null)
    private val draftReviewEditsOverride = MutableStateFlow<Boolean?>(null)

    private val conversationFlow = conversationId
        .flatMapLatest { cid -> if (cid <= 0L) flowOf(null) else c.repo.conversation(cid) }

    val conversation: StateFlow<ConversationEntity?> = conversationFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val activeWorkspaceId: StateFlow<Long?> = combine(conversation, draftWorkspaceId) { conv, draftWsId ->
        conv?.workspaceId ?: draftWsId
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), initialDraftWorkspaceId)

    val workspace: StateFlow<CodeWorkspaceEntity?> = activeWorkspaceId
        .flatMapLatest { wid -> if (wid == null || wid <= 0L) flowOf(null) else c.codeWorkspaces.observeWorkspace(wid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val allWorkspaces: StateFlow<List<CodeWorkspaceOverview>> = c.codeWorkspaces.workspaces
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val messages: StateFlow<List<MessageWithAttachments>> = conversationId
        .flatMapLatest { cid -> if (cid <= 0L) flowOf(emptyList()) else c.repo.messages(cid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val settings: StateFlow<Settings> = c.settings.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Settings())

    val interactionMode: StateFlow<CodeInteractionMode> = combine(conversation, draftInteractionMode) { conv, draft ->
        if (conv != null) CodeInteractionMode.parse(conv.codeInteractionMode) else draft
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CodeInteractionMode.CODE)

    val mode: StateFlow<NanoMode> = combine(conversation, draftMode, settings) { conv, draft, _ ->
        when {
            conv != null -> NanoMode.parse(conv.mode)
            draft != null -> draft
            else -> NanoMode.FULL
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NanoMode.FULL)

    val thinking: StateFlow<Boolean> = combine(conversation, draftThinking, settings) { conv, draft, s ->
        when {
            conv != null -> conv.thinking
            draft != null -> draft
            else -> s.defaultThinking
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val web: StateFlow<Boolean> = combine(conversation, draftWeb, settings) { conv, draft, s ->
        when {
            conv != null -> conv.webSearch
            draft != null -> draft
            else -> s.defaultWebSearch && s.braveApiKey.isNotBlank()
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val reviewEdits: StateFlow<Boolean> = combine(
        conversation,
        draftReviewEditsOverride,
        workspace,
    ) { conv, draftOverride, ws ->
        val override = if (conv != null) conv.reviewEditsOverride else draftOverride
        override ?: (ws?.isSaf == true)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _live = MutableStateFlow<CodeLiveUpdate?>(null)
    val live: StateFlow<CodeLiveUpdate?> = _live.asStateFlow()

    private val _generating = MutableStateFlow(false)
    val generating: StateFlow<Boolean> = _generating.asStateFlow()

    private val _pendingApproval = MutableStateFlow<PendingEditApproval?>(null)
    val pendingApproval: StateFlow<PendingEditApproval?> = _pendingApproval.asStateFlow()

    val subagents: StateFlow<List<SubagentDefinition>> = c.subagents.allSubagents

    private val _workspaceFiles = MutableStateFlow<List<WorkspaceFileEntry>>(emptyList())
    val workspaceFiles: StateFlow<List<WorkspaceFileEntry>> = _workspaceFiles.asStateFlow()

    private val _turnSnapshots = MutableStateFlow<List<TurnChangeSnapshot>>(emptyList())
    val turnSnapshots: StateFlow<List<TurnChangeSnapshot>> = _turnSnapshots.asStateFlow()

    private val _pending = MutableStateFlow<List<AttachmentEntity>>(emptyList())
    val pending: StateFlow<List<AttachmentEntity>> = _pending.asStateFlow()

    private val importCount = MutableStateFlow(0)
    val importing: StateFlow<Boolean> = importCount
        .map { it > 0 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _pythonRunState = MutableStateFlow<PythonRunUiState?>(null)
    val pythonRunState: StateFlow<PythonRunUiState?> = _pythonRunState.asStateFlow()

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    val voice get() = c.voice
    val speakingMessageId: StateFlow<Long?> = c.voiceOutput.speakingMessageId

    val savedMiniAppHtmls: StateFlow<Set<String>> = c.savedMiniApps.apps
        .map { list -> list.mapTo(HashSet()) { it.html } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val model = ModelStatusController(c.engine, c.settings, viewModelScope)

    val compacting: StateFlow<Boolean> = combine(conversationId, c.compactor.compactingConversationIds) { cid, ids ->
        cid > 0L && cid in ids
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val canCompact: StateFlow<Boolean> = combine(
        conversation,
        messages,
        generating,
        compacting,
    ) { conv, msgs, gen, comp ->
        if (conv == null || conv.id <= 0L || gen || comp) {
            false
        } else {
            val active = ContextCompactor.filterMessagesAfterCompaction(msgs, conv.compactedBeforeMessageId)
            ContextCompactor.selectCompactionSplit(active) != null
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val contextUsage: StateFlow<ContextUsage> = combine(
        messages,
        mode,
        model.state,
        settings,
        conversation,
    ) { msgs, m, modelUi, s, conv ->
        val readyInfo = (modelUi as? ModelUi.Ready)?.info
        val baseSystem = s.systemPrompt.takeIf { it.isNotBlank() }
        val effectiveSystem = ContextCompactor.withCompactedMemory(baseSystem, conv?.compactedSummary)
        estimateContextUsage(
            messages = msgs,
            mode = m,
            modelTokenLimit = readyInfo?.tokenLimit,
            systemPrompt = effectiveSystem,
            compactedBeforeMessageId = conv?.compactedBeforeMessageId,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        estimateContextUsage(emptyList(), NanoMode.FULL, null, null),
    )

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

    private var job: Job? = null
    private var checkedMode: NanoMode? = null
    private val approvalLock = Any()
    private var approvalDeferred: CompletableDeferred<EditApprovalDecision>? = null

    init {
        if (initialConversationId > 0L) {
            savedState[KEY_CONVERSATION_ID] = initialConversationId
        }
        if (initialDraftWorkspaceId != null) {
            savedState[KEY_WORKSPACE_ID] = initialDraftWorkspaceId
        }
        viewModelScope.launch {
            mode.collect { m ->
                if (m != checkedMode) {
                    checkedMode = m
                    model.check(m)
                }
            }
        }
        viewModelScope.launch {
            workspace.collect { ws ->
                if (ws != null) {
                    refreshFilesFor(ws)
                } else {
                    _workspaceFiles.value = emptyList()
                }
            }
        }
        viewModelScope.launch {
            conversationId.collect { cid ->
                if (cid > 0L) {
                    refreshSnapshotsFor(cid)
                } else {
                    _turnSnapshots.value = emptyList()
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

    fun send(text: String) {
        if (_generating.value) return
        val prompt = text.trim()
        if (prompt.isEmpty() && _pending.value.isEmpty()) return
        val attachments = _pending.getAndUpdate { emptyList() }
        if (prompt.isEmpty() && attachments.isEmpty()) return
        launchCodeTurn(
            userText = prompt,
            attachments = attachments,
            approvedPlan = null,
            persistUserMessage = true,
            overrideInteractionMode = null,
            orchestratePlan = false,
        )
    }

    fun approvePlan(card: ActionCard) {
        if (_generating.value) return
        val plan = CodePlanJson.decodeFromCardParams(card.params)
        if (plan == null) {
            _notices.tryEmit("Couldn't decode plan details.")
            return
        }
        setInteractionMode(CodeInteractionMode.CODE)
        launchCodeTurn(
            userText = "Implement the approved plan: ${plan.title}",
            attachments = emptyList(),
            approvedPlan = plan.copy(approved = true),
            persistUserMessage = true,
            overrideInteractionMode = CodeInteractionMode.CODE,
            orchestratePlan = true,
        )
    }

    fun resolveEditApproval(decision: EditApprovalDecision) {
        val deferred = synchronized(approvalLock) {
            val d = approvalDeferred
            approvalDeferred = null
            d
        }
        _pendingApproval.value = null
        deferred?.complete(decision)
    }

    fun stop() {
        resolveEditApproval(EditApprovalDecision.REJECT)
        job?.cancel()
    }

    private fun launchCodeTurn(
        userText: String,
        attachments: List<AttachmentEntity>,
        approvedPlan: CodePlan?,
        persistUserMessage: Boolean,
        overrideInteractionMode: CodeInteractionMode?,
        orchestratePlan: Boolean = false,
    ) {
        if (_generating.value) return
        _generating.value = true
        val startedAt = System.currentTimeMillis()

        job = viewModelScope.launch {
            var persistedAttachments = false
            val currentMode = mode.value
            val currentThinking = thinking.value
            val currentWeb = web.value
            val effectiveInteractionMode = overrideInteractionMode ?: interactionMode.value
            val s = settings.value
            var cid = conversationId.value
            var resolvedWorkspace: CodeWorkspaceEntity? = null

            try {
                c.titleGenerator.cancelActive()
                c.compactor.cancelActive()

                if (cid <= 0L) {
                    cid = c.repo.create(
                        firstMessage = userText.ifEmpty { attachments.firstOrNull()?.name ?: "Code session" },
                        mode = currentMode,
                        thinking = currentThinking,
                        webSearch = currentWeb,
                        agentMode = true,
                        workspaceId = activeWorkspaceId.value,
                        codeInteractionMode = effectiveInteractionMode.name,
                        reviewEditsOverride = draftReviewEditsOverride.value,
                    )
                    savedState[KEY_CONVERSATION_ID] = cid
                    conversationId.value = cid
                } else if (overrideInteractionMode != null) {
                    val convNow = c.repo.conversationOnce(cid)
                    c.repo.setCodeOptions(
                        id = cid,
                        mode = currentMode,
                        thinking = currentThinking,
                        webSearch = currentWeb,
                        codeInteractionMode = overrideInteractionMode.name,
                        reviewEditsOverride = convNow?.reviewEditsOverride ?: draftReviewEditsOverride.value,
                    )
                }

                if (persistUserMessage) {
                    val inserted = c.repo.addMessage(
                        MessageEntity(
                            conversationId = cid,
                            role = MessageEntity.ROLE_USER,
                            text = userText,
                        ),
                        attachments,
                    )
                    if (inserted == null) return@launch
                    persistedAttachments = true
                }

                val conv = c.repo.conversationOnce(cid)
                val allMessages = c.repo.messagesOnce(cid)
                val ws = withContext(Dispatchers.IO) {
                    c.workspaceBackends.ensureWorkspaceForConversation(
                        conversationId = cid,
                        workspaceId = conv?.workspaceId ?: activeWorkspaceId.value,
                        priorMessages = allMessages,
                        titleHint = conv?.title ?: userText.take(48).ifBlank { "Code workspace" },
                    )
                }
                resolvedWorkspace = ws
                if (conv?.workspaceId != ws.id) {
                    c.repo.setWorkspaceId(cid, ws.id)
                }
                draftWorkspaceId.value = ws.id
                savedState[KEY_WORKSPACE_ID] = ws.id

                val backend = c.workspaceBackends.open(ws)
                val effectiveReviewEdits = (conv?.reviewEditsOverride ?: draftReviewEditsOverride.value) ?: ws.isSaf

                val activeMessages = ContextCompactor.filterMessagesAfterCompaction(
                    allMessages,
                    conv?.compactedBeforeMessageId,
                )
                val history = buildTurns(activeMessages, currentMode)
                val lastUserMsg = activeMessages.lastOrNull { it.message.isUser }
                val effectiveUserMessage = userText.ifBlank { lastUserMsg?.message?.text.orEmpty() }
                val attachedDocNames = (attachments.ifEmpty { lastUserMsg?.attachments.orEmpty() })
                    .filter { !it.isImage }
                    .map { it.name }

                val approvalHandler = object : EditApprovalHandler {
                    override suspend fun requestApproval(pending: PendingEditApproval): EditApprovalDecision {
                        val deferred = CompletableDeferred<EditApprovalDecision>()
                        synchronized(approvalLock) {
                            approvalDeferred?.complete(EditApprovalDecision.REJECT)
                            approvalDeferred = deferred
                        }
                        _pendingApproval.value = pending
                        return try {
                            deferred.await()
                        } finally {
                            synchronized(approvalLock) {
                                if (approvalDeferred === deferred) {
                                    approvalDeferred = null
                                }
                            }
                            if (_pendingApproval.value?.requestId == pending.requestId) {
                                _pendingApproval.value = null
                            }
                        }
                    }
                }

                val llm = NanoCodeLlm(c.engine, s.preferPreview)
                val runner = CodeAgentRunner(
                    llm = llm,
                    backend = backend,
                    subagentStore = c.subagents,
                    sandbox = c.codeSandbox,
                    miniAppVerifier = c.miniAppVerifier,
                    embeddingClient = c.embeddingClient,
                    embeddingIndex = c.embeddingIndex,
                    turnSnapshotStore = c.turnSnapshots,
                    editApprovalHandler = approvalHandler,
                    config = CodeRunnerConfig(),
                )

                val effectiveApprovedPlan = approvedPlan
                    ?: if (effectiveInteractionMode == CodeInteractionMode.CODE) {
                        findLatestIncompleteApprovedPlan(activeMessages)
                    } else {
                        null
                    }
                val shouldOrchestrate = effectiveInteractionMode == CodeInteractionMode.CODE &&
                    effectiveApprovedPlan != null &&
                    (orchestratePlan || CodePlanJson.isPlanContinuationPrompt(effectiveUserMessage))

                val request = CodeTurnRequest(
                    conversationId = cid,
                    userMessage = effectiveUserMessage,
                    history = history,
                    interactionMode = effectiveInteractionMode,
                    modelMode = currentMode,
                    thinking = currentThinking,
                    reviewEdits = effectiveReviewEdits,
                    webSearchEnabled = currentWeb && s.braveApiKey.isNotBlank(),
                    urlFetchEnabled = true,
                    braveApiKey = s.braveApiKey,
                    systemPrompt = ContextCompactor.withCompactedMemory(
                        s.systemPrompt.takeIf { it.isNotBlank() },
                        conv?.compactedSummary,
                    ),
                    temperature = s.temperature,
                    maxOutputTokens = null,
                    approvedPlan = effectiveApprovedPlan,
                    attachedDocNames = attachedDocNames,
                    orchestrateApprovedPlan = shouldOrchestrate,
                )

                val outcome = runner.runTurn(request) { update ->
                    _live.value = update
                }

                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val finalCards = RunSummaryJson.enrichTiming(
                    cards = outcome.actionCards,
                    elapsedMs = elapsed,
                    tokPerSec = formatTokensPerSecond(outcome.text, outcome.thoughts, elapsed),
                )
                c.repo.addMessage(
                    MessageEntity(
                        conversationId = cid,
                        role = MessageEntity.ROLE_MODEL,
                        text = outcome.text,
                        thoughts = outcome.thoughts.takeIf { it.isNotBlank() },
                        status = MessageEntity.STATUS_DONE,
                        modelLabel = buildCodeReplyLabel(
                            effectiveInteractionMode,
                            currentMode,
                            currentThinking,
                            currentWeb,
                            outcome,
                        ),
                        elapsedMs = elapsed,
                        sources = SourcesJson.encode(outcome.sources),
                        searchQuery = outcome.searchQuery,
                        actionCards = ActionCardsJson.encode(finalCards),
                    ),
                )
                c.codeWorkspaces.touch(ws.id)
                refreshFilesFor(ws)
                refreshSnapshotsFor(cid)
                c.titleGenerator.scheduleTitleIfNeeded(cid)

                if (contextUsage.value.fraction >= 0.85f) {
                    val freshConv = c.repo.conversationOnce(cid)
                    val freshMsgs = c.repo.messagesOnce(cid)
                    val activeAfter = ContextCompactor.filterMessagesAfterCompaction(
                        freshMsgs,
                        freshConv?.compactedBeforeMessageId,
                    )
                    if (ContextCompactor.selectCompactionSplit(activeAfter) != null) {
                        c.compactor.scheduleCompact(cid)
                    }
                }
            } catch (e: CancellationException) {
                val partial = _live.value
                withContext(NonCancellable) {
                    if (cid > 0L && partial != null &&
                        (partial.text.isNotBlank() || !partial.thoughts.isBlank() || partial.actionCards.isNotEmpty())
                    ) {
                        c.repo.addMessage(
                            MessageEntity(
                                conversationId = cid,
                                role = MessageEntity.ROLE_MODEL,
                                text = partial.text,
                                thoughts = partial.thoughts.takeIf { it.isNotBlank() },
                                status = MessageEntity.STATUS_STOPPED,
                                modelLabel = "${effectiveInteractionMode.label} · ${currentMode.label}",
                                elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L),
                                sources = SourcesJson.encode(partial.sources),
                                searchQuery = partial.searchQuery,
                                actionCards = ActionCardsJson.encode(partial.actionCards),
                            ),
                        )
                    }
                    resolvedWorkspace?.let { refreshFilesFor(it) }
                    if (cid > 0L) refreshSnapshotsFor(cid)
                }
                throw e
            } catch (e: Exception) {
                val partial = _live.value
                if (cid > 0L) {
                    c.repo.addMessage(
                        MessageEntity(
                            conversationId = cid,
                            role = MessageEntity.ROLE_MODEL,
                            text = partial?.text.orEmpty(),
                            thoughts = partial?.thoughts?.takeIf { it.isNotBlank() },
                            status = MessageEntity.STATUS_ERROR,
                            error = e.message?.takeIf { it.isNotBlank() } ?: "Code turn failed.",
                            modelLabel = "${effectiveInteractionMode.label} · ${currentMode.label}",
                            elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L),
                            sources = partial?.sources?.let { SourcesJson.encode(it) },
                            searchQuery = partial?.searchQuery,
                            actionCards = partial?.actionCards?.let { ActionCardsJson.encode(it) },
                        ),
                    )
                    resolvedWorkspace?.let { refreshFilesFor(it) }
                    refreshSnapshotsFor(cid)
                } else {
                    _notices.tryEmit(e.message ?: "Code turn failed.")
                }
            } finally {
                if (!persistedAttachments && attachments.isNotEmpty()) {
                    c.scope.launch { c.attachments.delete(attachments) }
                }
                resolveEditApproval(EditApprovalDecision.REJECT)
                _live.value = null
                _generating.value = false
            }
        }
    }

    private fun buildTurns(
        messages: List<MessageWithAttachments>,
        nanoMode: NanoMode,
    ): List<Turn> {
        val docBudget = PromptFormat.documentCharBudget(nanoMode.historyCap)
        val result = ArrayList<Turn>(messages.size)
        for (item in messages) {
            val m = item.message
            if (m.status == MessageEntity.STATUS_ERROR && m.text.isBlank()) continue
            val role = if (m.isUser) Role.USER else Role.MODEL
            val docs = item.attachments
                .filter { !it.isImage && !it.text.isNullOrBlank() }
                .map { PromptFormat.Document(it.name, it.text.orEmpty(), it.truncated) }
            val text = if (m.isUser && docs.isNotEmpty()) {
                PromptFormat.withDocuments(m.text, docs, docBudget)
            } else {
                m.text
            }
            val images = if (m.isUser) {
                item.attachments
                    .filter { it.isImage && !it.path.isNullOrBlank() }
                    .mapNotNull { att ->
                        att.path?.let { AttachmentStore.resolvePath(c.appContext, it) }
                    }
            } else {
                emptyList()
            }
            if (text.isBlank() && images.isEmpty()) continue
            result += Turn(role = role, text = text, images = images)
        }
        return result
    }

    private fun buildCodeReplyLabel(
        interaction: CodeInteractionMode,
        nanoMode: NanoMode,
        thinkingOn: Boolean,
        webOn: Boolean,
        outcome: CodeTurnOutcome,
    ): String = buildList {
        add(interaction.label)
        add(nanoMode.label)
        if (thinkingOn) add("thinking")
        if (webOn && outcome.sources.isNotEmpty()) add("web")
        if (outcome.toolCallsCount > 0) add("${outcome.toolCallsCount} tools")
        if (outcome.subagentCallsCount > 0) {
            add(if (outcome.subagentCallsCount == 1) "1 subagent" else "${outcome.subagentCallsCount} subagents")
        }
    }.joinToString(" · ")

    fun setInteractionMode(next: CodeInteractionMode) {
        draftInteractionMode.value = next
        persistCodeOptions(
            modeVal = mode.value,
            thinkingVal = thinking.value,
            webVal = web.value,
            interactionVal = next,
            reviewOverride = conversation.value?.reviewEditsOverride ?: draftReviewEditsOverride.value,
        )
    }

    fun setMode(next: NanoMode) {
        draftMode.value = next
        persistCodeOptions(
            modeVal = next,
            thinkingVal = thinking.value,
            webVal = web.value,
            interactionVal = interactionMode.value,
            reviewOverride = conversation.value?.reviewEditsOverride ?: draftReviewEditsOverride.value,
        )
    }

    fun setThinking(on: Boolean) {
        draftThinking.value = on
        persistCodeOptions(
            modeVal = mode.value,
            thinkingVal = on,
            webVal = web.value,
            interactionVal = interactionMode.value,
            reviewOverride = conversation.value?.reviewEditsOverride ?: draftReviewEditsOverride.value,
        )
    }

    fun setWeb(on: Boolean) {
        draftWeb.value = on
        persistCodeOptions(
            modeVal = mode.value,
            thinkingVal = thinking.value,
            webVal = on,
            interactionVal = interactionMode.value,
            reviewOverride = conversation.value?.reviewEditsOverride ?: draftReviewEditsOverride.value,
        )
    }

    fun setReviewEdits(on: Boolean) {
        draftReviewEditsOverride.value = on
        persistCodeOptions(
            modeVal = mode.value,
            thinkingVal = thinking.value,
            webVal = web.value,
            interactionVal = interactionMode.value,
            reviewOverride = on,
        )
    }

    private fun persistCodeOptions(
        modeVal: NanoMode,
        thinkingVal: Boolean,
        webVal: Boolean,
        interactionVal: CodeInteractionMode,
        reviewOverride: Boolean?,
    ) {
        val cid = conversationId.value
        if (cid > 0L) {
            viewModelScope.launch {
                c.repo.setCodeOptions(
                    id = cid,
                    mode = modeVal,
                    thinking = thinkingVal,
                    webSearch = webVal,
                    codeInteractionMode = interactionVal.name,
                    reviewEditsOverride = reviewOverride,
                )
            }
        }
    }

    fun switchWorkspace(workspaceId: Long) {
        draftWorkspaceId.value = workspaceId
        savedState[KEY_WORKSPACE_ID] = workspaceId
        val cid = conversationId.value
        viewModelScope.launch {
            if (cid > 0L) {
                c.repo.setWorkspaceId(cid, workspaceId)
            }
            val ws = c.codeWorkspaces.workspaceOnce(workspaceId)
            if (ws != null) {
                refreshFilesFor(ws)
                _notices.tryEmit("Switched workspace to ${ws.name}.")
            }
        }
    }

    suspend fun createManagedWorkspace(
        name: String,
        description: String = "",
    ): Result<CodeWorkspaceEntity> = viewModelScope.async {
        try {
            val cleanName = name.trim()
            require(cleanName.isNotEmpty()) { "Workspace name is required." }
            val ws = c.codeWorkspaces.createManagedWorkspace(cleanName, description)
            draftWorkspaceId.value = ws.id
            savedState[KEY_WORKSPACE_ID] = ws.id
            val cid = conversationId.value
            if (cid > 0L) {
                c.repo.setWorkspaceId(cid, ws.id)
            }
            refreshFilesFor(ws)
            _notices.tryEmit("Created workspace “${ws.name}”.")
            Result.success(ws)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }.await()

    fun linkSafWorkspace(treeUri: Uri, displayName: String) {
        viewModelScope.launch {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                c.appContext.contentResolver.takePersistableUriPermission(treeUri, flags)
            }.onFailure {
                runCatching {
                    c.appContext.contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            val ws = runCatching {
                c.codeWorkspaces.linkSafWorkspace(treeUri.toString(), displayName)
            }.getOrElse { e ->
                _notices.tryEmit(e.message ?: "Couldn't link folder.")
                return@launch
            }
            draftWorkspaceId.value = ws.id
            savedState[KEY_WORKSPACE_ID] = ws.id
            val cid = conversationId.value
            if (cid > 0L) {
                c.repo.setWorkspaceId(cid, ws.id)
            }
            refreshFilesFor(ws)
            _notices.tryEmit("Linked folder “${ws.name}”.")
        }
    }

    private suspend fun ensureActiveWorkspaceAndBackend(): Pair<CodeWorkspaceEntity, CodeWorkspaceBackend>? {
        val current = workspace.value
        val ws = current ?: withContext(Dispatchers.IO) {
            val existingId = activeWorkspaceId.value
            if (existingId != null && existingId > 0L) {
                c.codeWorkspaces.workspaceOnce(existingId)
            } else {
                null
            } ?: c.codeWorkspaces.createManagedWorkspace("Scratch workspace").also { created ->
                draftWorkspaceId.value = created.id
                savedState[KEY_WORKSPACE_ID] = created.id
                val cid = conversationId.value
                if (cid > 0L) c.repo.setWorkspaceId(cid, created.id)
            }
        }
        return ws to c.workspaceBackends.open(ws)
    }

    fun refreshFiles() {
        viewModelScope.launch {
            val ws = workspace.value ?: return@launch
            refreshFilesFor(ws)
        }
    }

    private suspend fun refreshFilesFor(ws: CodeWorkspaceEntity) {
        val list = withContext(Dispatchers.IO) {
            runCatching {
                c.workspaceBackends.open(ws).listFiles()
            }.getOrDefault(emptyList())
        }
        _workspaceFiles.value = list
    }

    private suspend fun refreshSnapshotsFor(cid: Long) {
        if (cid <= 0L) {
            _turnSnapshots.value = emptyList()
            return
        }
        val list = withContext(Dispatchers.IO) {
            runCatching { c.turnSnapshots.loadAll(cid) }.getOrDefault(emptyList())
        }
        _turnSnapshots.value = list
    }

    suspend fun readFileContent(path: String): String? = withContext(Dispatchers.IO) {
        val ws = workspace.value ?: return@withContext null
        runCatching { c.workspaceBackends.open(ws).readFile(path) }.getOrNull()
    }

    fun saveFileContent(path: String, content: String) {
        viewModelScope.launch {
            val normalized = CodePathPolicy.normalizeRelativePath(path)
            if (normalized == null) {
                _notices.tryEmit("Invalid file path.")
                return@launch
            }
            val pair = ensureActiveWorkspaceAndBackend() ?: return@launch
            val (ws, backend) = pair
            try {
                withContext(Dispatchers.IO) {
                    val before = backend.readFile(normalized)
                    backend.writeFile(normalized, content)
                    recordManualSnapshot(
                        ws = ws,
                        summary = "Manual edit: $normalized",
                        changes = listOf(buildFileChange(normalized, before, content)),
                    )
                }
                c.codeWorkspaces.touch(ws.id)
                refreshFilesFor(ws)
                if (conversationId.value > 0L) refreshSnapshotsFor(conversationId.value)
                _notices.tryEmit("Saved $normalized.")
            } catch (e: Exception) {
                _notices.tryEmit(e.message ?: "Couldn't save $normalized.")
            }
        }
    }

    fun createNewFile(path: String, content: String = "") {
        saveFileContent(path, content)
    }

    fun deleteFile(path: String) {
        viewModelScope.launch {
            val normalized = CodePathPolicy.normalizeRelativePath(path) ?: return@launch
            val pair = ensureActiveWorkspaceAndBackend() ?: return@launch
            val (ws, backend) = pair
            try {
                val deleted = withContext(Dispatchers.IO) {
                    val before = backend.readFile(normalized)
                    val ok = backend.deleteFile(normalized)
                    if (ok && before != null) {
                        recordManualSnapshot(
                            ws = ws,
                            summary = "Deleted file: $normalized",
                            changes = listOf(buildFileChange(normalized, before, null)),
                        )
                    }
                    ok
                }
                c.codeWorkspaces.touch(ws.id)
                refreshFilesFor(ws)
                if (conversationId.value > 0L) refreshSnapshotsFor(conversationId.value)
                _notices.tryEmit(if (deleted) "Deleted $normalized." else "Couldn't delete $normalized.")
            } catch (e: Exception) {
                _notices.tryEmit(e.message ?: "Couldn't delete $normalized.")
            }
        }
    }

    fun importFilesToWorkspace(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val pair = ensureActiveWorkspaceAndBackend() ?: return@launch
            val (ws, backend) = pair
            val importedChanges = mutableListOf<FileChangeSnapshot>()
            var skipped = 0
            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val rawName = queryDisplayName(uri) ?: "imported_${System.currentTimeMillis()}.txt"
                    val normalized = CodePathPolicy.normalizeRelativePath(rawName)
                    if (normalized == null) {
                        skipped++
                        continue
                    }
                    val bytes = runCatching {
                        c.appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }.getOrNull()
                    if (bytes == null || bytes.size > CodePathPolicy.MAX_TEXT_FILE_BYTES ||
                        CodePathPolicy.isLikelyBinary(normalized, bytes)
                    ) {
                        skipped++
                        continue
                    }
                    val text = bytes.toString(Charsets.UTF_8)
                    val before = backend.readFile(normalized)
                    backend.writeFile(normalized, text)
                    importedChanges += buildFileChange(normalized, before, text)
                }
                if (importedChanges.isNotEmpty()) {
                    recordManualSnapshot(
                        ws = ws,
                        summary = "Imported ${importedChanges.size} file(s)",
                        changes = importedChanges,
                    )
                }
            }
            c.codeWorkspaces.touch(ws.id)
            refreshFilesFor(ws)
            if (conversationId.value > 0L) refreshSnapshotsFor(conversationId.value)
            val msg = buildString {
                append("Imported ${importedChanges.size} file(s)")
                if (skipped > 0) append(" ($skipped skipped)")
                append(".")
            }
            _notices.tryEmit(msg)
        }
    }

    fun importZipToWorkspace(uri: Uri) {
        viewModelScope.launch {
            val pair = ensureActiveWorkspaceAndBackend() ?: return@launch
            val (ws, backend) = pair
            val count = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = c.appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@runCatching -1
                    backend.importZip(bytes)
                }.getOrDefault(-1)
            }
            if (count >= 0) {
                c.codeWorkspaces.touch(ws.id)
                refreshFilesFor(ws)
                _notices.tryEmit("Imported $count file(s) from ZIP.")
            } else {
                _notices.tryEmit("Couldn't import ZIP archive.")
            }
        }
    }

    fun exportWorkspaceZip(uri: Uri) {
        viewModelScope.launch {
            val ws = workspace.value
            if (ws == null) {
                _notices.tryEmit("No active workspace to export.")
                return@launch
            }
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = c.workspaceBackends.open(ws).exportZip()
                    c.appContext.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } != null
                }.getOrDefault(false)
            }
            _notices.tryEmit(if (ok) "Exported workspace ZIP." else "Couldn't export workspace ZIP.")
        }
    }

    fun runPythonFile(path: String) {
        viewModelScope.launch {
            val pair = ensureActiveWorkspaceAndBackend() ?: return@launch
            val (ws, backend) = pair
            _pythonRunState.value = PythonRunUiState(path = path, running = true)
            try {
                val (code, allFiles) = withContext(Dispatchers.IO) {
                    backend.readFile(path) to backend.readAllTextFiles()
                }
                if (code == null) {
                    _pythonRunState.value = PythonRunUiState(
                        path = path,
                        running = false,
                        error = "File not found: $path",
                    )
                    return@launch
                }
                val result = c.codeSandbox.execute(
                    CodeExecutionRequest(
                        code = code,
                        files = allFiles,
                    ),
                )
                if (result.writtenFiles.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        val changes = mutableListOf<FileChangeSnapshot>()
                        for ((writtenPath, writtenContent) in result.writtenFiles) {
                            val normalized = CodePathPolicy.normalizeRelativePath(writtenPath) ?: continue
                            val before = backend.readFile(normalized)
                            if (before != writtenContent) {
                                backend.writeFile(normalized, writtenContent)
                                changes += buildFileChange(normalized, before, writtenContent)
                            }
                        }
                        if (changes.isNotEmpty()) {
                            recordManualSnapshot(
                                ws = ws,
                                summary = "Python run: $path",
                                changes = changes,
                            )
                        }
                    }
                    c.codeWorkspaces.touch(ws.id)
                    refreshFilesFor(ws)
                    if (conversationId.value > 0L) refreshSnapshotsFor(conversationId.value)
                }
                _pythonRunState.value = PythonRunUiState(
                    path = path,
                    running = false,
                    result = result,
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _pythonRunState.value = PythonRunUiState(
                    path = path,
                    running = false,
                    error = e.message ?: "Python execution failed.",
                )
            }
        }
    }

    fun clearPythonRunResult() {
        _pythonRunState.value = null
    }

    fun revertTurnSnapshot(snapshotId: String) {
        if (_generating.value) return
        val cid = conversationId.value
        val snapshot = _turnSnapshots.value.firstOrNull { it.id == snapshotId } ?: return
        if (snapshot.reverted) return
        viewModelScope.launch {
            val pair = ensureActiveWorkspaceAndBackend() ?: return@launch
            val (ws, backend) = pair
            val restored = withContext(Dispatchers.IO) {
                runCatching {
                    c.turnSnapshots.revertSnapshot(snapshot, backend)
                }.getOrDefault(-1)
            }
            if (restored >= 0) {
                c.codeWorkspaces.touch(ws.id)
                refreshFilesFor(ws)
                if (cid > 0L) refreshSnapshotsFor(cid)
                _notices.tryEmit("Reverted $restored file(s).")
            } else {
                _notices.tryEmit("Couldn't revert turn changes.")
            }
        }
    }

    fun saveCustomSubagent(def: SubagentDefinition) {
        viewModelScope.launch {
            val result = c.subagents.upsertCustom(def)
            result.onSuccess { saved ->
                _notices.tryEmit("Saved @${saved.handle}.")
            }.onFailure { err ->
                _notices.tryEmit(err.message ?: "Couldn't save subagent.")
            }
        }
    }

    fun deleteCustomSubagent(id: String) {
        viewModelScope.launch {
            val ok = c.subagents.deleteCustom(id)
            if (ok) _notices.tryEmit("Deleted custom subagent.")
        }
    }

    private fun buildFileChange(
        path: String,
        before: String?,
        after: String?,
    ): FileChangeSnapshot {
        val op = when {
            before == null && after != null -> FileChangeSnapshot.OP_CREATE
            before != null && after == null -> FileChangeSnapshot.OP_DELETE
            else -> FileChangeSnapshot.OP_EDIT
        }
        val (added, removed) = countDiffStats(before, after)
        val diff = computeUnifiedDiff(path, before, after)
        return FileChangeSnapshot(
            path = path,
            operation = op,
            beforeContent = before,
            afterContent = after,
            addedLines = added,
            removedLines = removed,
            diff = diff,
        )
    }

    private suspend fun recordManualSnapshot(
        ws: CodeWorkspaceEntity,
        summary: String,
        changes: List<FileChangeSnapshot>,
    ) {
        val cid = conversationId.value
        if (cid <= 0L || changes.isEmpty()) return
        val snap = TurnChangeSnapshot(
            id = UUID.randomUUID().toString(),
            conversationId = cid,
            workspaceId = ws.id,
            timestamp = System.currentTimeMillis(),
            summary = summary,
            changes = changes,
            reverted = false,
        )
        runCatching { c.turnSnapshots.save(snap) }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        c.appContext.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    fun regenerate() {
        if (_generating.value) return
        val cid = conversationId.value
        if (cid <= 0L) return
        viewModelScope.launch {
            val msgs = c.repo.messagesOnce(cid)
            val last = msgs.lastOrNull()?.message ?: return@launch
            if (!last.isUser) {
                c.repo.deleteMessage(last.id)
            }
            val latestUser = c.repo.messagesOnce(cid).lastOrNull { it.message.isUser } ?: return@launch
            launchCodeTurn(
                userText = latestUser.message.text,
                attachments = emptyList(),
                approvedPlan = null,
                persistUserMessage = false,
                overrideInteractionMode = null,
            )
        }
    }

    fun editAndRegenerate(messageId: Long, newText: String) {
        if (_generating.value) return
        val cid = conversationId.value
        if (cid <= 0L) return
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            if (c.repo.editMessageAndTrimAfter(cid, messageId, trimmed)) {
                launchCodeTurn(
                    userText = trimmed,
                    attachments = emptyList(),
                    approvedPlan = null,
                    persistUserMessage = false,
                    overrideInteractionMode = null,
                )
            }
        }
    }

    fun deleteMessage(messageId: Long) {
        if (_generating.value) return
        val cid = conversationId.value
        if (cid <= 0L) return
        viewModelScope.launch {
            c.repo.deleteMessageWithFiles(cid, messageId)
        }
    }

    fun forkFrom(messageId: Long, onOpenForked: (Long) -> Unit) {
        if (_generating.value) return
        val cid = conversationId.value
        if (cid <= 0L) return
        viewModelScope.launch {
            val newId = c.repo.forkConversation(cid, messageId)
            if (newId != null) {
                onOpenForked(newId)
            } else {
                _notices.tryEmit("Couldn't fork session.")
            }
        }
    }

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
                    sourceConversationId = conversationId.value.takeIf { it > 0L },
                )
                _notices.tryEmit("Saved mini-app to Apps.")
            }
        }
    }

    fun fixMiniAppError(card: ActionCard, errorMessage: String) {
        if (_generating.value) return
        setInteractionMode(CodeInteractionMode.CODE)
        val title = card.title.ifBlank { "Mini App" }
        launchCodeTurn(
            userText = "@miniapp Fix this JavaScript runtime error in the '$title' mini-app: ${errorMessage.take(300)}",
            attachments = emptyList(),
            approvedPlan = null,
            persistUserMessage = true,
            overrideInteractionMode = CodeInteractionMode.CODE,
        )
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

    fun compactNow() {
        val cid = conversationId.value
        if (cid <= 0L || _generating.value) return
        viewModelScope.launch {
            val compacted = c.compactor.compactNow(cid)
            _notices.tryEmit(
                if (compacted) "Compacted older turns into memory."
                else "Not enough turns to compact yet.",
            )
        }
    }

    fun exportMarkdown(includeThoughts: Boolean = false): String {
        val msgs = messages.value
        if (msgs.isEmpty()) return ""
        val conv = conversation.value ?: ConversationEntity(
            title = "Code session",
            mode = mode.value.name,
            thinking = thinking.value,
            webSearch = web.value,
            agentMode = true,
            workspaceId = activeWorkspaceId.value,
            codeInteractionMode = interactionMode.value.name,
        )
        return formatConversationMarkdown(conv, msgs, includeThoughts)
    }

    fun suggestedExportFileName(): String =
        suggestedFileName(conversation.value?.title ?: "Code session")

    fun suppressBiometricLock() {
        c.biometricLock.suppressNextLock()
    }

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
                val budget = PromptFormat.documentCharBudget(mode.value.historyCap)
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

    fun recheckModel() = model.check(mode.value, refresh = true)
    fun download(targetMode: NanoMode) = model.download(targetMode)

    override fun onCleared() {
        resolveEditApproval(EditApprovalDecision.REJECT)
        val leftover = _pending.value
        if (leftover.isNotEmpty()) {
            c.scope.launch { c.attachments.delete(leftover) }
        }
    }

    companion object {
        const val KEY_CONVERSATION_ID = "conversation_id"
        const val KEY_WORKSPACE_ID = "workspace_id"

        internal fun findLatestIncompleteApprovedPlan(messages: List<MessageWithAttachments>): CodePlan? {
            for (item in messages.asReversed()) {
                val msg = item.message
                if (msg.isUser) continue
                val cards = ActionCardsJson.decode(msg.actionCards)
                val planCard = cards.lastOrNull { it.kind == ActionCardKind.CODE_PLAN } ?: continue
                val plan = CodePlanJson.decodeFromCardParams(planCard.params) ?: continue
                val hasIncomplete = plan.approved && plan.steps.any { step ->
                    step.status != CodePlanStep.STATUS_DONE && step.status != CodePlanStep.STATUS_SKIPPED
                }
                return if (hasIncomplete) plan else null
            }
            return null
        }
    }
}
