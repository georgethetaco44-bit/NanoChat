package dev.nanochat.ui.chat

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ContextUsage
import dev.nanochat.ai.MAX_IMAGES_PER_REQUEST
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.NotebookContext
import dev.nanochat.ai.VoiceInput
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.formatTokenCount
import dev.nanochat.ai.tools.ActionCardLauncher
import dev.nanochat.ai.wiki.WikiStatus
import dev.nanochat.data.ActionCardsJson
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.SourcesJson
import dev.nanochat.ui.common.MicButton
import dev.nanochat.ui.common.MiniAppDialog
import dev.nanochat.ui.common.ModelControls
import dev.nanochat.ui.common.ModelReply
import dev.nanochat.ui.common.ModelStatusBanner
import dev.nanochat.ui.common.ModelUi
import dev.nanochat.ui.common.PendingAttachments
import dev.nanochat.ui.common.SvgChartDialog
import dev.nanochat.ui.common.rememberDocumentScanLauncher
import dev.nanochat.ui.common.UserBubble
import dev.nanochat.ui.common.WikiArticleDialog
import dev.nanochat.ui.common.extractWikipediaTitleFromUrl
import dev.nanochat.ui.common.rememberChatAutoScrollState
import dev.nanochat.ui.voice.HandsFreeVoiceSheet
import dev.nanochat.ui.voice.VoiceMemoSheet
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    vm: ChatViewModel,
    onBack: () -> Unit,
    onOpenProject: (Long) -> Unit = {},
    onOpenForked: (Long) -> Unit = {},
) {
    val isIncognito by vm.isIncognito.collectAsStateWithLifecycle()
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val project by vm.project.collectAsStateWithLifecycle()
    val projectSources by vm.projectSources.collectAsStateWithLifecycle()
    val syncingNotebook by vm.syncingNotebook.collectAsStateWithLifecycle()
    val messages by vm.messages.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val generating by vm.generating.collectAsStateWithLifecycle()
    val options by vm.options.collectAsStateWithLifecycle()
    val model by vm.model.state.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val wikiStatus by vm.wikiStatus.collectAsStateWithLifecycle()
    val presets by vm.presets.collectAsStateWithLifecycle()
    val activePreset by vm.activePreset.collectAsStateWithLifecycle()
    val contextUsage by vm.contextUsage.collectAsStateWithLifecycle()
    val compacting by vm.compacting.collectAsStateWithLifecycle()
    val canCompact by vm.canCompact.collectAsStateWithLifecycle()
    val pending by vm.pending.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val findOpen by vm.findOpen.collectAsStateWithLifecycle()
    val findQuery by vm.findQuery.collectAsStateWithLifecycle()
    val matchingMessageIds by vm.matchingMessageIds.collectAsStateWithLifecycle()
    val activeMatchIndex by vm.activeMatchIndex.collectAsStateWithLifecycle()
    val activeMatchMessageId by vm.activeMatchMessageId.collectAsStateWithLifecycle()
    val speakingMessageId by vm.speakingMessageId.collectAsStateWithLifecycle()
    val projectsList by vm.projectsList.collectAsStateWithLifecycle()
    val savedMiniAppHtmls by vm.savedMiniAppHtmls.collectAsStateWithLifecycle()

    val (mode, thinking, web, _) = options
    val ready = (model as? ModelUi.Ready)?.info
    val thinkingAvailable = ready?.thinkingAvailable
    val webAvailable = settings.braveApiKey.isNotBlank() && ready?.functionCallingAvailable != false
    val webDisabledLabel = if (settings.braveApiKey.isBlank()) "Web (no key)" else "Web (unsupported)"

    val context = LocalContext.current
    DisposableEffect(generating, context) {
        val window = context.findActivity()?.window
        if (generating) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    val clipboard = LocalClipboard.current
    val uriHandler = LocalUriHandler.current
    var input by rememberSaveable { mutableStateOf("") }
    var exportMenu by remember { mutableStateOf(false) }
    var includeThoughtsInExport by rememberSaveable { mutableStateOf(false) }
    var editingMessage by remember { mutableStateOf<MessageEntity?>(null) }
    var deletingMessageId by remember { mutableStateOf<Long?>(null) }
    var showVoiceMemo by rememberSaveable { mutableStateOf(false) }
    var showHandsFree by rememberSaveable { mutableStateOf(false) }
    var openWikiArticle by remember { mutableStateOf<Pair<String, String>?>(null) }
    var openMiniApp by remember { mutableStateOf<ActionCard?>(null) }
    var openSvgChart by remember { mutableStateOf<ActionCard?>(null) }

    val onOpenSource: (WebSource) -> Unit = { source ->
        val wikiTitle = if (wikiStatus is WikiStatus.Ready) extractWikipediaTitleFromUrl(source.url) else null
        if (wikiTitle != null) {
            openWikiArticle = wikiTitle to source.url
        } else {
            runCatching { uriHandler.openUri(source.url) }
        }
    }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.notices.collect { snackbar.showSnackbar(it) } }
    DisposableEffect(Unit) {
        onDispose {
            vm.setHandsFreeActive(false)
            vm.stopSpeaking()
        }
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val saveMarkdownLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val md = vm.exportMarkdown(includeThoughtsInExport)
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(md.toByteArray(Charsets.UTF_8))
                    } != null
                }.getOrDefault(false)
            }
            snackbar.showSnackbar(if (ok) "Saved Markdown file." else "Couldn't save file.")
        }
    }
    val hasThoughtsInChat = remember(messages) {
        messages.any { !it.message.thoughts.isNullOrBlank() }
    }
    val itemCount = messages.size + (if (live != null || generating) 1 else 0)
    val autoScroll = rememberChatAutoScrollState(
        listState = listState,
        itemCount = itemCount,
        generating = generating,
        paused = findOpen,
    )
    LaunchedEffect(findOpen, activeMatchMessageId, messages.size) {
        if (findOpen && activeMatchMessageId != null) {
            val idx = messages.indexOfFirst { it.message.id == activeMatchMessageId }
            if (idx >= 0) {
                listState.animateScrollToItem(idx)
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        if (isIncognito) {
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.VisibilityOff,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = "Temporary chat",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = "On-device only · not saved",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            Text(
                                text = conversation?.title ?: "New chat",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
                    },
                    actions = {
                        if (messages.isNotEmpty()) {
                            IconButton(onClick = { if (findOpen) vm.closeFind() else vm.openFind() }) {
                                Icon(Icons.Outlined.Search, "Find in chat")
                            }
                        }
                        IconButton(onClick = { showHandsFree = true }) {
                            Icon(Icons.Outlined.RecordVoiceOver, "Hands-free voice")
                        }
                        if (!isIncognito && project != null && conversation != null && messages.isNotEmpty()) {
                            IconButton(
                                onClick = vm::syncNotebookSummary,
                                enabled = !generating && !syncingNotebook,
                            ) {
                                Icon(Icons.Outlined.Sync, "Sync summary")
                            }
                        }
                        if (messages.isNotEmpty()) {
                            Box {
                                IconButton(onClick = { exportMenu = true }) {
                                    Icon(Icons.Outlined.IosShare, "Export chat")
                                }
                                DropdownMenu(
                                    expanded = exportMenu,
                                    onDismissRequest = { exportMenu = false },
                                ) {
                                    if (!isIncognito && project != null && conversation != null) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    if (syncingNotebook) "Syncing summary…" else "Sync summary to notebook"
                                                )
                                            },
                                            leadingIcon = { Icon(Icons.Outlined.Sync, null) },
                                            enabled = !generating && !syncingNotebook,
                                            onClick = {
                                                exportMenu = false
                                                vm.syncNotebookSummary()
                                            },
                                        )
                                        HorizontalDivider()
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Share as Markdown") },
                                        leadingIcon = { Icon(Icons.Outlined.Share, null) },
                                        onClick = {
                                            exportMenu = false
                                            val md = vm.exportMarkdown(includeThoughtsInExport)
                                            val title = conversation?.title ?: if (isIncognito) "Temporary chat" else "NanoChat"
                                            val send = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_SUBJECT, title)
                                                putExtra(Intent.EXTRA_TEXT, md)
                                            }
                                            runCatching { context.startActivity(Intent.createChooser(send, null)) }
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Copy as Markdown") },
                                        leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                                        onClick = {
                                            exportMenu = false
                                            val md = vm.exportMarkdown(includeThoughtsInExport)
                                            scope.launch {
                                                clipboard.setClipEntry(
                                                    ClipEntry(ClipData.newPlainText("NanoChat Markdown", md))
                                                )
                                                snackbar.showSnackbar("Copied chat as Markdown.")
                                            }
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Save .md file") },
                                        leadingIcon = { Icon(Icons.Outlined.Download, null) },
                                        onClick = {
                                            exportMenu = false
                                            saveMarkdownLauncher.launch(vm.suggestedExportFileName())
                                        },
                                    )
                                    if (hasThoughtsInChat) {
                                        DropdownMenuItem(
                                            text = { Text("Include thoughts") },
                                            leadingIcon = {
                                                Icon(
                                                    if (includeThoughtsInExport) Icons.Outlined.Check else Icons.Outlined.Psychology,
                                                    null,
                                                )
                                            },
                                            onClick = {
                                                includeThoughtsInExport = !includeThoughtsInExport
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    },
                )
                if (findOpen) {
                    FindInChatBar(
                        query = findQuery,
                        matchCount = matchingMessageIds.size,
                        activeIndex = activeMatchIndex,
                        onQueryChange = vm::setFindQuery,
                        onPrev = vm::prevMatch,
                        onNext = vm::nextMatch,
                        onClose = vm::closeFind,
                        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
                    )
                }
                project?.let { proj ->
                    val activeCount = remember(projectSources, conversation?.id) {
                        NotebookContext.filterActiveSources(projectSources, conversation?.id ?: 0L).size
                    }
                    val sourceLabel = if (activeCount == 1) "1 source" else "$activeCount sources"
                    Surface(
                        onClick = { onOpenProject(proj.id) },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = proj.name,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Text(
                                text = buildString {
                                    append("· ")
                                    append(sourceLabel)
                                    if (syncingNotebook) append(" · Syncing…")
                                },
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }
                }
                ModelControls(
                    mode = mode,
                    thinking = thinking,
                    thinkingAvailable = thinkingAvailable,
                    enabled = !generating,
                    onModeChange = vm::setMode,
                    onThinkingChange = vm::setThinking,
                    web = web,
                    webAvailable = webAvailable,
                    webDisabledLabel = webDisabledLabel,
                    onWebChange = vm::setWeb,
                    wiki = settings.offlineWikiEnabled,
                    wikiAvailable = (wikiStatus is WikiStatus.Ready && ready?.functionCallingAvailable != false).takeIf { wikiStatus is WikiStatus.Ready },
                    onWikiChange = vm::setOfflineWikiEnabled,
                    presets = presets,
                    activePreset = activePreset,
                    onPresetChange = vm::selectPreset,
                    modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
                )
                if (messages.isNotEmpty()) {
                    ContextMeterBar(
                        contextUsage = contextUsage,
                        compacted = !isIncognito && conversation?.compactedSummary != null,
                        canCompact = canCompact,
                        compacting = compacting,
                        onCompact = vm::compactNow,
                        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 6.dp),
                    )
                }
            }
        },
        bottomBar = {
            Column {
                InputBar(
                    text = input,
                    onTextChange = { input = it },
                    generating = generating,
                    canSend = model is ModelUi.Ready && !importing,
                    pending = pending,
                    importing = importing,
                    localeTag = settings.speechLocaleTag,
                    onSuppressBiometricLock = vm::suppressBiometricLock,
                    onOpenVoiceMemo = { showVoiceMemo = true },
                    onRemoveAttachment = vm::removeAttachment,
                    onAttach = vm::addAttachments,
                    voice = vm.voice,
                    onError = { scope.launch { snackbar.showSnackbar(it) } },
                    onSend = { vm.send(input); input = "" },
                    onStop = vm::stop,
                )
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            ModelStatusBanner(
                state = model,
                onDownload = vm::download,
                onRetry = vm::recheckModel,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            if (itemCount == 0) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        when {
                            isIncognito ->
                                "Temporary chat.\nMessages stay on this screen only and are cleared when you leave."
                            project != null ->
                                "Ask anything about “${project!!.name}”.\nChats in this notebook stay grounded in your sources and feed summaries back in."
                            else -> "Ask Gemini Nano anything.\nIt runs entirely on this phone."
                        },
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().nestedScroll(autoScroll.nestedScrollConnection),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    val lastId = messages.lastOrNull()?.message?.id
                    items(messages, key = { it.message.id }) { mw ->
                        val m = mw.message
                        if (m.isUser) {
                            UserBubble(
                                text = m.text,
                                attachments = mw.attachments,
                                onRetry = if (m.id == lastId && !generating) vm::regenerate else null,
                                highlighted = m.id == activeMatchMessageId,
                                onEdit = if (!generating) { { editingMessage = m } } else null,
                                onFork = if (!generating && !isIncognito) { { vm.forkFrom(m.id, onOpenForked) } } else null,
                                onDelete = if (!generating) { { deletingMessageId = m.id } } else null,
                            )
                        } else {
                            val sources = remember(m.sources) { SourcesJson.decode(m.sources) }
                            val actionCards = remember(m.actionCards) { ActionCardsJson.decode(m.actionCards) }
                            ModelReply(
                                text = m.text,
                                thoughts = m.thoughts,
                                label = m.modelLabel,
                                elapsedMs = m.elapsedMs,
                                status = m.status,
                                error = m.error,
                                streaming = false,
                                onRetry = if (m.id == lastId && !generating) vm::regenerate else null,
                                searchQuery = m.searchQuery,
                                sources = sources,
                                actionCards = actionCards,
                                onLaunchAction = { card ->
                                    if (!ActionCardLauncher.launch(context, card)) {
                                        scope.launch { snackbar.showSnackbar("No app found to handle that action.") }
                                    }
                                },
                                highlighted = m.id == activeMatchMessageId,
                                speaking = speakingMessageId == m.id,
                                onToggleSpeak = { vm.toggleSpeak(m.id, m.text) },
                                onFork = if (!generating && !isIncognito) { { vm.forkFrom(m.id, onOpenForked) } } else null,
                                onDelete = if (!generating) { { deletingMessageId = m.id } } else null,
                                onEscalate = if (m.id == lastId && !generating && (mode == NanoMode.FAST || !thinking)) {
                                    vm::escalateLastReply
                                } else {
                                    null
                                },
                                onOpenSource = onOpenSource,
                                onOpenMiniApp = { openMiniApp = it },
                                autoRunMiniAppsInline = settings.miniAppAutoRunInline,
                                onOpenSvgChart = { openSvgChart = it },
                                onFixMiniAppError = if (!generating) {
                                    { card, err ->
                                        openMiniApp = null
                                        vm.fixMiniAppError(card, err)
                                    }
                                } else {
                                    null
                                },
                                savedMiniAppHtmlSet = savedMiniAppHtmls,
                                onToggleSaveMiniApp = vm::toggleSaveMiniApp,
                            )
                        }
                    }
                    if (live != null || generating) item(key = "live") {
                        ModelReply(
                            text = live?.text.orEmpty(),
                            thoughts = live?.thoughts,
                            label = null,
                            elapsedMs = null,
                            status = MessageEntity.STATUS_DONE,
                            error = null,
                            streaming = true,
                            onRetry = null,
                            activity = live?.activity,
                            searchQuery = live?.searchQuery,
                            sources = live?.sources.orEmpty(),
                            actionCards = live?.actionCards.orEmpty(),
                            onOpenSource = onOpenSource,
                            agentProgress = live?.agentProgress,
                            onOpenMiniApp = { openMiniApp = it },
                            autoRunMiniAppsInline = settings.miniAppAutoRunInline,
                            onOpenSvgChart = { openSvgChart = it },
                            onFixMiniAppError = if (!generating) {
                                { card, err ->
                                    openMiniApp = null
                                    vm.fixMiniAppError(card, err)
                                }
                            } else {
                                null
                            },
                            savedMiniAppHtmlSet = savedMiniAppHtmls,
                            onToggleSaveMiniApp = vm::toggleSaveMiniApp,
                        )
                    }
                }
            }
        }
    }

    editingMessage?.let { target ->
        var draftText by remember(target.id) { mutableStateOf(target.text) }
        val canSubmit = draftText.isNotBlank() && !generating
        AlertDialog(
            onDismissRequest = { editingMessage = null },
            title = { Text("Edit prompt") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draftText,
                        onValueChange = { draftText = it },
                        minLines = 2,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = if (isIncognito) {
                            "Saving replaces replies after this prompt and regenerates."
                        } else {
                            "Saving here replaces messages after this prompt and regenerates, or branch into a new forked chat."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!isIncognito) {
                        TextButton(
                            onClick = {
                                val edited = draftText
                                editingMessage = null
                                vm.editAndFork(target.id, edited, onOpenForked)
                            },
                            enabled = canSubmit,
                        ) {
                            Text("Branch to new chat")
                        }
                    }
                    Button(
                        onClick = {
                            val edited = draftText
                            editingMessage = null
                            vm.editAndRegenerate(target.id, edited)
                        },
                        enabled = canSubmit,
                    ) {
                        Text("Save & regenerate")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { editingMessage = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    deletingMessageId?.let { targetId ->
        AlertDialog(
            onDismissRequest = { deletingMessageId = null },
            title = { Text("Delete message?") },
            text = { Text("This message and any attached files on it will be removed from this chat.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingMessageId = null
                        vm.deleteMessage(targetId)
                    },
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingMessageId = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showVoiceMemo) {
        VoiceMemoSheet(
            voiceInput = vm.voice,
            localeTag = settings.speechLocaleTag,
            projects = projectsList,
            canSummarizeInChat = model is ModelUi.Ready && !generating,
            onSuppressBiometricLock = vm::suppressBiometricLock,
            onSummarizeInChat = { transcript ->
                vm.send("Summarize this voice memo into key points, decisions, and action items:\n\n$transcript")
            },
            onInsertIntoChat = { transcript ->
                input = if (input.isBlank()) transcript else input.trimEnd() + "\n\n" + transcript
            },
            onSaveToNotebook = { pid, title, transcript ->
                vm.saveVoiceMemoToNotebook(pid, title, transcript)
            },
            onDismiss = { showVoiceMemo = false },
        )
    }

    if (showHandsFree) {
        DisposableEffect(Unit) {
            vm.setHandsFreeActive(true)
            onDispose { vm.setHandsFreeActive(false) }
        }
        HandsFreeVoiceSheet(
            voiceInput = vm.voice,
            voiceOutput = vm.voiceOutput,
            generating = generating,
            liveText = live?.text,
            lastReplyText = messages.lastOrNull()?.message?.takeIf { !it.isUser }?.text,
            lastReplyError = messages.lastOrNull()?.message?.takeIf { !it.isUser && it.status == MessageEntity.STATUS_ERROR }?.error,
            modeLabel = mode.label + if (thinking) " · thinking" else "",
            localeTag = settings.speechLocaleTag,
            ttsRate = settings.ttsRate,
            ttsVoiceName = settings.ttsVoiceName,
            onLocaleChange = vm::setSpeechLocaleTag,
            onSendPrompt = { vm.send(it) },
            onStopGeneration = vm::stop,
            onDismiss = { showHandsFree = false },
        )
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
            isSaved = card.params["html"].orEmpty() in savedMiniAppHtmls,
            onToggleSave = vm::toggleSaveMiniApp,
            onFixRuntimeError = if (!generating) {
                { targetCard, err ->
                    openMiniApp = null
                    vm.fixMiniAppError(targetCard, err)
                }
            } else {
                null
            },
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
private fun FindInChatBar(
    query: String,
    matchCount: Int,
    activeIndex: Int,
    onQueryChange: (String) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val matchLabel = when {
        query.isBlank() -> ""
        matchCount == 0 -> "0 / 0"
        else -> "${activeIndex + 1} / $matchCount"
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text("Find in chat…") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f),
            )
            if (matchLabel.isNotEmpty()) {
                Text(
                    text = matchLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            IconButton(onClick = onPrev, enabled = matchCount > 0, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Outlined.KeyboardArrowUp, "Previous match")
            }
            IconButton(onClick = onNext, enabled = matchCount > 0, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Outlined.KeyboardArrowDown, "Next match")
            }
            IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Outlined.Close, "Close find")
            }
        }
    }
}

@Composable
private fun InputBar(
    text: String,
    onTextChange: (String) -> Unit,
    generating: Boolean,
    canSend: Boolean,
    pending: List<AttachmentEntity>,
    importing: Boolean,
    localeTag: String,
    onSuppressBiometricLock: () -> Unit,
    onOpenVoiceMemo: () -> Unit,
    onRemoveAttachment: (AttachmentEntity) -> Unit,
    onAttach: (List<Uri>, List<File>) -> Unit,
    voice: VoiceInput,
    onError: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var cameraFilePath by rememberSaveable { mutableStateOf<String?>(null) }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES_PER_REQUEST)) {
        if (it.isNotEmpty()) onAttach(it, emptyList())
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) onAttach(it, emptyList())
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = cameraUri
        val tempFile = cameraFilePath?.let(::File)
        cameraUri = null
        cameraFilePath = null
        if (ok && uri != null) {
            onAttach(listOf(uri), listOfNotNull(tempFile))
        } else if (tempFile != null) {
            scope.launch(Dispatchers.IO) { runCatching { tempFile.delete() } }
        }
    }
    val launchDocumentScan = rememberDocumentScanLauncher(
        onSuppressBiometricLock = onSuppressBiometricLock,
        onScanned = { uris -> onAttach(uris, emptyList()) },
        onError = onError,
    )
    val hasContent = text.isNotBlank() || pending.isNotEmpty()

    Surface(tonalElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding()) {
            PendingAttachments(pending, onRemoveAttachment, Modifier.padding(horizontal = 12.dp).padding(top = 8.dp))
            if (importing) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
            Row(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    IconButton(onClick = { menu = true }, enabled = !generating && !importing) { Icon(Icons.Outlined.Add, "Attach") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Photo") },
                            leadingIcon = { Icon(Icons.Outlined.Image, null) },
                            onClick = {
                                menu = false
                                onSuppressBiometricLock()
                                photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Camera") },
                            leadingIcon = { Icon(Icons.Outlined.PhotoCamera, null) },
                            onClick = {
                                menu = false
                                scope.launch {
                                    val (file, uri) = withContext(Dispatchers.IO) {
                                        val f = File(context.cacheDir, "camera").apply { mkdirs() }.let { File(it, "${System.nanoTime()}.jpg") }
                                        val u = FileProvider.getUriForFile(context, "${context.packageName}.files", f)
                                        f to u
                                    }
                                    cameraFilePath = file.absolutePath
                                    cameraUri = uri
                                    onSuppressBiometricLock()
                                    camera.launch(uri)
                                }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("File (PDF, text)") },
                            leadingIcon = { Icon(Icons.Outlined.Description, null) },
                            onClick = {
                                menu = false
                                onSuppressBiometricLock()
                                files.launch(arrayOf("application/pdf", "text/*", "application/json", "application/xml", "application/*"))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Scan document") },
                            leadingIcon = { Icon(Icons.Outlined.DocumentScanner, null) },
                            onClick = {
                                menu = false
                                launchDocumentScan()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Voice memo / Audio") },
                            leadingIcon = { Icon(Icons.Outlined.AudioFile, null) },
                            onClick = {
                                menu = false
                                onOpenVoiceMemo()
                            },
                        )
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = onTextChange,
                    placeholder = { Text("Message Nano") },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp),
                    maxLines = 6,
                    trailingIcon = {
                        MicButton(
                            voice = voice,
                            text = text,
                            onText = onTextChange,
                            onError = onError,
                            enabled = !generating,
                            localeTag = localeTag,
                        )
                    },
                )
                Box(Modifier.padding(start = 8.dp, end = 8.dp)) {
                    if (generating) {
                        FilledIconButton(onClick = onStop) { Icon(Icons.Outlined.Stop, "Stop") }
                    } else {
                        FilledIconButton(onClick = onSend, enabled = canSend && hasContent) {
                            Icon(Icons.AutoMirrored.Outlined.Send, "Send")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextMeterBar(
    contextUsage: ContextUsage,
    compacted: Boolean,
    canCompact: Boolean,
    compacting: Boolean,
    onCompact: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val barColor = when {
        contextUsage.fraction > 0.95f -> MaterialTheme.colorScheme.error
        contextUsage.fraction > 0.75f -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val label = buildString {
        append(formatTokenCount(contextUsage.usedTokens))
        append(" / ")
        append(formatTokenCount(contextUsage.budgetTokens))
        append(" tok")
        if (contextUsage.trimmedTurns > 0) {
            append(" \u00b7 ")
            append(contextUsage.trimmedTurns)
            append(" older trimmed")
        }
    }
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LinearProgressIndicator(
            progress = { contextUsage.fraction },
            color = barColor,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier
                .weight(1f)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp)),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (contextUsage.trimmedTurns > 0) barColor else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (compacted) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Text(
                    text = "Compacted",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (canCompact || compacting) {
            TextButton(
                onClick = onCompact,
                enabled = canCompact && !compacting,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 28.dp),
            ) {
                if (compacting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 1.5.dp,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("Compacting…", style = MaterialTheme.typography.labelSmall)
                } else {
                    Text("Compact", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
