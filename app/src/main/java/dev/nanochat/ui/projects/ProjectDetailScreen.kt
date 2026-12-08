package dev.nanochat.ui.projects

import android.content.ClipData
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nanochat.NanoChatApp
import dev.nanochat.ai.IMAGE_TOKENS
import dev.nanochat.ai.MAX_IMAGES_PER_REQUEST
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.formatTokenCount
import dev.nanochat.data.ConversationEntity
import dev.nanochat.data.ProjectOverview
import dev.nanochat.data.ProjectSourceEntity
import dev.nanochat.ui.common.FullImageDialog
import dev.nanochat.ui.common.ImageThumb
import dev.nanochat.ui.common.rememberDocumentScanLauncher
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectDetailScreen(
    vm: ProjectDetailViewModel,
    onBack: () -> Unit,
    onOpenChat: (Long) -> Unit,
    onNewChat: (Long) -> Unit,
) {
    val project by vm.project.collectAsStateWithLifecycle()
    val sources by vm.sources.collectAsStateWithLifecycle()
    val conversations by vm.conversations.collectAsStateWithLifecycle()
    val syncingIds by vm.syncingIds.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(vm) { vm.notices.collect { snackbar.showSnackbar(it) } }

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var topMenu by remember { mutableStateOf(false) }
    var addSourceMenu by remember { mutableStateOf(false) }
    var instructionsExpanded by rememberSaveable { mutableStateOf(false) }

    var editingProject by rememberSaveable { mutableStateOf(false) }
    var deletingProject by rememberSaveable { mutableStateOf(false) }
    var addingNote by rememberSaveable { mutableStateOf(false) }

    var viewingSourceId by rememberSaveable { mutableStateOf<Long?>(null) }
    var viewingSourceStartEdit by rememberSaveable { mutableStateOf(false) }
    var fullImagePath by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingSourceId by rememberSaveable { mutableStateOf<Long?>(null) }

    var renamingChatId by rememberSaveable { mutableStateOf<Long?>(null) }
    var deletingChatId by rememberSaveable { mutableStateOf<Long?>(null) }

    var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var cameraFilePath by rememberSaveable { mutableStateOf<String?>(null) }

    val photosLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES_PER_REQUEST),
    ) { uris ->
        if (uris.isNotEmpty()) vm.importFiles(uris)
    }
    val filesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) vm.importFiles(uris)
    }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { ok ->
        val uri = cameraUri
        val tempFile = cameraFilePath?.let(::File)
        cameraUri = null
        cameraFilePath = null
        if (ok && uri != null) {
            vm.importFiles(listOf(uri), listOfNotNull(tempFile))
        } else if (tempFile != null) {
            scope.launch(Dispatchers.IO) { runCatching { tempFile.delete() } }
        }
    }
    val launchDocumentScan = rememberDocumentScanLauncher(
        onSuppressBiometricLock = {
            (context.applicationContext as? NanoChatApp)?.container?.biometricLock?.suppressNextLock()
        },
        onScanned = { uris -> vm.importFiles(uris) },
        onError = { message -> scope.launch { snackbar.showSnackbar(message) } },
    )

    val enabledCount = remember(sources) { sources.count { it.enabled } }
    val chatSummaryByConvId = remember(sources) {
        sources
            .filter { it.isChatSummary && it.sourceConversationId != null }
            .associateBy { it.sourceConversationId!! }
    }

    val viewingSource = viewingSourceId?.let { id -> sources.firstOrNull { it.id == id } }
    val deletingSource = deletingSourceId?.let { id -> sources.firstOrNull { it.id == id } }
    val renamingChat = renamingChatId?.let { id -> conversations.firstOrNull { it.id == id } }
    val deletingChat = deletingChatId?.let { id -> conversations.firstOrNull { it.id == id } }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Column {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                        }
                    },
                    title = {
                        Column {
                            Text(
                                text = project?.name ?: "Notebook",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "$enabledCount/${sources.size} sources \u00b7 ${conversations.size} chats",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    actions = {
                        if (project != null) {
                            Box {
                                IconButton(onClick = { topMenu = true }) {
                                    Icon(Icons.Outlined.MoreVert, contentDescription = "More")
                                }
                                DropdownMenu(expanded = topMenu, onDismissRequest = { topMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text("Edit notebook") },
                                        onClick = {
                                            topMenu = false
                                            editingProject = true
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete notebook") },
                                        onClick = {
                                            topMenu = false
                                            deletingProject = true
                                        },
                                    )
                                }
                            }
                        }
                    },
                )
                val instructions = project?.instructions?.trim().orEmpty()
                if (instructions.isNotEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { instructionsExpanded = !instructionsExpanded },
                    ) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text(
                                text = "Instructions",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = instructions,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = if (instructionsExpanded) Int.MAX_VALUE else 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                PrimaryTabRow(selectedTabIndex = selectedTab) {
                    Tab(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        text = { Text("Sources (${sources.size})") },
                    )
                    Tab(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        text = { Text("Chats (${conversations.size})") },
                    )
                }
            }
        },
        floatingActionButton = {
            val currentProject = project
            if (currentProject != null) {
                if (selectedTab == 0) {
                    Box {
                        ExtendedFloatingActionButton(
                            onClick = { addSourceMenu = true },
                            icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                            text = { Text("Add source") },
                        )
                        DropdownMenu(
                            expanded = addSourceMenu,
                            onDismissRequest = { addSourceMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("Add note") },
                                leadingIcon = { Icon(Icons.Outlined.EditNote, contentDescription = null) },
                                onClick = {
                                    addSourceMenu = false
                                    addingNote = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Import file (PDF, text)") },
                                leadingIcon = { Icon(Icons.Outlined.Description, contentDescription = null) },
                                onClick = {
                                    addSourceMenu = false
                                    filesLauncher.launch(
                                        arrayOf(
                                            "application/pdf",
                                            "text/*",
                                            "application/json",
                                            "application/xml",
                                            "application/*",
                                        ),
                                    )
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Scan document") },
                                leadingIcon = { Icon(Icons.Outlined.DocumentScanner, contentDescription = null) },
                                onClick = {
                                    addSourceMenu = false
                                    launchDocumentScan()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Photo") },
                                leadingIcon = { Icon(Icons.Outlined.Image, contentDescription = null) },
                                onClick = {
                                    addSourceMenu = false
                                    photosLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                    )
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Camera") },
                                leadingIcon = { Icon(Icons.Outlined.PhotoCamera, contentDescription = null) },
                                onClick = {
                                    addSourceMenu = false
                                    scope.launch {
                                        val (file, uri) = withContext(Dispatchers.IO) {
                                            val f = File(context.cacheDir, "camera")
                                                .apply { mkdirs() }
                                                .let { File(it, "${System.nanoTime()}.jpg") }
                                            val u = FileProvider.getUriForFile(
                                                context,
                                                "${context.packageName}.files",
                                                f,
                                            )
                                            f to u
                                        }
                                        cameraFilePath = file.absolutePath
                                        cameraUri = uri
                                        cameraLauncher.launch(uri)
                                    }
                                },
                            )
                        }
                    }
                } else {
                    ExtendedFloatingActionButton(
                        onClick = { onNewChat(currentProject.id) },
                        icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                        text = { Text("New chat") },
                    )
                }
            }
        },
    ) { padding ->
        if (project == null) {
            Box(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
            }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            if (importing && selectedTab == 0) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (selectedTab == 0) {
                SourcesTabContent(
                    sources = sources,
                    syncingIds = syncingIds,
                    onToggleEnabled = { source, enabled -> vm.setSourceEnabled(source.id, enabled) },
                    onOpenSource = { source ->
                        if (source.isImage) {
                            source.path?.takeIf { it.isNotBlank() }?.let { fullImagePath = it }
                        } else {
                            viewingSourceStartEdit = false
                            viewingSourceId = source.id
                        }
                    },
                    onEditSource = { source ->
                        if (source.isImage) {
                            source.path?.takeIf { it.isNotBlank() }?.let { fullImagePath = it }
                        } else {
                            viewingSourceStartEdit = true
                            viewingSourceId = source.id
                        }
                    },
                    onRefreshSummary = { convId -> vm.refreshChatSummary(convId) },
                    onOpenChat = onOpenChat,
                    onDeleteSource = { source -> deletingSourceId = source.id },
                )
            } else {
                ProjectChatsTabContent(
                    conversations = conversations,
                    chatSummaryByConvId = chatSummaryByConvId,
                    syncingIds = syncingIds,
                    onOpenChat = onOpenChat,
                    onSyncNow = { convId -> vm.refreshChatSummary(convId) },
                    onTogglePin = { conv -> vm.setPinned(conv.id, !conv.pinned) },
                    onRename = { conv -> renamingChatId = conv.id },
                    onDelete = { conv -> deletingChatId = conv.id },
                )
            }
        }
    }

    if (addingNote) {
        AddNoteDialog(
            onDismiss = { addingNote = false },
            onSave = { title, body ->
                addingNote = false
                vm.addNote(title, body)
            },
        )
    }

    fullImagePath?.let { path ->
        FullImageDialog(path = path, onDismiss = { fullImagePath = null })
    }

    viewingSource?.let { source ->
        SourceViewerDialog(
            source = source,
            initialEditing = viewingSourceStartEdit,
            isSyncing = source.sourceConversationId != null && source.sourceConversationId in syncingIds,
            onDismiss = {
                viewingSourceId = null
                viewingSourceStartEdit = false
            },
            onSave = { title, text ->
                vm.updateSource(source.id, title, text)
            },
            onCopy = { text ->
                scope.launch {
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(source.title, text)))
                    snackbar.showSnackbar("Copied to clipboard.")
                }
            },
            onOpenChat = source.sourceConversationId?.let { convId ->
                {
                    viewingSourceId = null
                    viewingSourceStartEdit = false
                    onOpenChat(convId)
                }
            },
            onRefreshSummary = source.sourceConversationId?.let { convId ->
                { vm.refreshChatSummary(convId) }
            },
        )
    }

    deletingSource?.let { source ->
        AlertDialog(
            onDismissRequest = { deletingSourceId = null },
            title = { Text("Delete source?") },
            text = { Text("“${source.title}” will be removed from this notebook.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteSource(source.id)
                        deletingSourceId = null
                    },
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingSourceId = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    val currentProject = project
    if (editingProject && currentProject != null) {
        ProjectEditorDialog(
            initial = currentProject,
            onDismiss = { editingProject = false },
            onSave = { name, description, instructions ->
                editingProject = false
                vm.updateProject(name, description, instructions)
            },
        )
    }

    if (deletingProject && currentProject != null) {
        DeleteProjectDialog(
            overview = ProjectOverview(
                project = currentProject,
                sourceCount = sources.size,
                enabledSourceCount = enabledCount,
                chatCount = conversations.size,
            ),
            onDismiss = { deletingProject = false },
            onConfirm = {
                deletingProject = false
                vm.deleteProject(onDeleted = onBack)
            },
        )
    }

    renamingChat?.let { conv ->
        var title by rememberSaveable(conv.id) { mutableStateOf(conv.title) }
        AlertDialog(
            onDismissRequest = { renamingChatId = null },
            title = { Text("Rename chat") },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.renameChat(conv.id, title)
                        renamingChatId = null
                    },
                    enabled = title.isNotBlank(),
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingChatId = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    deletingChat?.let { conv ->
        AlertDialog(
            onDismissRequest = { deletingChatId = null },
            title = { Text("Delete chat?") },
            text = { Text("“${conv.title}” and all its messages will be deleted.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteChat(conv.id)
                        deletingChatId = null
                    },
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingChatId = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun SourcesTabContent(
    sources: List<ProjectSourceEntity>,
    syncingIds: Set<Long>,
    onToggleEnabled: (ProjectSourceEntity, Boolean) -> Unit,
    onOpenSource: (ProjectSourceEntity) -> Unit,
    onEditSource: (ProjectSourceEntity) -> Unit,
    onRefreshSummary: (Long) -> Unit,
    onOpenChat: (Long) -> Unit,
    onDeleteSource: (ProjectSourceEntity) -> Unit,
) {
    if (sources.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "No sources yet.\nAdd notes, PDFs, text files, or photos — chats in this notebook will also appear here as summaries.",
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(sources, key = { it.id }) { source ->
            val isSyncing = source.isChatSummary &&
                source.sourceConversationId != null &&
                source.sourceConversationId in syncingIds
            SourceCard(
                source = source,
                isSyncing = isSyncing,
                onToggleEnabled = { onToggleEnabled(source, it) },
                onClick = { onOpenSource(source) },
                onEdit = { onEditSource(source) },
                onRefreshSummary = source.sourceConversationId?.let { id -> { onRefreshSummary(id) } },
                onOpenChat = source.sourceConversationId?.let { id -> { onOpenChat(id) } },
                onDelete = { onDeleteSource(source) },
            )
        }
    }
}

@Composable
private fun SourceCard(
    source: ProjectSourceEntity,
    isSyncing: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onRefreshSummary: (() -> Unit)?,
    onOpenChat: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val tokenLabel = remember(source.kind, source.text, source.truncated) {
        val base = if (source.isImage) {
            "~$IMAGE_TOKENS tok"
        } else {
            val est = ((source.text?.length ?: 0) / PromptFormat.CHARS_PER_TOKEN).toInt()
            "~${formatTokenCount(est)} tok"
        }
        if (source.truncated) "$base \u00b7 truncated" else base
    }

    OutlinedCard(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (source.enabled) 1f else 0.65f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = source.enabled,
                onCheckedChange = onToggleEnabled,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SourceKindBadge(kind = source.kind)
                    if (isSyncing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                    Text(
                        text = tokenLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = source.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!source.isImage && !source.text.isNullOrBlank()) {
                    Text(
                        text = source.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (source.isImage) {
                Spacer(Modifier.width(4.dp))
                ImageThumb(
                    path = source.path,
                    size = 52.dp,
                    onClick = onClick,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Outlined.MoreVert, contentDescription = "More")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (source.isImage) "View" else "View / Edit") },
                        onClick = {
                            menu = false
                            if (source.isImage) onClick() else onEdit()
                        },
                    )
                    if (source.isChatSummary && onRefreshSummary != null) {
                        DropdownMenuItem(
                            text = { Text("Refresh summary") },
                            onClick = {
                                menu = false
                                onRefreshSummary()
                            },
                        )
                    }
                    if (source.isChatSummary && onOpenChat != null) {
                        DropdownMenuItem(
                            text = { Text("Open chat") },
                            onClick = {
                                menu = false
                                onOpenChat()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Delete") },
                        onClick = {
                            menu = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SourceKindBadge(kind: String) {
    val (label, container, content) = when (kind) {
        ProjectSourceEntity.KIND_CHAT_SUMMARY -> Triple(
            "Chat summary",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        ProjectSourceEntity.KIND_NOTE -> Triple(
            "Note",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
        )
        ProjectSourceEntity.KIND_IMAGE -> Triple(
            "Image",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
        )
        else -> Triple(
            "Document",
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = container,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun ProjectChatsTabContent(
    conversations: List<ConversationEntity>,
    chatSummaryByConvId: Map<Long, ProjectSourceEntity>,
    syncingIds: Set<Long>,
    onOpenChat: (Long) -> Unit,
    onSyncNow: (Long) -> Unit,
    onTogglePin: (ConversationEntity) -> Unit,
    onRename: (ConversationEntity) -> Unit,
    onDelete: (ConversationEntity) -> Unit,
) {
    if (conversations.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "No chats in this notebook yet.\nStart a chat grounded in your active sources.",
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 96.dp, top = 4.dp),
    ) {
        items(conversations, key = { it.id }) { conv ->
            ProjectChatRow(
                conv = conv,
                summary = chatSummaryByConvId[conv.id],
                syncing = conv.id in syncingIds,
                onClick = { onOpenChat(conv.id) },
                onSyncNow = { onSyncNow(conv.id) },
                onTogglePin = { onTogglePin(conv) },
                onRename = { onRename(conv) },
                onDelete = { onDelete(conv) },
            )
        }
    }
}

@Composable
private fun ProjectChatRow(
    conv: ConversationEntity,
    summary: ProjectSourceEntity?,
    syncing: Boolean,
    onClick: () -> Unit,
    onSyncNow: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val mode = NanoMode.parse(conv.mode).label +
        (if (conv.thinking) " \u00b7 thinking" else "") +
        (if (conv.webSearch) " \u00b7 web" else "")
    val relativeTime = DateUtils.getRelativeTimeSpanString(
        conv.updatedAt,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
    )

    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        overlineContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (conv.pinned) {
                    Icon(
                        imageVector = Icons.Filled.PushPin,
                        contentDescription = "Pinned",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = "$mode \u00b7 $relativeTime",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        headlineContent = {
            Text(
                text = conv.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = conv.preview.ifEmpty { "No messages" },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                SyncStatusPill(summary = summary, syncing = syncing)
            }
        },
        trailingContent = {
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Outlined.MoreVert, contentDescription = "More")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text("Sync summary now") },
                        onClick = {
                            menu = false
                            onSyncNow()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(if (conv.pinned) "Unpin" else "Pin") },
                        onClick = {
                            menu = false
                            onTogglePin()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Rename") },
                        onClick = {
                            menu = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete") },
                        onClick = {
                            menu = false
                            onDelete()
                        },
                    )
                }
            }
        },
    )
}

@Composable
private fun SyncStatusPill(
    summary: ProjectSourceEntity?,
    syncing: Boolean,
) {
    val (label, container, content) = when {
        syncing -> Triple(
            "Syncing\u2026",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
        )
        summary != null && summary.enabled -> Triple(
            "Summary active",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        summary != null -> Triple(
            "Summary muted",
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        else -> Triple(
            "Not synced",
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = container,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (syncing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.5.dp,
                    color = content,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = content,
            )
        }
    }
}

@Composable
private fun AddNoteDialog(
    onDismiss: () -> Unit,
    onSave: (title: String, body: String) -> Unit,
) {
    var title by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add note") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text("Note") },
                    placeholder = { Text("Write facts, references, or context\u2026") },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(title.trim(), body.trim()) },
                enabled = body.isNotBlank(),
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun SourceViewerDialog(
    source: ProjectSourceEntity,
    initialEditing: Boolean,
    isSyncing: Boolean,
    onDismiss: () -> Unit,
    onSave: (title: String, text: String) -> Unit,
    onCopy: (String) -> Unit,
    onOpenChat: (() -> Unit)?,
    onRefreshSummary: (() -> Unit)?,
) {
    var editing by rememberSaveable(source.id) { mutableStateOf(initialEditing) }
    var title by rememberSaveable(source.id, source.title) { mutableStateOf(source.title) }
    var body by remember(source.id, source.text) { mutableStateOf(source.text.orEmpty()) }
    val isDocument = source.kind == ProjectSourceEntity.KIND_DOCUMENT

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SourceKindBadge(kind = source.kind)
                    if (isSyncing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (!editing && !source.text.isNullOrBlank()) {
                        IconButton(
                            onClick = { onCopy(source.text) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ContentCopy,
                                contentDescription = "Copy",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
                if (!editing) {
                    Text(
                        text = source.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        text = {
            if (editing) {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("Title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!isDocument) {
                        OutlinedTextField(
                            value = body,
                            onValueChange = { body = it },
                            label = { Text("Content") },
                            minLines = 5,
                            maxLines = 12,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        SelectionContainer {
                            Text(
                                text = source.text.orEmpty().ifBlank { "(Empty)" },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    if (source.isChatSummary && (onOpenChat != null || onRefreshSummary != null)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (onOpenChat != null) {
                                TextButton(onClick = onOpenChat) {
                                    Text("Open chat")
                                }
                            }
                            if (onRefreshSummary != null) {
                                TextButton(onClick = onRefreshSummary, enabled = !isSyncing) {
                                    Icon(
                                        imageVector = Icons.Outlined.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("Refresh summary")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (editing) {
                TextButton(
                    onClick = {
                        val finalBody = if (isDocument) source.text.orEmpty() else body.trim()
                        onSave(title.trim(), finalBody)
                        editing = false
                    },
                    enabled = title.isNotBlank() && (isDocument || body.isNotBlank()),
                ) {
                    Text("Save")
                }
            } else {
                TextButton(onClick = { editing = true }) {
                    Text(if (isDocument) "Rename" else "Edit")
                }
            }
        },
        dismissButton = {
            if (editing) {
                TextButton(
                    onClick = {
                        title = source.title
                        body = source.text.orEmpty()
                        editing = false
                    },
                ) {
                    Text("Cancel")
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
        },
    )
}
