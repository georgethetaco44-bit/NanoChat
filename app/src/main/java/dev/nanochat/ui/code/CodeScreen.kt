package dev.nanochat.ui.code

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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AlternateEmail
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderSpecial
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.RateReview
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.ai.MAX_IMAGES_PER_REQUEST
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.VoiceInput
import dev.nanochat.ai.tools.ActionCardLauncher
import dev.nanochat.code.agent.CodeLiveUpdate
import dev.nanochat.code.agent.CodePlan
import dev.nanochat.code.agent.CodePlanJson
import dev.nanochat.code.agent.CodePlanStep
import dev.nanochat.code.agent.EditApprovalDecision
import dev.nanochat.code.agent.MentionParser
import dev.nanochat.code.agent.PendingEditApproval
import dev.nanochat.code.subagents.SubagentDefinition
import dev.nanochat.code.subagents.SubagentRunTrace
import dev.nanochat.code.subagents.SubagentRunTraceJson
import dev.nanochat.data.ActionCardsJson
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.CodeWorkspaceEntity
import dev.nanochat.data.CodeWorkspaceOverview
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.SourcesJson
import dev.nanochat.ui.common.MicButton
import dev.nanochat.ui.common.MiniAppDialog
import dev.nanochat.ui.common.ModelReply
import dev.nanochat.ui.common.ModelStatusBanner
import dev.nanochat.ui.common.ModelUi
import dev.nanochat.ui.common.PendingAttachments
import dev.nanochat.ui.common.SvgChartDialog
import dev.nanochat.ui.common.UserBubble
import dev.nanochat.ui.common.rememberChatAutoScrollState
import dev.nanochat.ui.common.rememberDocumentScanLauncher
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CodeScreen(
    vm: CodeViewModel,
    onBack: () -> Unit,
    onOpenForked: (Long) -> Unit = {},
) {
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val workspace by vm.workspace.collectAsStateWithLifecycle()
    val allWorkspaces by vm.allWorkspaces.collectAsStateWithLifecycle()
    val messages by vm.messages.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val generating by vm.generating.collectAsStateWithLifecycle()
    val model by vm.model.state.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val interactionMode by vm.interactionMode.collectAsStateWithLifecycle()
    val mode by vm.mode.collectAsStateWithLifecycle()
    val thinking by vm.thinking.collectAsStateWithLifecycle()
    val web by vm.web.collectAsStateWithLifecycle()
    val reviewEdits by vm.reviewEdits.collectAsStateWithLifecycle()
    val pendingApproval by vm.pendingApproval.collectAsStateWithLifecycle()
    val subagents by vm.subagents.collectAsStateWithLifecycle()
    val workspaceFiles by vm.workspaceFiles.collectAsStateWithLifecycle()
    val turnSnapshots by vm.turnSnapshots.collectAsStateWithLifecycle()
    val pending by vm.pending.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val findOpen by vm.findOpen.collectAsStateWithLifecycle()
    val findQuery by vm.findQuery.collectAsStateWithLifecycle()
    val matchingMessageIds by vm.matchingMessageIds.collectAsStateWithLifecycle()
    val activeMatchIndex by vm.activeMatchIndex.collectAsStateWithLifecycle()
    val activeMatchMessageId by vm.activeMatchMessageId.collectAsStateWithLifecycle()
    val speakingMessageId by vm.speakingMessageId.collectAsStateWithLifecycle()
    val savedMiniAppHtmls by vm.savedMiniAppHtmls.collectAsStateWithLifecycle()
    val canCompact by vm.canCompact.collectAsStateWithLifecycle()
    val compacting by vm.compacting.collectAsStateWithLifecycle()
    val pythonRunState by vm.pythonRunState.collectAsStateWithLifecycle()

    val ready = (model as? ModelUi.Ready)?.info
    val thinkingAvailable = ready?.thinkingAvailable
    val showWebChip = settings.braveApiKey.isNotBlank() && ready?.functionCallingAvailable != false
    val unRevertedChangesCount = remember(turnSnapshots) { turnSnapshots.count { !it.reverted } }

    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    DisposableEffect(generating, context) {
        val window = context.findHostActivity()?.window
        if (generating) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(Unit) {
        onDispose { vm.stopSpeaking() }
    }
    LaunchedEffect(Unit) {
        vm.notices.collect { snackbar.showSnackbar(it) }
    }

    var input by rememberSaveable {
        mutableStateOf(if (vm.initialBuildApp) "@miniapp " else "")
    }
    var overflowOpen by remember { mutableStateOf(false) }
    var showWorkspaceDialog by remember { mutableStateOf(false) }
    var showFilesSheet by remember { mutableStateOf(false) }
    var showChangesSheet by remember { mutableStateOf(false) }
    var changesInitialSnapshotId by remember { mutableStateOf<String?>(null) }
    var showSubagentsSheet by remember { mutableStateOf(false) }
    var openSubagentTrace by remember { mutableStateOf<SubagentRunTrace?>(null) }
    var openMiniApp by remember { mutableStateOf<ActionCard?>(null) }
    var openSvgChart by remember { mutableStateOf<ActionCard?>(null) }
    var editingMessage by remember { mutableStateOf<MessageEntity?>(null) }
    var deletingMessageId by remember { mutableStateOf<Long?>(null) }

    val saveMarkdownLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val md = vm.exportMarkdown(includeThoughts = false)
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

    val listState = rememberLazyListState()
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
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back")
                        }
                    },
                    title = {
                        Column {
                            Text(
                                text = conversation?.title ?: "Code session",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Surface(
                                onClick = { showWorkspaceDialog = true },
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(top = 2.dp),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = if (workspace?.isSaf == true) {
                                            Icons.Outlined.FolderOpen
                                        } else {
                                            Icons.Outlined.FolderSpecial
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        text = workspace?.name ?: "Auto workspace",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Icon(
                                        imageVector = Icons.Outlined.SwapHoriz,
                                        contentDescription = "Switch workspace",
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                            }
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = {
                                vm.refreshFiles()
                                showFilesSheet = true
                            },
                        ) {
                            Icon(Icons.Outlined.Folder, "Workspace files")
                        }
                        IconButton(
                            onClick = {
                                changesInitialSnapshotId = null
                                showChangesSheet = true
                            },
                        ) {
                            BadgedBox(
                                badge = {
                                    if (unRevertedChangesCount > 0) {
                                        Badge { Text(unRevertedChangesCount.toString()) }
                                    }
                                },
                            ) {
                                Icon(Icons.Outlined.Difference, "Workspace changes")
                            }
                        }
                        IconButton(onClick = { showSubagentsSheet = true }) {
                            Icon(Icons.Outlined.SmartToy, "Subagents")
                        }
                        Box {
                            IconButton(onClick = { overflowOpen = true }) {
                                Icon(Icons.Outlined.MoreVert, "More actions")
                            }
                            DropdownMenu(
                                expanded = overflowOpen,
                                onDismissRequest = { overflowOpen = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(if (findOpen) "Close find" else "Find in session") },
                                    leadingIcon = { Icon(Icons.Outlined.Search, null) },
                                    enabled = messages.isNotEmpty(),
                                    onClick = {
                                        overflowOpen = false
                                        if (findOpen) vm.closeFind() else vm.openFind()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(if (compacting) "Compacting…" else "Compact context") },
                                    leadingIcon = { Icon(Icons.Outlined.Compress, null) },
                                    enabled = canCompact && !compacting,
                                    onClick = {
                                        overflowOpen = false
                                        vm.compactNow()
                                    },
                                )
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text("Share as Markdown") },
                                    leadingIcon = { Icon(Icons.Outlined.Share, null) },
                                    enabled = messages.isNotEmpty(),
                                    onClick = {
                                        overflowOpen = false
                                        val md = vm.exportMarkdown(includeThoughts = false)
                                        val send = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_SUBJECT, conversation?.title ?: "Code session")
                                            putExtra(Intent.EXTRA_TEXT, md)
                                        }
                                        runCatching { context.startActivity(Intent.createChooser(send, null)) }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Copy as Markdown") },
                                    leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                                    enabled = messages.isNotEmpty(),
                                    onClick = {
                                        overflowOpen = false
                                        val md = vm.exportMarkdown(includeThoughts = false)
                                        scope.launch {
                                            clipboard.setClipEntry(
                                                ClipEntry(ClipData.newPlainText("NanoChat Code Markdown", md)),
                                            )
                                            snackbar.showSnackbar("Copied session as Markdown.")
                                        }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Export Markdown (.md)") },
                                    leadingIcon = { Icon(Icons.Outlined.Download, null) },
                                    enabled = messages.isNotEmpty(),
                                    onClick = {
                                        overflowOpen = false
                                        vm.suppressBiometricLock()
                                        saveMarkdownLauncher.launch(vm.suggestedExportFileName())
                                    },
                                )
                            }
                        }
                    },
                )

                if (findOpen) {
                    CodeFindBar(
                        query = findQuery,
                        matchCount = matchingMessageIds.size,
                        activeIndex = activeMatchIndex,
                        onQueryChange = vm::setFindQuery,
                        onPrev = vm::prevMatch,
                        onNext = vm::nextMatch,
                        onClose = vm::closeFind,
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 8.dp),
                    )
                }

                CodeControlsBar(
                    interactionMode = interactionMode,
                    mode = mode,
                    thinking = thinking,
                    thinkingAvailable = thinkingAvailable,
                    reviewEdits = reviewEdits,
                    web = web,
                    showWebChip = showWebChip,
                    enabled = !generating,
                    onInteractionModeChange = vm::setInteractionMode,
                    onToggleMode = { vm.setMode(mode.toggled()) },
                    onThinkingChange = vm::setThinking,
                    onReviewEditsChange = vm::setReviewEdits,
                    onWebChange = vm::setWeb,
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 8.dp),
                )
            }
        },
        bottomBar = {
            Column {
                pendingApproval?.let { approval ->
                    EditApprovalBannerCard(
                        approval = approval,
                        onDecision = vm::resolveEditApproval,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
                CodeInputBar(
                    text = input,
                    onTextChange = { input = it },
                    subagents = subagents,
                    generating = generating,
                    canSend = model is ModelUi.Ready && !importing,
                    pending = pending,
                    importing = importing,
                    localeTag = settings.speechLocaleTag,
                    onSuppressBiometricLock = vm::suppressBiometricLock,
                    onRemoveAttachment = vm::removeAttachment,
                    onAttach = vm::addAttachments,
                    voice = vm.voice,
                    onError = { scope.launch { snackbar.showSnackbar(it) } },
                    onSend = {
                        val toSend = input
                        input = ""
                        vm.send(toSend)
                    },
                    onStop = vm::stop,
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            ModelStatusBanner(
                state = model,
                onDownload = vm::download,
                onRetry = vm::recheckModel,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )

            val livePlan = live?.currentPlan
            if (generating && livePlan != null && livePlan.steps.isNotEmpty()) {
                OrchestratedProgressCard(
                    plan = livePlan,
                    activeSubagent = live?.activeSubagent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            if (itemCount == 0) {
                CodeEmptyState(
                    workspaceName = workspace?.name,
                    interactionMode = interactionMode,
                    onSelectStarter = { prompt ->
                        if (model is ModelUi.Ready && !generating) {
                            vm.send(prompt)
                        } else {
                            input = prompt
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(autoScroll.nestedScrollConnection),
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
                                onEdit = if (!generating) {
                                    { editingMessage = m }
                                } else null,
                                onFork = if (!generating) {
                                    { vm.forkFrom(m.id, onOpenForked) }
                                } else null,
                                onDelete = if (!generating) {
                                    { deletingMessageId = m.id }
                                } else null,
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
                                onFork = if (!generating) {
                                    { vm.forkFrom(m.id, onOpenForked) }
                                } else null,
                                onDelete = if (!generating) {
                                    { deletingMessageId = m.id }
                                } else null,
                                onOpenSource = { src -> runCatching { uriHandler.openUri(src.url) } },
                                onOpenMiniApp = { openMiniApp = it },
                                autoRunMiniAppsInline = settings.miniAppAutoRunInline,
                                onOpenSvgChart = { openSvgChart = it },
                                onFixMiniAppError = if (!generating) {
                                    { card, err ->
                                        openMiniApp = null
                                        vm.fixMiniAppError(card, err)
                                    }
                                } else null,
                                savedMiniAppHtmlSet = savedMiniAppHtmls,
                                onToggleSaveMiniApp = vm::toggleSaveMiniApp,
                                onApprovePlan = if (!generating) vm::approvePlan else null,
                                onOpenSubagentTrace = { card ->
                                    val trace = SubagentRunTraceJson.decodeFromCardParams(card.params)
                                    if (trace != null) {
                                        openSubagentTrace = trace
                                    }
                                },
                                onOpenFileChanges = { card ->
                                    changesInitialSnapshotId = card.params["snapshot_id"]
                                    showChangesSheet = true
                                },
                            )
                        }
                    }

                    if (live != null || generating) {
                        item(key = "live") {
                            val liveUpdate = live
                            val liveCards = remember(liveUpdate?.actionCards, liveUpdate?.currentPlan) {
                                buildLiveActionCards(liveUpdate)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (!liveUpdate?.activeSubagent.isNullOrBlank()) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.SmartToy,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Text(
                                                text = "Running @${liveUpdate.activeSubagent}…",
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                    }
                                }
                                ModelReply(
                                    text = liveUpdate?.text.orEmpty(),
                                    thoughts = liveUpdate?.thoughts?.takeIf { it.isNotBlank() },
                                    label = null,
                                    elapsedMs = null,
                                    status = MessageEntity.STATUS_DONE,
                                    error = null,
                                    streaming = true,
                                    onRetry = null,
                                    activity = buildLiveActivity(liveUpdate),
                                    searchQuery = liveUpdate?.searchQuery,
                                    sources = liveUpdate?.sources.orEmpty(),
                                    actionCards = liveCards,
                                    onOpenSource = { src -> runCatching { uriHandler.openUri(src.url) } },
                                    onOpenMiniApp = { openMiniApp = it },
                                    autoRunMiniAppsInline = settings.miniAppAutoRunInline,
                                    onOpenSvgChart = { openSvgChart = it },
                                    savedMiniAppHtmlSet = savedMiniAppHtmls,
                                    onToggleSaveMiniApp = vm::toggleSaveMiniApp,
                                    onOpenSubagentTrace = { card ->
                                        SubagentRunTraceJson.decodeFromCardParams(card.params)?.let {
                                            openSubagentTrace = it
                                        }
                                    },
                                    onOpenFileChanges = { card ->
                                        changesInitialSnapshotId = card.params["snapshot_id"]
                                        showChangesSheet = true
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showWorkspaceDialog) {
        WorkspaceSwitcherDialog(
            activeWorkspace = workspace,
            allWorkspaces = allWorkspaces,
            onSelectWorkspace = { wid ->
                showWorkspaceDialog = false
                vm.switchWorkspace(wid)
            },
            onCreateManaged = { name, desc ->
                vm.createManagedWorkspace(name, desc).map {
                    showWorkspaceDialog = false
                }
            },
            onLinkSafFolder = { uri, displayName ->
                showWorkspaceDialog = false
                vm.linkSafWorkspace(uri, displayName)
            },
            onSuppressBiometricLock = vm::suppressBiometricLock,
            onDismiss = { showWorkspaceDialog = false },
        )
    }

    if (showFilesSheet) {
        WorkspaceFilesSheet(
            workspace = workspace,
            files = workspaceFiles,
            pythonRunState = pythonRunState,
            onReadFile = vm::readFileContent,
            onSaveFile = vm::saveFileContent,
            onCreateFile = vm::createNewFile,
            onDeleteFile = vm::deleteFile,
            onImportFiles = vm::importFilesToWorkspace,
            onImportZip = vm::importZipToWorkspace,
            onExportZip = vm::exportWorkspaceZip,
            onRefresh = vm::refreshFiles,
            onRunPythonFile = vm::runPythonFile,
            onClearPythonRunResult = vm::clearPythonRunResult,
            onSuppressBiometricLock = vm::suppressBiometricLock,
            onDismiss = { showFilesSheet = false },
        )
    }

    if (showChangesSheet) {
        ChangesDiffSheet(
            snapshots = turnSnapshots,
            generating = generating,
            initialSnapshotId = changesInitialSnapshotId,
            onRevertSnapshot = vm::revertTurnSnapshot,
            onDismiss = { showChangesSheet = false },
        )
    }

    if (showSubagentsSheet) {
        SubagentsSheet(
            subagents = subagents,
            onInsertHandle = { handle ->
                input = insertHandleIntoPrompt(input, handle)
            },
            onSaveCustom = vm::saveCustomSubagent,
            onDeleteCustom = vm::deleteCustomSubagent,
            onDismiss = { showSubagentsSheet = false },
        )
    }

    openSubagentTrace?.let { trace ->
        SubagentTranscriptSheet(
            trace = trace,
            onDismiss = { openSubagentTrace = null },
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
            } else null,
        )
    }

    openSvgChart?.let { card ->
        SvgChartDialog(
            card = card,
            onDismiss = { openSvgChart = null },
        )
    }

    editingMessage?.let { target ->
        var draftText by remember(target.id) { mutableStateOf(target.text) }
        AlertDialog(
            onDismissRequest = { editingMessage = null },
            title = { Text("Edit prompt") },
            text = {
                OutlinedTextField(
                    value = draftText,
                    onValueChange = { draftText = it },
                    minLines = 2,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = draftText.isNotBlank() && !generating,
                    onClick = {
                        val edited = draftText
                        editingMessage = null
                        vm.editAndRegenerate(target.id, edited)
                    },
                ) {
                    Text("Save & regenerate")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingMessage = null }) { Text("Cancel") }
            },
        )
    }

    deletingMessageId?.let { targetId ->
        AlertDialog(
            onDismissRequest = { deletingMessageId = null },
            title = { Text("Delete message?") },
            text = { Text("Remove this message from the session transcript?") },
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
                TextButton(onClick = { deletingMessageId = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun CodeControlsBar(
    interactionMode: CodeInteractionMode,
    mode: NanoMode,
    thinking: Boolean,
    thinkingAvailable: Boolean?,
    reviewEdits: Boolean,
    web: Boolean,
    showWebChip: Boolean,
    enabled: Boolean,
    onInteractionModeChange: (CodeInteractionMode) -> Unit,
    onToggleMode: () -> Unit,
    onThinkingChange: (Boolean) -> Unit,
    onReviewEditsChange: (Boolean) -> Unit,
    onWebChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            CodeInteractionMode.entries.forEachIndexed { index, item ->
                SegmentedButton(
                    selected = interactionMode == item,
                    onClick = { onInteractionModeChange(item) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index, CodeInteractionMode.entries.size),
                ) {
                    Text(item.label)
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = mode == NanoMode.FULL,
                onClick = onToggleMode,
                enabled = enabled,
                label = { Text(mode.label) },
                leadingIcon = {
                    Icon(
                        imageVector = if (mode == NanoMode.FAST) Icons.Outlined.Bolt else Icons.Outlined.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                },
            )
            val thinkingUnsupported = thinkingAvailable == false
            FilterChip(
                selected = thinking && !thinkingUnsupported,
                onClick = { onThinkingChange(!thinking) },
                enabled = enabled && !thinkingUnsupported,
                label = { Text(if (thinkingUnsupported) "No thinking" else "Thinking") },
                leadingIcon = {
                    Icon(
                        imageVector = if (thinking && !thinkingUnsupported) Icons.Outlined.Check else Icons.Outlined.Psychology,
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                },
            )
            FilterChip(
                selected = reviewEdits,
                onClick = { onReviewEditsChange(!reviewEdits) },
                enabled = enabled,
                label = { Text("Review edits") },
                leadingIcon = {
                    Icon(
                        imageVector = if (reviewEdits) Icons.Outlined.Check else Icons.Outlined.RateReview,
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                },
            )
            if (showWebChip) {
                FilterChip(
                    selected = web,
                    onClick = { onWebChange(!web) },
                    enabled = enabled,
                    label = { Text("Web") },
                    leadingIcon = {
                        Icon(
                            imageVector = if (web) Icons.Outlined.Check else Icons.Outlined.Public,
                            contentDescription = null,
                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                        )
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CodeEmptyState(
    workspaceName: String?,
    interactionMode: CodeInteractionMode,
    onSelectStarter: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val starters = listOf(
        "Explain this workspace",
        "Plan a feature",
        "Build an offline mini-app",
        "@explore map the codebase",
    )
    Box(
        modifier = modifier.padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(52.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Outlined.Code,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            Text(
                text = workspaceName?.let { "Code Mode · $it" } ?: "NanoChat Code Mode",
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Text(
                text = when (interactionMode) {
                    CodeInteractionMode.ASK -> "Ask questions about files without making edits. Use @explore or @reviewer for deep inspection."
                    CodeInteractionMode.PLAN -> "Generate a step-by-step plan before touching files, then approve to implement."
                    CodeInteractionMode.CODE -> "Edit workspace files, run Python, build offline mini-apps, and delegate to @subagents on-device."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                starters.forEach { prompt ->
                    AssistChip(
                        onClick = { onSelectStarter(prompt) },
                        label = { Text(prompt) },
                    )
                }
            }
        }
    }
}

@Composable
private fun EditApprovalBannerCard(
    approval: PendingEditApproval,
    onDecision: (EditApprovalDecision) -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OperationBadge(approval.operation)
                Text(
                    text = approval.path,
                    style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            if (approval.summary.isNotBlank()) {
                Text(
                    text = approval.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 200.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                UnifiedDiffView(
                    diff = approval.diff,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { onDecision(EditApprovalDecision.REJECT) }) {
                    Text("Reject")
                }
                OutlinedButton(
                    onClick = { onDecision(EditApprovalDecision.APPROVE_ALL_TURN) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("Approve all")
                }
                FilledTonalButton(
                    onClick = { onDecision(EditApprovalDecision.APPROVE) },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text("Approve")
                }
            }
        }
    }
}

@Composable
private fun CodeInputBar(
    text: String,
    onTextChange: (String) -> Unit,
    subagents: List<SubagentDefinition>,
    generating: Boolean,
    canSend: Boolean,
    pending: List<AttachmentEntity>,
    importing: Boolean,
    localeTag: String,
    onSuppressBiometricLock: () -> Unit,
    onRemoveAttachment: (AttachmentEntity) -> Unit,
    onAttach: (List<Uri>, List<File>) -> Unit,
    voice: VoiceInput,
    onError: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var menuOpen by remember { mutableStateOf(false) }
    var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var cameraFilePath by rememberSaveable { mutableStateOf<String?>(null) }

    val photosLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES_PER_REQUEST),
    ) { if (it.isNotEmpty()) onAttach(it, emptyList()) }

    val filesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { if (it.isNotEmpty()) onAttach(it, emptyList()) }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { ok ->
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

    val mentionQuery = remember(text) { MentionParser.extractMentionQueryAtCursor(text) }
    val matchingSubagents = remember(mentionQuery, subagents) {
        if (mentionQuery == null) {
            emptyList()
        } else if (mentionQuery.isEmpty()) {
            subagents
        } else {
            subagents.filter {
                it.handle.contains(mentionQuery, ignoreCase = true) ||
                    it.displayName.contains(mentionQuery, ignoreCase = true)
            }
        }
    }

    val hasContent = text.isNotBlank() || pending.isNotEmpty()

    Surface(tonalElevation = 2.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            if (matchingSubagents.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp)
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    matchingSubagents.forEach { def ->
                        SuggestionChip(
                            onClick = { onTextChange(replaceTrailingMention(text, def.handle)) },
                            label = {
                                Text(
                                    text = "@${def.handle} · ${def.displayName}",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            },
                            icon = {
                                Icon(
                                    imageVector = Icons.Outlined.SmartToy,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                        )
                    }
                }
            }

            PendingAttachments(
                items = pending,
                onRemove = onRemoveAttachment,
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(top = 8.dp),
            )
            if (importing) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }

            Row(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    IconButton(onClick = { menuOpen = true }, enabled = !generating && !importing) {
                        Icon(Icons.Outlined.Add, "Attach")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Photo") },
                            leadingIcon = { Icon(Icons.Outlined.Image, null) },
                            onClick = {
                                menuOpen = false
                                onSuppressBiometricLock()
                                photosLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Camera") },
                            leadingIcon = { Icon(Icons.Outlined.PhotoCamera, null) },
                            onClick = {
                                menuOpen = false
                                scope.launch {
                                    val (file, uri) = withContext(Dispatchers.IO) {
                                        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
                                        val f = File(dir, "${System.nanoTime()}.jpg")
                                        val u = FileProvider.getUriForFile(context, "${context.packageName}.files", f)
                                        f to u
                                    }
                                    cameraFilePath = file.absolutePath
                                    cameraUri = uri
                                    onSuppressBiometricLock()
                                    cameraLauncher.launch(uri)
                                }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("File (PDF, text)") },
                            leadingIcon = { Icon(Icons.Outlined.Description, null) },
                            onClick = {
                                menuOpen = false
                                onSuppressBiometricLock()
                                filesLauncher.launch(
                                    arrayOf("application/pdf", "text/*", "application/json", "application/xml", "application/*"),
                                )
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Scan document") },
                            leadingIcon = { Icon(Icons.Outlined.DocumentScanner, null) },
                            onClick = {
                                menuOpen = false
                                launchDocumentScan()
                            },
                        )
                    }
                }

                IconButton(
                    onClick = {
                        val next = when {
                            text.isEmpty() || text.last().isWhitespace() -> "$text@"
                            text.endsWith("@") -> text
                            else -> "$text @"
                        }
                        onTextChange(next)
                    },
                    enabled = !generating,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.Outlined.AlternateEmail, "Mention subagent", modifier = Modifier.size(20.dp))
                }

                OutlinedTextField(
                    value = text,
                    onValueChange = onTextChange,
                    placeholder = { Text("Ask, plan, or @mention…") },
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
                        FilledIconButton(onClick = onStop) {
                            Icon(Icons.Outlined.Stop, "Stop")
                        }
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
private fun CodeFindBar(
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
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text("Find in session…") },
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
private fun WorkspaceSwitcherDialog(
    activeWorkspace: CodeWorkspaceEntity?,
    allWorkspaces: List<CodeWorkspaceOverview>,
    onSelectWorkspace: (Long) -> Unit,
    onCreateManaged: suspend (name: String, description: String) -> Result<Unit>,
    onLinkSafFolder: (uri: Uri, displayName: String) -> Unit,
    onSuppressBiometricLock: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var showCreateDialog by remember { mutableStateOf(false) }

    val linkFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            val displayName = resolveSafTreeDisplayName(context, treeUri)
            onLinkSafFolder(treeUri, displayName)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Workspace") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = { showCreateDialog = true },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Outlined.CreateNewFolder, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("New", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            onSuppressBiometricLock()
                            linkFolderLauncher.launch(null)
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Outlined.FolderOpen, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Link folder", maxLines = 1)
                    }
                }
                HorizontalDivider()
                if (allWorkspaces.isEmpty()) {
                    Text(
                        text = "No workspaces yet. A managed scratch workspace is created automatically on your first message, or create/link one above.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 300.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        allWorkspaces.forEach { overview ->
                            val ws = overview.workspace
                            val selected = activeWorkspace?.id == ws.id
                            ListItem(
                                modifier = Modifier.clickable { onSelectWorkspace(ws.id) },
                                leadingContent = {
                                    Icon(
                                        imageVector = if (ws.isSaf) Icons.Outlined.FolderOpen else Icons.Outlined.FolderSpecial,
                                        contentDescription = null,
                                        tint = if (selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = ws.name,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = {
                                    Text(
                                        text = if (ws.isSaf) "Linked device folder" else "Managed workspace",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                },
                                trailingContent = if (selected) {
                                    {
                                        Icon(
                                            imageVector = Icons.Outlined.Check,
                                            contentDescription = "Active workspace",
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                } else null,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )

    if (showCreateDialog) {
        WorkspaceEditorDialog(
            initial = null,
            onDismiss = { showCreateDialog = false },
            onSave = { name, desc ->
                onCreateManaged(name, desc).map {
                    showCreateDialog = false
                }
            },
        )
    }
}

@Composable
private fun OrchestratedProgressCard(
    plan: CodePlan,
    activeSubagent: String?,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(plan.id) { mutableStateOf(false) }
    val stepStartMs = remember(plan.id) { mutableStateMapOf<String, Long>() }
    val stepElapsedMs = remember(plan.id) { mutableStateMapOf<String, Long>() }
    var nowMs by remember(plan.id) { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(plan.id, plan.steps) {
        val now = System.currentTimeMillis()
        nowMs = now
        for (step in plan.steps) {
            when (step.status) {
                CodePlanStep.STATUS_IN_PROGRESS -> {
                    if (step.id !in stepStartMs) {
                        stepStartMs[step.id] = now
                    }
                }
                CodePlanStep.STATUS_DONE, CodePlanStep.STATUS_FAILED -> {
                    val start = stepStartMs[step.id]
                    if (start != null && step.id !in stepElapsedMs) {
                        stepElapsedMs[step.id] = (now - start).coerceAtLeast(0L)
                    }
                }
            }
        }
    }

    val hasActiveStep = plan.steps.any { it.status == CodePlanStep.STATUS_IN_PROGRESS }
    LaunchedEffect(plan.id, hasActiveStep) {
        while (hasActiveStep) {
            delay(1000L)
            nowMs = System.currentTimeMillis()
        }
    }

    val total = plan.steps.size
    val activeIndex = plan.steps.indexOfFirst { it.status == CodePlanStep.STATUS_IN_PROGRESS }
    val fallbackIndex = plan.steps.indexOfFirst {
        it.status != CodePlanStep.STATUS_DONE && it.status != CodePlanStep.STATUS_SKIPPED
    }
    val currentStep = when {
        activeIndex >= 0 -> plan.steps[activeIndex]
        fallbackIndex >= 0 -> plan.steps[fallbackIndex]
        else -> null
    }
    val stepNumber = when {
        activeIndex >= 0 -> activeIndex + 1
        fallbackIndex >= 0 -> fallbackIndex + 1
        else -> total
    }
    val headline = if (currentStep != null) {
        "Step $stepNumber of $total: ${currentStep.title}"
    } else {
        "Finalizing ($total of $total steps)"
    }
    val handle = activeSubagent?.takeIf { it.isNotBlank() }
        ?: currentStep?.assignee?.trim()?.removePrefix("@")?.takeIf { it.isNotBlank() }
    val currentStepElapsedMs = currentStep?.let { step ->
        stepElapsedMs[step.id] ?: stepStartMs[step.id]?.let { (nowMs - it).coerceAtLeast(0L) }
    }

    OutlinedCard(modifier = modifier) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(15.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = headline,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (handle != null) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Text(
                            text = "@$handle",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                if (currentStepElapsedMs != null && currentStepElapsedMs >= 1000L) {
                    Text(
                        text = formatStepElapsed(currentStepElapsedMs),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Collapse steps" else "Expand steps",
                    modifier = Modifier.size(18.dp),
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    plan.steps.forEachIndexed { index, step ->
                        val elapsed = stepElapsedMs[step.id]
                            ?: if (step.status == CodePlanStep.STATUS_IN_PROGRESS) {
                                stepStartMs[step.id]?.let { (nowMs - it).coerceAtLeast(0L) }
                            } else {
                                null
                            }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            when (step.status) {
                                CodePlanStep.STATUS_DONE -> Icon(
                                    imageVector = Icons.Outlined.CheckCircle,
                                    contentDescription = "Done",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(15.dp),
                                )
                                CodePlanStep.STATUS_FAILED -> Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = "Failed",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(15.dp),
                                )
                                CodePlanStep.STATUS_IN_PROGRESS -> CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                )
                                CodePlanStep.STATUS_SKIPPED -> Icon(
                                    imageVector = Icons.Outlined.SkipNext,
                                    contentDescription = "Skipped",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp),
                                )
                                else -> Icon(
                                    imageVector = Icons.Outlined.RadioButtonUnchecked,
                                    contentDescription = "Pending",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                            Text(
                                text = "${index + 1}. ${step.title}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (step.status == CodePlanStep.STATUS_SKIPPED) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            val stepHandle = step.assignee.trim().removePrefix("@")
                            if (stepHandle.isNotEmpty()) {
                                Text(
                                    text = "@$stepHandle",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (elapsed != null && elapsed >= 1000L) {
                                Text(
                                    text = formatStepElapsed(elapsed),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatStepElapsed(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return if (mins > 0L) "${mins}m ${secs}s" else "${secs}s"
}

private fun buildLiveActivity(live: CodeLiveUpdate?): String? {
    if (live == null) return "Nano Code is working…"
    val sub = live.activeSubagent?.takeIf { it.isNotBlank() }
    val act = live.activity?.takeIf { it.isNotBlank() }
    return when {
        sub != null && act != null -> "@$sub · $act"
        sub != null -> "Running @$sub…"
        act != null -> act
        else -> "Nano Code is working…"
    }
}

private fun buildLiveActionCards(live: CodeLiveUpdate?): List<ActionCard> {
    if (live == null) return emptyList()
    val plan = live.currentPlan
    val hasPlanCard = live.actionCards.any { it.kind == ActionCardKind.CODE_PLAN }
    return if (plan != null && !hasPlanCard) {
        live.actionCards + ActionCard(
            kind = ActionCardKind.CODE_PLAN,
            title = plan.title,
            subtitle = plan.summary,
            params = CodePlanJson.encodeToCardParams(plan),
        )
    } else {
        live.actionCards
    }
}

private fun replaceTrailingMention(text: String, handle: String): String {
    val idx = text.lastIndexOf('@')
    if (idx < 0) return "@$handle "
    return text.substring(0, idx) + "@$handle "
}

private fun insertHandleIntoPrompt(text: String, handle: String): String {
    val trimmed = text.trimStart()
    return if (trimmed.isEmpty()) {
        "@$handle "
    } else if (trimmed.startsWith("@$handle ")) {
        text
    } else {
        "@$handle $trimmed"
    }
}

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}
