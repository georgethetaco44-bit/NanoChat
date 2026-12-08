package dev.nanochat.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.nanochat.AppContainer
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.MAX_IMAGES_PER_REQUEST
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.tools.ActionCardLauncher
import dev.nanochat.ai.tools.WebPageFetcher
import dev.nanochat.ai.wiki.WikiArticlePage
import dev.nanochat.ai.wiki.WikiStatus
import dev.nanochat.chat.LiveReply
import dev.nanochat.container
import dev.nanochat.data.ActionCardsJson
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.data.SourcesJson
import dev.nanochat.settings.BUILT_IN_PRESETS
import dev.nanochat.settings.PromptPreset
import dev.nanochat.settings.Settings
import dev.nanochat.ui.MainActivity
import dev.nanochat.ui.chat.partitionPendingAttachments
import dev.nanochat.ui.common.MicButton
import dev.nanochat.ui.common.MiniAppDialog
import dev.nanochat.ui.common.ModelControls
import dev.nanochat.ui.common.ModelReply
import dev.nanochat.ui.common.ModelStatusBanner
import dev.nanochat.ui.common.ModelStatusController
import dev.nanochat.ui.common.ModelUi
import dev.nanochat.ui.common.PendingAttachments
import dev.nanochat.ui.common.SvgChartDialog
import dev.nanochat.ui.common.UserBubble
import dev.nanochat.ui.common.WikiArticleDialog
import dev.nanochat.ui.common.extractWikipediaTitleFromUrl
import dev.nanochat.ui.common.rememberChatAutoScrollState
import dev.nanochat.ui.theme.NanoChatTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Floating quick-ask panel launched from the widget, Quick Settings tile, Android Share Sheet
 * (`ACTION_SEND`), or text selection toolbar (`ACTION_PROCESS_TEXT`).
 *
 * Being a foreground activity is what lets AICore run inference (it blocks background use).
 */
class QuickAskActivity : ComponentActivity() {
    private val launchEvent = MutableStateFlow(LaunchRequest(0, QuickAskPayload()))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            launchEvent.value = LaunchRequest(1, QuickAskIntents.parse(intent))
        }
        val app = container
        setContent {
            val launch by launchEvent.collectAsStateWithLifecycle()
            NanoChatTheme {
                QuickAsk(
                    vm = viewModel { QuickAskViewModel(app, createSavedStateHandle()) },
                    launch = launch,
                    onClose = {
                        app.voiceOutput.stop()
                        finish()
                    },
                    onOpenInApp = { id ->
                        app.voiceOutput.stop()
                        startActivity(MainActivity.openConversation(this, id))
                        finish()
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextSeq = maxOf(launchEvent.value.seq, 1) + 1
        launchEvent.value = LaunchRequest(nextSeq, QuickAskIntents.parse(intent))
    }

    companion object {
        const val ACTION_QUICK_ASK = "dev.nanochat.action.QUICK_ASK"
        const val ACTION_QUICK_ASK_VOICE = "dev.nanochat.action.QUICK_ASK_VOICE"

        fun launchIntent(context: Context, voice: Boolean = false): Intent =
            Intent(context, QuickAskActivity::class.java)
                .setAction(if (voice) ACTION_QUICK_ASK_VOICE else ACTION_QUICK_ASK)
                .putExtra(EXTRA_VOICE, voice)
    }
}

private data class LaunchRequest(val seq: Int, val payload: QuickAskPayload)

const val EXTRA_VOICE = "autostart_voice"

@OptIn(ExperimentalCoroutinesApi::class)
class QuickAskViewModel(
    private val c: AppContainer,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    val conversationId = MutableStateFlow(savedState.get<Long>(KEY_CONVERSATION_ID) ?: 0L)
    val presetId = MutableStateFlow<String?>(savedState.get<String>(KEY_PRESET_ID))
    val sharedContext: StateFlow<String?> = savedState.getStateFlow(KEY_SHARED_CONTEXT, null)
    val settings = c.settings.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Settings())
    val wikiStatus: StateFlow<WikiStatus> = c.wiki.status
    val presets = c.presets.presets.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BUILT_IN_PRESETS)
    val activePreset = combine(presetId, presets) { id, list ->
        id?.let { target -> list.firstOrNull { it.id == target } }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val messages = conversationId
        .flatMapLatest { if (it == 0L) flowOf(emptyList()) else c.repo.messages(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList<MessageWithAttachments>())
    val live = MutableStateFlow<LiveReply?>(null)
    val generating = MutableStateFlow(false)
    val model = ModelStatusController(c.engine, c.settings, viewModelScope)

    private val _pending = MutableStateFlow<List<AttachmentEntity>>(emptyList())
    val pending: StateFlow<List<AttachmentEntity>> = _pending.asStateFlow()

    private val importCount = MutableStateFlow(0)
    val importing: StateFlow<Boolean> = importCount
        .map { it > 0 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private var job: Job? = null

    init {
        viewModelScope.launch {
            var last: NanoMode? = null
            c.settings.settings.collect { if (it.defaultMode != last) { last = it.defaultMode; model.check(it.defaultMode) } }
        }
    }

    fun setSharedContext(text: String?) {
        savedState[KEY_SHARED_CONTEXT] = text?.trim()?.ifEmpty { null }
    }

    fun clearSharedContext() {
        savedState[KEY_SHARED_CONTEXT] = null
    }

    fun importSharedUri(uri: Uri) {
        viewModelScope.launch {
            importCount.update { it + 1 }
            try {
                val budget = PromptFormat.documentCharBudget(settings.value.defaultMode.historyCap)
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.tryEmit(e.message ?: "Couldn't attach that shared file.")
            } finally {
                importCount.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }

    fun removeAttachment(a: AttachmentEntity) {
        _pending.update { it - a }
        c.scope.launch { c.attachments.delete(listOf(a)) }
    }

    fun clearPendingAttachments() {
        val removed = _pending.getAndUpdate { emptyList() }
        if (removed.isNotEmpty()) {
            c.scope.launch { c.attachments.delete(removed) }
        }
    }

    fun send(text: String) {
        if (generating.value) return
        val prompt = QuickAskIntents.buildPrompt(text, sharedContext.value)
        if (prompt.isEmpty() && _pending.value.isEmpty()) return
        val attachments = _pending.getAndUpdate { emptyList() }
        if (prompt.isEmpty() && attachments.isEmpty()) return
        clearSharedContext()
        generating.value = true
        job = viewModelScope.launch {
            var persisted = false
            try {
                var id = conversationId.value
                if (id == 0L) {
                    val s = c.settings.current()
                    val titleSeed = prompt.ifEmpty { attachments.first().name }
                    id = c.repo.create(
                        titleSeed,
                        s.defaultMode,
                        s.defaultThinking,
                        s.defaultWebSearch,
                        presetId = presetId.value,
                    )
                    savedState[KEY_CONVERSATION_ID] = id
                    conversationId.value = id
                }
                c.generator.send(
                    conversationId = id,
                    userText = prompt,
                    attachments = attachments,
                    onUserMessageSaved = { persisted = true },
                ) { live.value = it }
            } finally {
                if (!persisted && attachments.isNotEmpty()) {
                    c.scope.launch { c.attachments.delete(attachments) }
                }
                live.value = null
                generating.value = false
            }
        }
    }

    fun reset() {
        if (generating.value) return
        savedState[KEY_CONVERSATION_ID] = 0L
        conversationId.value = 0L
        savedState[KEY_PRESET_ID] = null
        presetId.value = null
        clearPendingAttachments()
        clearSharedContext()
    }

    override fun onCleared() {
        val leftover = _pending.getAndUpdate { emptyList() }
        if (leftover.isNotEmpty()) {
            c.scope.launch { c.attachments.delete(leftover) }
        }
    }

    fun stop() { job?.cancel() }

    val voice get() = c.voice
    val voiceOutput get() = c.voiceOutput

    fun setOptions(mode: NanoMode, thinking: Boolean, web: Boolean) = viewModelScope.launch {
        c.settings.setDefaultMode(mode)
        c.settings.setDefaultThinking(thinking)
        c.settings.setDefaultWebSearch(web)
        conversationId.value.takeIf { it != 0L }?.let { c.repo.setOptions(it, mode, thinking, web) }
        NanoWidget.refresh(c.appContext)
    }

    fun setOfflineWikiEnabled(on: Boolean) = viewModelScope.launch {
        c.settings.setOfflineWikiEnabled(on)
    }

    suspend fun readOfflineWikiArticle(
        title: String,
        section: String? = null,
        offsetChars: Int = 0,
    ): WikiArticlePage? = c.wiki.readArticle(title, section, offsetChars, maxChars = 12_000)

    fun selectPreset(preset: PromptPreset?) {
        savedState[KEY_PRESET_ID] = preset?.id
        presetId.value = preset?.id
        if (preset != null) {
            val s = settings.value
            val nextMode = preset.defaultMode ?: s.defaultMode
            val nextThinking = preset.defaultThinking ?: s.defaultThinking
            val nextWeb = when (preset.defaultWebSearch) {
                true -> s.braveApiKey.isNotBlank()
                false -> false
                null -> s.defaultWebSearch
            }
            if (nextMode != s.defaultMode || nextThinking != s.defaultThinking || nextWeb != s.defaultWebSearch) {
                setOptions(nextMode, nextThinking, nextWeb)
            }
        }
        val id = conversationId.value
        if (id != 0L) {
            viewModelScope.launch { c.repo.setPreset(id, preset?.id) }
        }
    }

    fun download(mode: NanoMode) = model.download(mode)
    fun recheck() = model.check(settings.value.defaultMode, refresh = true)

    companion object {
        private const val KEY_CONVERSATION_ID = "conversation_id"
        private const val KEY_PRESET_ID = "preset_id"
        private const val KEY_SHARED_CONTEXT = "shared_context"
    }
}

@Composable
private fun QuickAsk(vm: QuickAskViewModel, launch: LaunchRequest, onClose: () -> Unit, onOpenInApp: (Long) -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val wikiStatus by vm.wikiStatus.collectAsStateWithLifecycle()
    val presets by vm.presets.collectAsStateWithLifecycle()
    val activePreset by vm.activePreset.collectAsStateWithLifecycle()
    val messages by vm.messages.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val generating by vm.generating.collectAsStateWithLifecycle()
    val model by vm.model.state.collectAsStateWithLifecycle()
    val conversationId by vm.conversationId.collectAsStateWithLifecycle()
    val sharedContext by vm.sharedContext.collectAsStateWithLifecycle()
    val pending by vm.pending.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val speakingMessageId by vm.voiceOutput.speakingMessageId.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var input by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var fetchingUrl by remember { mutableStateOf(false) }
    var fetchJob by remember { mutableStateOf<Job?>(null) }
    var lastHandledSeq by rememberSaveable { mutableIntStateOf(0) }
    var openWikiArticle by remember { mutableStateOf<Pair<String, String>?>(null) }
    var openMiniApp by remember { mutableStateOf<ActionCard?>(null) }
    var openSvgChart by remember { mutableStateOf<ActionCard?>(null) }
    val sharedUrl = remember(sharedContext) { WebPageFetcher.extractFirstHttpUrl(sharedContext) }
    val focus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val itemCount = messages.size + if (generating) 1 else 0
    val autoScroll = rememberChatAutoScrollState(
        listState = listState,
        itemCount = itemCount,
        generating = generating,
    )
    val keyboard = LocalSoftwareKeyboardController.current

    val stopAndClose = {
        fetchJob?.cancel()
        vm.voiceOutput.stop()
        onClose()
    }
    val stopAndOpenInApp: (Long) -> Unit = { id ->
        fetchJob?.cancel()
        vm.voiceOutput.stop()
        onOpenInApp(id)
    }
    val launchAction: (ActionCard) -> Unit = { card ->
        if (!ActionCardLauncher.launch(context, card)) {
            error = "No app found to handle that action."
        }
    }
    val onOpenSource: (WebSource) -> Unit = { source ->
        val wikiTitle = if (wikiStatus is WikiStatus.Ready) extractWikipediaTitleFromUrl(source.url) else null
        if (wikiTitle != null) {
            openWikiArticle = wikiTitle to source.url
        } else {
            runCatching { uriHandler.openUri(source.url) }
        }
    }

    DisposableEffect(vm) {
        onDispose {
            fetchJob?.cancel()
            vm.voiceOutput.stop()
        }
    }

    LaunchedEffect(vm) {
        vm.notices.collect { error = it }
    }

    LaunchedEffect(launch.seq) {
        if (launch.seq == 0 || launch.seq == lastHandledSeq) return@LaunchedEffect
        val isNewIntent = launch.seq > 1
        lastHandledSeq = launch.seq
        if (isNewIntent && !vm.generating.value) {
            fetchJob?.cancel()
            fetchingUrl = false
            vm.voiceOutput.stop()
            vm.reset()
            input = ""
        }
        error = null
        val payload = launch.payload
        val formattedContext = QuickAskIntents.formatSharedContext(payload.sharedText, payload.sharedSubject)
        if (formattedContext != null) {
            vm.setSharedContext(formattedContext)
        }
        payload.streamUri?.let { uri ->
            vm.importSharedUri(uri)
        }
        if (payload.autoVoice) keyboard?.hide() else focus.requestFocus()
    }

    val hasSendableInput = input.isNotBlank() || !sharedContext.isNullOrBlank() || pending.isNotEmpty()
    val canSend = model is ModelUi.Ready && !importing && !fetchingUrl && hasSendableInput

    val send = {
        if (canSend) {
            error = null
            vm.send(input)
            input = ""
            keyboard?.hide()
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = stopAndClose),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier.statusBarsPadding().navigationBarsPadding().imePadding().padding(12.dp).fillMaxWidth()
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
            shape = RoundedCornerShape(28.dp),
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Ask Nano", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    if (conversationId != 0L) {
                        TextButton(onClick = { stopAndOpenInApp(conversationId) }, enabled = !generating) {
                            Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, Modifier.padding(end = 6.dp))
                            Text("Open in app")
                        }
                    }
                    IconButton(onClick = stopAndClose) { Icon(Icons.Outlined.Close, "Close") }
                }
                val ready = (model as? ModelUi.Ready)?.info
                ModelControls(
                    mode = settings.defaultMode,
                    thinking = settings.defaultThinking,
                    thinkingAvailable = ready?.thinkingAvailable,
                    enabled = !generating,
                    onModeChange = { vm.setOptions(it, settings.defaultThinking, settings.defaultWebSearch) },
                    onThinkingChange = { vm.setOptions(settings.defaultMode, it, settings.defaultWebSearch) },
                    web = settings.defaultWebSearch,
                    webAvailable = settings.braveApiKey.isNotBlank() && ready?.functionCallingAvailable != false,
                    webDisabledLabel = if (settings.braveApiKey.isBlank()) "Web (no key)" else "Web (unsupported)",
                    onWebChange = { vm.setOptions(settings.defaultMode, settings.defaultThinking, it) },
                    wiki = settings.offlineWikiEnabled,
                    wikiAvailable = (wikiStatus is WikiStatus.Ready && ready?.functionCallingAvailable != false).takeIf { wikiStatus is WikiStatus.Ready },
                    onWikiChange = vm::setOfflineWikiEnabled,
                    presets = presets,
                    activePreset = activePreset,
                    onPresetChange = vm::selectPreset,
                )
                ModelStatusBanner(model, onDownload = vm::download, onRetry = vm::recheck)
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (itemCount > 0) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .heightIn(max = 420.dp)
                            .nestedScroll(autoScroll.nestedScrollConnection),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(messages, key = { it.message.id }) { mw ->
                            val m = mw.message
                            if (m.isUser) UserBubble(m.text, attachments = mw.attachments)
                            else {
                                val sources = remember(m.sources) { SourcesJson.decode(m.sources) }
                                val actionCards = remember(m.actionCards) { ActionCardsJson.decode(m.actionCards) }
                                ModelReply(
                                    m.text,
                                    m.thoughts,
                                    m.modelLabel,
                                    m.elapsedMs,
                                    m.status,
                                    m.error,
                                    streaming = false,
                                    onRetry = null,
                                    searchQuery = m.searchQuery,
                                    sources = sources,
                                    actionCards = actionCards,
                                    onLaunchAction = launchAction,
                                    speaking = speakingMessageId == m.id,
                                    onToggleSpeak = {
                                        scope.launch {
                                            if (speakingMessageId == m.id) {
                                                vm.voiceOutput.stop()
                                            } else {
                                                vm.voiceOutput.speak(
                                                    m.text,
                                                    messageId = m.id,
                                                    rate = settings.ttsRate,
                                                    voiceName = settings.ttsVoiceName,
                                                )
                                            }
                                        }
                                    },
                                    onOpenSource = onOpenSource,
                                    onOpenMiniApp = { openMiniApp = it },
                                    autoRunMiniAppsInline = false,
                                    onOpenSvgChart = { openSvgChart = it },
                                )
                            }
                        }
                        if (generating) item(key = "live") {
                            ModelReply(
                                live?.text.orEmpty(), live?.thoughts, null, null,
                                MessageEntity.STATUS_DONE, null, streaming = true, onRetry = null,
                                activity = live?.activity, searchQuery = live?.searchQuery, sources = live?.sources.orEmpty(),
                                actionCards = live?.actionCards.orEmpty(), onLaunchAction = launchAction,
                                onOpenSource = onOpenSource,
                                onOpenMiniApp = { openMiniApp = it },
                                autoRunMiniAppsInline = false,
                                onOpenSvgChart = { openSvgChart = it },
                            )
                        }
                    }
                }
                sharedContext?.let { contextText ->
                    SharedContextCard(
                        text = contextText,
                        source = launch.payload.source,
                        onDismiss = {
                            fetchJob?.cancel()
                            fetchingUrl = false
                            vm.clearSharedContext()
                        },
                    )
                }
                if (importing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            "Importing attachment…",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                PendingAttachments(pending, onRemove = vm::removeAttachment)
                if (sharedUrl != null && !generating && conversationId == 0L) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SuggestionChip(
                            onClick = {
                                if (fetchingUrl || generating) return@SuggestionChip
                                error = null
                                input = ""
                                keyboard?.hide()
                                fetchJob?.cancel()
                                fetchJob = scope.launch {
                                    fetchingUrl = true
                                    try {
                                        val page = WebPageFetcher.fetch(sharedUrl)
                                        vm.setSharedContext(
                                            QuickAskIntents.formatFetchedPageContext(
                                                page.title,
                                                page.url,
                                                page.content,
                                            ),
                                        )
                                        vm.send(QuickAskIntents.SUMMARIZE_WEBPAGE_PROMPT)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = e.message ?: "Couldn't fetch that webpage."
                                    } finally {
                                        fetchingUrl = false
                                        fetchJob = null
                                    }
                                }
                            },
                            enabled = model is ModelUi.Ready && !importing && !fetchingUrl,
                            icon = {
                                if (fetchingUrl) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Outlined.Language, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                            },
                            label = { Text(if (fetchingUrl) "Fetching webpage…" else "Fetch & summarize") },
                        )
                    }
                }
                if ((sharedContext != null || pending.isNotEmpty()) && !generating && conversationId == 0L) {
                    QuickActionChipsRow(
                        enabled = model is ModelUi.Ready && !importing && !fetchingUrl,
                        onAction = { action ->
                            error = null
                            input = ""
                            vm.send(action.instruction)
                            keyboard?.hide()
                        },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it; error = null },
                        placeholder = {
                            val hint = when {
                                conversationId != 0L -> "Follow up…"
                                sharedContext != null || pending.isNotEmpty() -> "Add an instruction (or tap a chip)…"
                                else -> "Ask anything…"
                            }
                            Text(hint)
                        },
                        modifier = Modifier.weight(1f).focusRequester(focus),
                        shape = RoundedCornerShape(24.dp),
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        trailingIcon = {
                            MicButton(
                                vm.voice,
                                input,
                                { input = it; error = null },
                                { error = it },
                                enabled = !generating,
                                autoStart = launch.payload.autoVoice && launch.seq > 0,
                                autoStartTrigger = launch.seq,
                                localeTag = settings.speechLocaleTag,
                            )
                        },
                    )
                    Box(Modifier.padding(start = 8.dp)) {
                        if (generating) FilledIconButton(onClick = vm::stop) { Icon(Icons.Outlined.Stop, "Stop") }
                        else FilledIconButton(onClick = send, enabled = canSend) {
                            Icon(Icons.AutoMirrored.Outlined.Send, "Send")
                        }
                    }
                }
            }
        }
    }

    openWikiArticle?.let { (articleTitle, articleUrl) ->
        WikiArticleDialog(
            title = articleTitle,
            url = articleUrl,
            onLoadArticle = vm::readOfflineWikiArticle,
            onDismiss = { openWikiArticle = null },
        )
    }

    openMiniApp?.let { card ->
        MiniAppDialog(
            card = card,
            onDismiss = { openMiniApp = null },
        )
    }

    openSvgChart?.let { card ->
        SvgChartDialog(
            card = card,
            onDismiss = { openSvgChart = null },
        )
    }
}

@Composable
private fun SharedContextCard(
    text: String,
    source: QuickAskSource,
    onDismiss: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (source == QuickAskSource.PROCESS_TEXT) "Selected text" else "Shared text",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp)) {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = "Remove shared text",
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun QuickActionChipsRow(
    enabled: Boolean,
    onAction: (QuickAction) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        QuickAction.entries.forEach { action ->
            SuggestionChip(
                onClick = { onAction(action) },
                enabled = enabled,
                label = { Text(action.label) },
            )
        }
    }
}
