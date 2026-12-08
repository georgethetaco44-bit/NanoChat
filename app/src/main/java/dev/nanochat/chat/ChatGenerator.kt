package dev.nanochat.chat

import android.content.ClipboardManager
import android.content.Context
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.ChatOptions
import dev.nanochat.ai.GenerationOptions
import dev.nanochat.ai.MAX_IMAGES_PER_REQUEST
import dev.nanochat.ai.NanoEngine
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.NotebookContext
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.Role
import dev.nanochat.ai.Turn
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.agent.AgentCheckpoint
import dev.nanochat.ai.agent.AgentCheckpointStore
import dev.nanochat.ai.agent.AgentLiveUpdate
import dev.nanochat.ai.agent.AgentOrchestrator
import dev.nanochat.ai.agent.AgentRunOutcome
import dev.nanochat.ai.agent.AgentRunProgress
import dev.nanochat.ai.agent.AgentWorkspace
import dev.nanochat.ai.agent.NanoAgentLlm
import dev.nanochat.ai.agent.OrchestratorConfig
import dev.nanochat.ai.embeddings.EmbeddingIndexStore
import dev.nanochat.ai.embeddings.SemanticRetriever
import dev.nanochat.ai.embeddings.TextEmbedder
import dev.nanochat.ai.estimateContextUsage
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.sandbox.OutputScraper
import dev.nanochat.ai.search.BraveSearch
import dev.nanochat.ai.tools.AndroidIntentTools
import dev.nanochat.ai.tools.CalculatorTool
import dev.nanochat.ai.tools.DateTimeTool
import dev.nanochat.ai.tools.FetchUrlTool
import dev.nanochat.ai.tools.NanoTool
import dev.nanochat.ai.tools.ToolRegistry
import dev.nanochat.ai.tools.UnitConverterTool
import dev.nanochat.ai.tools.WebSearchTool
import dev.nanochat.ai.tools.WikiReadArticleTool
import dev.nanochat.ai.tools.WikiSearchTool
import dev.nanochat.ai.wiki.WikiSearchEngine
import dev.nanochat.data.ActionCardsJson
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.AttachmentStore
import dev.nanochat.data.ChatRepository
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.data.ProjectRepository
import dev.nanochat.data.ProjectSourceEntity
import dev.nanochat.data.SourcesJson
import dev.nanochat.settings.PresetStore
import dev.nanochat.settings.PromptPreset
import dev.nanochat.settings.PromptTemplates
import dev.nanochat.settings.Settings
import dev.nanochat.settings.SettingsStore
import dev.nanochat.widget.NanoWidget
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** A reply while it is still streaming. */
data class LiveReply(
    val conversationId: Long,
    val text: String,
    val thoughts: String,
    val label: String,
    val startedAt: Long,
    val activity: String? = null,
    val searchQuery: String? = null,
    val sources: List<WebSource> = emptyList(),
    val actionCards: List<ActionCard> = emptyList(),
    val agentProgress: AgentRunProgress? = null,
)

/**
 * Turn-taking logic shared by the chat screen, temporary incognito chats, and the widget's quick-ask
 * popup: persist the user's message, stream Nano's reply, persist the reply, and schedule follow-up tasks.
 */
class ChatGenerator(
    private val context: Context,
    private val repo: ChatRepository,
    private val engine: NanoEngine,
    private val settings: SettingsStore,
    private val presets: PresetStore? = null,
    private val projects: ProjectRepository? = null,
    private val notebookSync: NotebookSyncManager? = null,
    private val titleGenerator: TitleGenerator? = null,
    private val compactor: ContextCompactor? = null,
    private val wiki: WikiSearchEngine? = null,
    private val codeSandbox: CodeSandbox? = null,
    private val agentCheckpoints: AgentCheckpointStore? = null,
    private val miniAppVerifier: MiniAppRuntimeVerifier? = null,
    private val embeddingClient: TextEmbedder? = null,
    private val embeddingIndex: EmbeddingIndexStore? = null,
) {
    /** Sends [userText] in [conversationId] and streams the reply. Cancel the caller to stop. */
    suspend fun send(
        conversationId: Long,
        userText: String,
        attachments: List<AttachmentEntity> = emptyList(),
        onUserMessageSaved: () -> Unit = {},
        onUpdate: (LiveReply) -> Unit,
    ) {
        if (repo.addMessage(MessageEntity(conversationId = conversationId, role = MessageEntity.ROLE_USER, text = userText), attachments) == null) return
        onUserMessageSaved()
        respond(conversationId, onUpdate)
    }

    /** Replaces the last model reply (if any) with a fresh one. */
    suspend fun regenerate(conversationId: Long, onUpdate: (LiveReply) -> Unit) {
        val deleted = repo.messagesOnce(conversationId).lastOrNull()?.message?.takeIf { !it.isUser }?.let {
            repo.deleteMessage(it.id)
        } != null
        val ran = respond(conversationId, onUpdate)
        if (deleted && !ran) {
            runCatching { NanoWidget.refresh(context) }
        }
    }

    /** Updates [conversationId]'s mode/thinking options and regenerates the last reply. */
    suspend fun regenerateWithOptions(
        conversationId: Long,
        mode: NanoMode,
        thinking: Boolean,
        onUpdate: (LiveReply) -> Unit,
    ) {
        val conv = repo.conversationOnce(conversationId) ?: return
        repo.setOptions(conversationId, mode, thinking, conv.webSearch, conv.agentMode)
        regenerate(conversationId, onUpdate)
    }

    /** Resumes an interrupted sequential agent run saved in [agentCheckpoints]. */
    suspend fun resumeAgent(conversationId: Long, onUpdate: (LiveReply) -> Unit): Boolean {
        notebookSync?.cancelActiveSync()
        titleGenerator?.cancelActive()
        compactor?.cancelActive()

        val checkpoint = withContext(Dispatchers.IO) { agentCheckpoints?.load(conversationId) } ?: return false
        val conv = repo.conversationOnce(conversationId) ?: return false
        val s = settings.current()
        val preset = conv.presetId?.let { presets?.find(it) }
        val userStylePrompt = expandSystemPrompt(resolveSystemPrompt(preset?.systemPrompt, s.systemPrompt))
        val label = buildReplyLabel(checkpoint.mode, thinking = true, webSearch = false, s = s, agent = true)

        val outcome = runOrchestratedTurn(
            conversationId = conversationId,
            userGoal = checkpoint.userGoal,
            backgroundContext = checkpoint.backgroundContext,
            userStylePrompt = userStylePrompt,
            initialFiles = emptyMap(),
            userImages = checkpoint.userImages,
            mode = checkpoint.mode,
            s = s,
            label = label,
            resumeFrom = checkpoint,
            saveCheckpoint = true,
            onUpdate = onUpdate,
            onPersist = { entity, status, rawText ->
                persistOrchestratedReply(conv, conversationId, s, conv.compactedBeforeMessageId, null, entity, status, rawText)
            },
        )
        return outcome != null
    }

    /**
     * Streams a temporary/incognito reply without reading or writing Room, widgets, or background
     * notebook/title/compaction managers.
     */
    suspend fun streamEphemeral(
        messages: List<MessageWithAttachments>,
        options: ChatOptions,
        preset: PromptPreset?,
        onUpdate: (LiveReply) -> Unit,
        onComplete: (MessageEntity) -> Unit,
    ) {
        val s = settings.current()
        val systemPrompt = expandSystemPrompt(resolveSystemPrompt(preset?.systemPrompt, s.systemPrompt))
        val ephemeralConvId = messages.firstOrNull()?.message?.conversationId ?: 0L
        val label = buildReplyLabel(options.mode, options.thinking, options.web, s, agent = options.agent)

        if (options.agent) {
            val inputs = buildAgentInputs(
                messages = messages,
                backgroundContextPrompt = null,
                userStylePrompt = systemPrompt,
                projectImages = emptyList(),
            )
            if (inputs.goal.isBlank()) return
            runOrchestratedTurn(
                conversationId = ephemeralConvId,
                userGoal = inputs.goal,
                backgroundContext = inputs.backgroundContext,
                userStylePrompt = inputs.userStylePrompt,
                initialFiles = inputs.initialFiles,
                userImages = inputs.userImages,
                mode = options.mode,
                s = s,
                label = label,
                resumeFrom = null,
                saveCheckpoint = false,
                onUpdate = onUpdate,
                onPersist = { entity, _, _ ->
                    if (entity != null) onComplete(entity)
                },
            )
            return
        }

        val history = buildHistory(messages, options.mode)
        if (history.isEmpty()) return

        val toolRegistry = buildToolRegistry(
            s = s,
            webSearchEnabled = options.web,
            wiki = wiki,
            mode = options.mode,
            codeSandbox = codeSandbox,
            outputScraper = buildOutputScraper(options.mode, s.preferPreview),
        )

        streamTurn(
            conversationId = ephemeralConvId,
            history = history,
            options = GenerationOptions(
                mode = options.mode,
                thinking = options.thinking,
                systemPrompt = systemPrompt,
                temperature = preset?.temperature ?: s.temperature,
                maxOutputTokens = preset?.maxOutputTokens,
                sessionId = null,
            ),
            preferPreview = s.preferPreview,
            tools = toolRegistry,
            label = label,
            onUpdate = onUpdate,
        ) { entity, _, _ ->
            if (entity != null) {
                onComplete(entity)
            }
        }
    }

    private suspend fun respond(conversationId: Long, onUpdate: (LiveReply) -> Unit): Boolean {
        notebookSync?.cancelActiveSync()
        titleGenerator?.cancelActive()
        compactor?.cancelActive()

        val conv = repo.conversationOnce(conversationId) ?: return false
        val s = settings.current()
        val preset = conv.presetId?.let { presets?.find(it) }
        val baseSystemPrompt = expandSystemPrompt(resolveSystemPrompt(preset?.systemPrompt, s.systemPrompt))
        val mode = NanoMode.parse(conv.mode)
        val allMessages = repo.messagesOnce(conversationId)
        val activeMessages = ContextCompactor.filterMessagesAfterCompaction(allMessages, conv.compactedBeforeMessageId)
        val projectId = conv.projectId
        var systemPrompt = baseSystemPrompt
        var agentBackgroundPrompt: String? = null
        var projectImages = emptyList<ProjectSourceEntity>()
        if (projectId != null && projects != null) {
            val project = projects.projectOnce(projectId)
            if (project != null) {
                val sources = projects.enabledSourcesOnce(projectId)
                val sourceBudget = NotebookContext.sourceCharBudget(mode.historyCap)
                val latestUserQuery = activeMessages.lastOrNull { it.message.isUser }?.message?.text.orEmpty().trim()
                val activeTextSources = NotebookContext.filterActiveSources(sources, conversationId)
                    .filter { !it.isImage && !it.text.isNullOrBlank() }
                val totalSourceChars = activeTextSources.sumOf { it.text.orEmpty().trim().length }
                val semanticExcerpts = if (
                    embeddingClient != null &&
                    latestUserQuery.isNotEmpty() &&
                    totalSourceChars > sourceBudget
                ) {
                    withTimeoutOrNull(NOTEBOOK_RETRIEVAL_TIMEOUT_MS) {
                        runCatching {
                            SemanticRetriever.selectNotebookSourceExcerpts(
                                sources = activeTextSources,
                                query = latestUserQuery,
                                totalCharBudget = sourceBudget,
                                embedder = embeddingClient,
                                index = embeddingIndex,
                            )
                        }.getOrNull()
                    }.orEmpty()
                } else {
                    emptyMap()
                }
                systemPrompt = NotebookContext.buildNotebookSystemPrompt(
                    baseSystemPrompt = baseSystemPrompt,
                    project = project,
                    sources = sources,
                    currentConversationId = conversationId,
                    mode = mode,
                    semanticExcerpts = semanticExcerpts,
                )
                agentBackgroundPrompt = NotebookContext.buildNotebookSystemPrompt(
                    baseSystemPrompt = null,
                    project = project,
                    sources = sources,
                    currentConversationId = conversationId,
                    mode = mode,
                    semanticExcerpts = semanticExcerpts,
                )
                projectImages = NotebookContext.selectProjectImages(
                    sources = sources,
                    currentConversationId = conversationId,
                    maxSlots = MAX_IMAGES_PER_REQUEST,
                )
            }
        }
        systemPrompt = ContextCompactor.withCompactedMemory(systemPrompt, conv.compactedSummary)
        agentBackgroundPrompt = ContextCompactor.withCompactedMemory(agentBackgroundPrompt, conv.compactedSummary)

        if (conv.agentMode) {
            val inputs = buildAgentInputs(
                messages = activeMessages,
                backgroundContextPrompt = agentBackgroundPrompt,
                userStylePrompt = baseSystemPrompt,
                projectImages = projectImages,
            )
            if (inputs.goal.isBlank()) return false
            withContext(Dispatchers.IO) { agentCheckpoints?.delete(conversationId) }
            val label = buildReplyLabel(mode, thinking = true, webSearch = false, s = s, agent = true)
            runOrchestratedTurn(
                conversationId = conversationId,
                userGoal = inputs.goal,
                backgroundContext = inputs.backgroundContext,
                userStylePrompt = inputs.userStylePrompt,
                initialFiles = inputs.initialFiles,
                userImages = inputs.userImages,
                mode = mode,
                s = s,
                label = label,
                resumeFrom = null,
                saveCheckpoint = true,
                onUpdate = onUpdate,
                onPersist = { entity, status, rawText ->
                    persistOrchestratedReply(conv, conversationId, s, conv.compactedBeforeMessageId, systemPrompt, entity, status, rawText)
                },
            )
            return true
        }

        val history = buildHistory(activeMessages, mode, projectImages)
        if (history.isEmpty()) return false

        val toolRegistry = buildToolRegistry(
            s = s,
            webSearchEnabled = conv.webSearch,
            wiki = wiki,
            mode = mode,
            codeSandbox = codeSandbox,
            outputScraper = buildOutputScraper(mode, s.preferPreview),
        )
        val label = buildReplyLabel(mode, conv.thinking, conv.webSearch, s, agent = false)
        val sessionId = if (s.sessionCacheEnabled) {
            "conv-$conversationId-${mode.name}-${(systemPrompt ?: "").hashCode()}-${conv.compactedBeforeMessageId ?: 0L}"
        } else {
            null
        }

        streamTurn(
            conversationId = conversationId,
            history = history,
            options = GenerationOptions(
                mode = mode,
                thinking = conv.thinking,
                systemPrompt = systemPrompt,
                temperature = preset?.temperature ?: s.temperature,
                maxOutputTokens = preset?.maxOutputTokens,
                sessionId = sessionId,
                enablePrefixCaching = s.sessionCacheEnabled &&
                    mode == NanoMode.FULL &&
                    !conv.thinking &&
                    !systemPrompt.isNullOrBlank() &&
                    history.none { it.images.isNotEmpty() },
            ),
            preferPreview = s.preferPreview,
            tools = toolRegistry,
            label = label,
            onUpdate = onUpdate,
        ) { entity, status, rawText ->
            persistAndScheduleFollowUps(
                conv = conv,
                conversationId = conversationId,
                mode = mode,
                systemPrompt = systemPrompt,
                s = s,
                entity = entity,
                status = status,
                rawText = rawText,
            )
        }
        return true
    }

    private suspend fun persistOrchestratedReply(
        conv: dev.nanochat.data.ConversationEntity,
        conversationId: Long,
        s: Settings,
        @Suppress("UNUSED_PARAMETER") compactedBeforeMessageId: Long?,
        systemPrompt: String?,
        entity: MessageEntity?,
        status: String,
        rawText: String,
    ) {
        persistAndScheduleFollowUps(
            conv = conv,
            conversationId = conversationId,
            mode = NanoMode.parse(conv.mode),
            systemPrompt = systemPrompt,
            s = s,
            entity = entity,
            status = status,
            rawText = rawText,
        )
    }

    private suspend fun persistAndScheduleFollowUps(
        conv: dev.nanochat.data.ConversationEntity,
        conversationId: Long,
        mode: NanoMode,
        systemPrompt: String?,
        s: Settings,
        entity: MessageEntity?,
        status: String,
        rawText: String,
    ) {
        if (entity != null) {
            try {
                repo.addMessage(entity)
            } catch (_: android.database.sqlite.SQLiteConstraintException) {
                // conversation deleted mid-stream
            }
        }
        runCatching { NanoWidget.refresh(context) }
        val projectId = conv.projectId
        if (projectId != null && (status == MessageEntity.STATUS_DONE || (status == MessageEntity.STATUS_STOPPED && rawText.isNotBlank()))) {
            notebookSync?.scheduleSync(projectId, conversationId)
        }
        if ((status == MessageEntity.STATUS_DONE || (status == MessageEntity.STATUS_STOPPED && rawText.isNotBlank())) && rawText.isNotBlank()) {
            if (!conv.titleCustomized && !conv.titleAutoGenerated) {
                titleGenerator?.scheduleTitleIfNeeded(conversationId)
            }
            if (s.autoCompactEnabled) {
                val updatedMessages = runCatching { repo.messagesOnce(conversationId) }.getOrNull()
                if (updatedMessages != null) {
                    val tokenLimit = runCatching { engine.info(mode, s.preferPreview).tokenLimit }.getOrNull()
                    val usage = estimateContextUsage(
                        messages = updatedMessages,
                        mode = mode,
                        modelTokenLimit = tokenLimit,
                        systemPrompt = systemPrompt,
                        compactedBeforeMessageId = conv.compactedBeforeMessageId,
                    )
                    if (usage.trimmedTurns > 0) {
                        compactor?.scheduleCompact(conversationId)
                    }
                }
            }
        }
    }

    private suspend fun runOrchestratedTurn(
        conversationId: Long,
        userGoal: String,
        backgroundContext: String?,
        userStylePrompt: String? = null,
        initialFiles: Map<String, String>,
        userImages: List<String> = emptyList(),
        mode: NanoMode,
        s: Settings,
        label: String,
        resumeFrom: AgentCheckpoint?,
        saveCheckpoint: Boolean,
        onUpdate: (LiveReply) -> Unit,
        onPersist: suspend (entity: MessageEntity?, status: String, rawText: String) -> Unit,
    ): AgentRunOutcome? {
        val startedAt = System.currentTimeMillis()
        val activeSandbox = codeSandbox.takeIf { s.codeExecutionEnabled }
        val orchestrator = AgentOrchestrator(
            llm = NanoAgentLlm(engine, s.preferPreview),
            sandbox = activeSandbox,
            config = OrchestratorConfig(
                mode = mode,
                maxInferenceCalls = s.agentMaxCalls,
                sandboxTimeoutMs = s.agentSandboxTimeoutSec * 1_000L,
            ),
            miniAppVerifier = miniAppVerifier,
        )
        var latestUpdate: AgentLiveUpdate? = null
        var outcome: AgentRunOutcome? = null
        var status = MessageEntity.STATUS_DONE
        var error: String? = null
        try {
            val res = orchestrator.run(
                userGoal = userGoal,
                conversationId = conversationId,
                backgroundContext = backgroundContext,
                initialFiles = initialFiles,
                userImages = userImages,
                resumeFrom = resumeFrom,
                userStylePrompt = userStylePrompt,
                onSaveCheckpoint = if (saveCheckpoint) {
                    { cp -> withContext(Dispatchers.IO) { agentCheckpoints?.save(cp) } }
                } else {
                    null
                },
                onUpdate = { update ->
                    latestUpdate = update
                    onUpdate(
                        LiveReply(
                            conversationId = conversationId,
                            text = update.streamedText,
                            thoughts = update.thoughts,
                            label = label,
                            startedAt = startedAt,
                            activity = update.progress.phase,
                            actionCards = update.actionCards,
                            agentProgress = update.progress,
                        ),
                    )
                },
            )
            outcome = res
            if (!res.completed) {
                status = MessageEntity.STATUS_STOPPED
                if (saveCheckpoint && res.checkpoint != null) {
                    withContext(Dispatchers.IO) { agentCheckpoints?.save(res.checkpoint) }
                }
            } else if (saveCheckpoint) {
                withContext(Dispatchers.IO) { agentCheckpoints?.delete(conversationId) }
            }
        } catch (e: CancellationException) {
            status = MessageEntity.STATUS_STOPPED
            throw e
        } catch (e: Exception) {
            status = MessageEntity.STATUS_ERROR
            error = e.message ?: e.javaClass.simpleName
        } finally {
            withContext(NonCancellable) {
                val res = outcome
                val finalText = res?.finalText?.trim() ?: latestUpdate?.streamedText?.trim().orEmpty()
                val finalThoughts = res?.thoughts?.trim() ?: latestUpdate?.thoughts?.trim().orEmpty()
                val finalCards = res?.actionCards ?: latestUpdate?.actionCards.orEmpty()
                val entity = if (
                    finalText.isNotEmpty() ||
                    finalThoughts.isNotEmpty() ||
                    finalCards.isNotEmpty() ||
                    status == MessageEntity.STATUS_ERROR
                ) {
                    MessageEntity(
                        conversationId = conversationId,
                        role = MessageEntity.ROLE_MODEL,
                        text = finalText,
                        thoughts = finalThoughts.ifEmpty { null },
                        status = status,
                        error = error,
                        modelLabel = label,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                        actionCards = ActionCardsJson.encode(finalCards),
                    )
                } else {
                    null
                }
                onPersist(entity, status, finalText)
            }
        }
        return outcome
    }

    private suspend fun buildAgentInputs(
        messages: List<MessageWithAttachments>,
        backgroundContextPrompt: String?,
        userStylePrompt: String?,
        projectImages: List<ProjectSourceEntity>,
    ): AgentTurnInputs = withContext(Dispatchers.IO) {
        val resolve: (String) -> String? = { storedPath ->
            val resolved = AttachmentStore.resolvePath(context, storedPath)
            resolved.takeIf { File(it).exists() }
        }
        extractAgentInputs(
            messages = messages,
            backgroundContextPrompt = backgroundContextPrompt,
            userStylePrompt = userStylePrompt,
            projectImages = projectImages,
            resolveExistingImage = resolve,
        )
    }

    private suspend fun streamTurn(
        conversationId: Long,
        history: List<Turn>,
        options: GenerationOptions,
        preferPreview: Boolean,
        tools: ToolRegistry?,
        label: String,
        onUpdate: (LiveReply) -> Unit,
        onFinish: suspend (entity: MessageEntity?, status: String, rawText: String) -> Unit,
    ) {
        val startedAt = System.currentTimeMillis()
        var text = ""
        var thoughts = ""
        var query: String? = null
        var sources = emptyList<WebSource>()
        var actionCards = emptyList<ActionCard>()
        var status = MessageEntity.STATUS_DONE
        var error: String? = null
        try {
            engine.stream(
                history = history,
                options = options,
                preferPreview = preferPreview,
                tools = tools,
            ).collect { snap ->
                text = snap.text
                thoughts = snap.thoughts
                query = snap.searchQuery
                sources = snap.sources
                actionCards = snap.actionCards
                onUpdate(LiveReply(conversationId, text, thoughts, label, startedAt, snap.activity, query, sources, actionCards))
            }
        } catch (e: CancellationException) {
            status = MessageEntity.STATUS_STOPPED
            throw e
        } catch (e: Exception) {
            status = MessageEntity.STATUS_ERROR
            error = e.message ?: e.javaClass.simpleName
        } finally {
            withContext(NonCancellable) {
                val entity = if (
                    text.isNotEmpty() ||
                    thoughts.isNotEmpty() ||
                    actionCards.isNotEmpty() ||
                    status == MessageEntity.STATUS_ERROR
                ) {
                    MessageEntity(
                        conversationId = conversationId,
                        role = MessageEntity.ROLE_MODEL,
                        text = text.trim(),
                        thoughts = thoughts.trim().ifEmpty { null },
                        status = status,
                        error = error,
                        modelLabel = label,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                        sources = SourcesJson.encode(sources),
                        searchQuery = query,
                        actionCards = ActionCardsJson.encode(actionCards),
                    )
                } else {
                    null
                }
                onFinish(entity, status, text)
            }
        }
    }

    private suspend fun expandSystemPrompt(template: String?): String? {
        val nonBlank = template?.takeIf { it.isNotBlank() } ?: return null
        val clipboardText = if (PromptTemplates.hasClipboardPlaceholder(nonBlank)) {
            withContext(Dispatchers.Main.immediate) {
                runCatching {
                    val manager = context.getSystemService(ClipboardManager::class.java)
                    val item = manager?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
                    item?.coerceToText(context)?.toString()?.takeIf { it.isNotBlank() }
                }.getOrNull()
            }
        } else {
            null
        }
        return PromptTemplates.expand(nonBlank) { clipboardText }.takeIf { it.isNotBlank() }
    }

    private fun buildOutputScraper(mode: NanoMode, preferPreview: Boolean): OutputScraper =
        OutputScraper { scraperSystemPrompt, scraperUserPrompt ->
            var text = ""
            engine.stream(
                history = listOf(Turn(Role.USER, scraperUserPrompt)),
                options = GenerationOptions(
                    mode = mode,
                    thinking = false,
                    systemPrompt = scraperSystemPrompt,
                    temperature = 0.1f,
                    maxOutputTokens = 320,
                    sessionId = null,
                ),
                preferPreview = preferPreview,
                search = null,
                tools = null,
            ).collect { snap ->
                text = snap.text
            }
            text
        }

    private fun buildReplyLabel(
        mode: NanoMode,
        thinking: Boolean,
        webSearch: Boolean,
        s: Settings,
        agent: Boolean = false,
    ): String =
        mode.label +
            (if (agent) " · agent" else "") +
            (if (thinking && !agent) " · thinking" else "") +
            (if (webSearch && !agent && s.braveApiKey.isNotBlank()) " · web" else "") +
            (if (!agent && s.offlineWikiEnabled && wiki?.isAvailable == true) " · wiki" else "")

    /**
     * Turns saved messages into prompt turns: document text is inlined, and images are attached
     * only for the newest [MAX_IMAGES_PER_REQUEST] so the request stays small.
     */
    private suspend fun buildHistory(
        messages: List<MessageWithAttachments>,
        mode: NanoMode,
        projectImageSources: List<ProjectSourceEntity> = emptyList(),
    ): List<Turn> =
        withContext(Dispatchers.IO) {
            val resolve: (String) -> String? = { storedPath ->
                val resolved = AttachmentStore.resolvePath(context, storedPath)
                resolved.takeIf { File(it).exists() }
            }
            val resolvedProjectImages = projectImageSources.mapNotNull { src ->
                val path = src.path?.takeIf { it.isNotBlank() }?.let(resolve) ?: return@mapNotNull null
                src.title to path
            }
            buildPromptHistory(messages, mode, resolve, resolvedProjectImages)
        }

    companion object {
        private const val NOTEBOOK_RETRIEVAL_TIMEOUT_MS = 2_500L
    }
}

internal fun buildToolRegistry(
    s: Settings,
    webSearchEnabled: Boolean,
    wiki: WikiSearchEngine? = null,
    mode: NanoMode = NanoMode.FULL,
    codeSandbox: CodeSandbox? = null,
    outputScraper: OutputScraper? = null,
): ToolRegistry? {
    val tools = buildList<NanoTool> {
        if (s.localToolsEnabled) {
            add(DateTimeTool())
            add(CalculatorTool())
            add(UnitConverterTool())
        }
        if (s.offlineWikiEnabled && wiki != null && wiki.isAvailable) {
            add(WikiSearchTool(wiki))
            add(
                WikiReadArticleTool(
                    wiki = wiki,
                    maxChars = if (mode == NanoMode.FAST) WikiReadArticleTool.FAST_MAX_CHARS else WikiReadArticleTool.FULL_MAX_CHARS,
                ),
            )
        }
        if (webSearchEnabled && s.braveApiKey.isNotBlank()) {
            add(WebSearchTool(BraveSearch(s.braveApiKey)))
        }
        if (webSearchEnabled && s.urlFetchEnabled) {
            add(FetchUrlTool())
        }
        if (s.deviceActionsEnabled) {
            addAll(AndroidIntentTools.all())
        }
    }
    return ToolRegistry(tools).takeUnless { it.isEmpty }
}

internal fun buildPromptHistory(
    messages: List<MessageWithAttachments>,
    mode: NanoMode,
    resolveExistingImage: (String) -> String?,
    projectImages: List<Pair<String, String>> = emptyList(),
): List<Turn> {
    val usable = messages.filter {
        it.message.status != MessageEntity.STATUS_ERROR && (it.message.text.isNotBlank() || it.attachments.isNotEmpty())
    }
    val docBudget = PromptFormat.documentCharBudget(mode.historyCap)
    var imagesLeft = MAX_IMAGES_PER_REQUEST
    val turns = ArrayDeque<Turn>()
    for (m in usable.asReversed()) {
        if (!m.message.isUser) {
            turns.addFirst(Turn(Role.MODEL, m.message.text))
            continue
        }
        val images = m.attachments.mapNotNull { att ->
            if (att.isImage && att.path != null) resolveExistingImage(att.path) else null
        }
        val keep = images.take(imagesLeft)
        imagesLeft -= keep.size
        val docs = m.attachments.filter { !it.isImage }.map { PromptFormat.Document(it.name, it.text.orEmpty(), it.truncated) }
        var text = PromptFormat.withDocuments(m.message.text, docs, docBudget)
        if (m.message.text.isBlank() && docs.isEmpty() && keep.isNotEmpty()) text = "Describe the attached image."
        if (keep.size < images.size) text += "\n[${images.size - keep.size} earlier image(s) omitted]"
        turns.addFirst(Turn(Role.USER, text, keep))
    }
    val result = turns.toMutableList()
    if (projectImages.isNotEmpty() && imagesLeft > 0) {
        val firstUserIdx = result.indexOfFirst { it.role == Role.USER }
        if (firstUserIdx >= 0) {
            val attached = projectImages.take(imagesLeft)
            val labels = attached.joinToString(", ") { "\"${it.first}\"" }
            val firstTurn = result[firstUserIdx]
            val prefix = "[Notebook image sources attached: $labels]\n"
            result[firstUserIdx] = firstTurn.copy(
                text = prefix + firstTurn.text,
                images = attached.map { it.second } + firstTurn.images,
            )
        }
    }
    return result
}

internal fun resolveSystemPrompt(presetPrompt: String?, globalPrompt: String): String? =
    presetPrompt?.takeIf { it.isNotBlank() } ?: globalPrompt.takeIf { it.isNotBlank() }

/**
 * Collects the newest workspace files (mini-app HTML and saved agent artifacts) from prior model
 * turns so follow-up agent runs can inspect or repair existing files without re-attaching them.
 */
internal fun seedPriorWorkspaceFiles(
    priorMessages: List<MessageWithAttachments>,
    maxFiles: Int = 8,
): Map<String, String> {
    if (maxFiles <= 0 || priorMessages.isEmpty()) return emptyMap()
    val seeded = LinkedHashMap<String, String>()
    for (m in priorMessages.takeLast(8).asReversed()) {
        if (m.message.isUser || m.message.actionCards.isNullOrBlank()) continue
        val cards = ActionCardsJson.decode(m.message.actionCards)
        for (card in cards) {
            if (seeded.size >= maxFiles) return seeded
            when (card.kind) {
                ActionCardKind.MINI_APP -> {
                    val html = card.params["html"].orEmpty()
                    if (html.isNotBlank()) {
                        val rawName = card.params["filename"]
                            ?.takeIf { it.isNotBlank() && AgentWorkspace.isSafeFilename(it) }
                            ?: MiniAppHtml.DEFAULT_FILENAME
                        if (rawName !in seeded) {
                            seeded[rawName] = PromptFormat.clamp(html, AgentWorkspace.MAX_FILE_CHARS).first
                        }
                    }
                }
                ActionCardKind.AGENT_TRACE -> {
                    val filesJson = card.params["files_json"]?.takeIf { it.isNotBlank() } ?: continue
                    runCatching {
                        val obj = JSONObject(filesJson)
                        val keys = obj.keys()
                        while (keys.hasNext() && seeded.size < maxFiles) {
                            val name = keys.next()
                            if (name.isBlank() || !AgentWorkspace.isSafeFilename(name)) continue
                            if (name in seeded || obj.isNull(name)) continue
                            val content = obj.optString(name, "")
                            if (content.isNotBlank()) {
                                seeded[name] = PromptFormat.clamp(content, AgentWorkspace.MAX_FILE_CHARS).first
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
    }
    return seeded
}

internal data class AgentTurnInputs(
    val goal: String,
    val backgroundContext: String?,
    val userStylePrompt: String?,
    val initialFiles: Map<String, String>,
    val userImages: List<String> = emptyList(),
)

internal fun extractAgentInputs(
    messages: List<MessageWithAttachments>,
    backgroundContextPrompt: String?,
    userStylePrompt: String?,
    projectImages: List<ProjectSourceEntity>,
    resolveExistingImage: (String) -> String?,
): AgentTurnInputs {
    val cleanStyle = userStylePrompt?.trim()?.takeIf { it.isNotEmpty() }
    val lastUserIdx = messages.indexOfLast { it.message.isUser }
    if (lastUserIdx < 0) return AgentTurnInputs("", backgroundContextPrompt, cleanStyle, emptyMap())
    val lastUser = messages[lastUserIdx]
    val priorMessages = if (lastUserIdx > 0) messages.subList(0, lastUserIdx) else emptyList()
    val workspaceFiles = LinkedHashMap(seedPriorWorkspaceFiles(priorMessages))
    val resolvedImages = mutableListOf<String>()
    for (att in lastUser.attachments) {
        if (att.isImage) {
            val resolved = att.path?.takeIf { it.isNotBlank() }?.let(resolveExistingImage)
            if (resolved != null && resolvedImages.size < MAX_IMAGES_PER_REQUEST) {
                resolvedImages += resolved
            }
        } else if (AgentWorkspace.isSafeFilename(att.name)) {
            val body = att.text.orEmpty()
            if (body.isNotEmpty() && (att.name in workspaceFiles || workspaceFiles.size < AgentWorkspace.MAX_FILES)) {
                workspaceFiles[att.name] = PromptFormat.clamp(body, AgentWorkspace.MAX_FILE_CHARS).first
            }
        }
    }
    val goalText = lastUser.message.text.trim().ifEmpty {
        when {
            resolvedImages.isNotEmpty() && workspaceFiles.isNotEmpty() ->
                "Analyze the attached image(s) and workspace files."
            resolvedImages.isNotEmpty() ->
                "Analyze the attached image(s) and address what they show."
            workspaceFiles.isNotEmpty() ->
                "Analyze and process the attached workspace files."
            else -> ""
        }
    }
    val bg = buildString {
        if (!backgroundContextPrompt.isNullOrBlank()) {
            append(backgroundContextPrompt.trim())
        }
        if (priorMessages.isNotEmpty()) {
            if (isNotEmpty()) append("\n\n")
            append("Recent Conversation Context:\n")
            for (m in priorMessages.takeLast(6)) {
                val who = if (m.message.isUser) "User" else "Assistant"
                val snippet = m.message.text.trim()
                val priorImgs = m.attachments.count { it.isImage }
                if (snippet.isNotEmpty() || priorImgs > 0) {
                    append(who).append(": ")
                    if (snippet.isNotEmpty()) append(PromptFormat.clamp(snippet, 400).first)
                    if (priorImgs > 0) {
                        if (snippet.isNotEmpty()) append(' ')
                        append("[$priorImgs attached image(s)]")
                    }
                    append('\n')
                }
            }
        }
        if (projectImages.isNotEmpty()) {
            append("\nNotebook also contains ${projectImages.size} image source(s).")
        }
    }.trim().takeIf { it.isNotEmpty() }
    return AgentTurnInputs(goalText, bg, cleanStyle, workspaceFiles, resolvedImages)
}
