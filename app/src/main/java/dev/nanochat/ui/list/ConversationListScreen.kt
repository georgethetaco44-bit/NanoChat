package dev.nanochat.ui.list

import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.nanochat.AppContainer
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.NanoMode
import dev.nanochat.data.CodeWorkspaceEntity
import dev.nanochat.data.CodeWorkspaceOverview
import dev.nanochat.data.ConversationEntity
import dev.nanochat.data.ProjectOverview
import dev.nanochat.data.SavedMiniApp
import dev.nanochat.ui.code.CodeHomeContent
import dev.nanochat.ui.common.MiniAppDialog
import dev.nanochat.ui.projects.DeleteProjectDialog
import dev.nanochat.ui.projects.ProjectEditorDialog
import dev.nanochat.ui.projects.ProjectListContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ConversationListViewModel(private val c: AppContainer) : ViewModel() {
    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    val conversations = _query
        .debounce { if (it.isBlank()) 0L else 150L }
        .distinctUntilChanged()
        .flatMapLatest { c.repo.searchChats(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    val codeSessions = _query
        .debounce { if (it.isBlank()) 0L else 150L }
        .distinctUntilChanged()
        .flatMapLatest { c.repo.searchCodeSessions(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val workspaces: StateFlow<List<CodeWorkspaceOverview>> = c.codeWorkspaces.workspaces
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val projects: StateFlow<List<ProjectOverview>?> = c.projects.projects
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val savedApps: StateFlow<List<SavedMiniApp>> = c.savedMiniApps.apps

    fun setQuery(q: String) {
        _query.value = q
    }

    fun suppressBiometricLock() {
        c.biometricLock.suppressNextLock()
    }

    fun setPinned(id: Long, pinned: Boolean) = viewModelScope.launch { c.repo.setPinned(id, pinned) }
    fun rename(id: Long, title: String) = viewModelScope.launch { c.repo.rename(id, title) }
    fun delete(id: Long) = viewModelScope.launch {
        c.notebookSync.cancelForConversation(id)
        c.repo.delete(id)
        c.turnSnapshots.deleteForConversation(id)
        runCatching { dev.nanochat.widget.NanoWidget.refresh(c.appContext) }
    }

    suspend fun createManagedWorkspace(name: String, description: String): Result<CodeWorkspaceEntity> =
        viewModelScope.async {
            try {
                val cleanName = name.trim()
                require(cleanName.isNotEmpty()) { "Workspace name is required." }
                Result.success(c.codeWorkspaces.createManagedWorkspace(cleanName, description))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }.await()

    fun linkSafWorkspace(uri: Uri, displayName: String) = viewModelScope.launch {
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            c.appContext.contentResolver.takePersistableUriPermission(uri, flags)
        }
        c.codeWorkspaces.linkSafWorkspace(uri.toString(), displayName)
    }

    suspend fun renameWorkspace(id: Long, name: String, description: String): Result<Unit> =
        viewModelScope.async {
            try {
                c.codeWorkspaces.renameWorkspace(id, name, description)
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }.await()

    fun deleteWorkspace(id: Long) = viewModelScope.launch {
        c.codeWorkspaces.deleteWorkspace(id)
    }

    fun createProject(
        name: String,
        description: String,
        instructions: String,
        onCreated: (Long) -> Unit,
    ) = viewModelScope.launch {
        c.projects.createProject(name, description, instructions)?.let(onCreated)
    }

    fun updateProject(id: Long, name: String, description: String, instructions: String) =
        viewModelScope.launch {
            c.projects.updateProject(id, name, description, instructions)
        }

    fun deleteProject(id: Long) = viewModelScope.launch {
        c.projects.observeProjectConversations(id).first().forEach {
            c.notebookSync.cancelForConversation(it.id)
        }
        c.projects.deleteProject(id)
        runCatching { dev.nanochat.widget.NanoWidget.refresh(c.appContext) }
    }

    fun renameSavedApp(id: String, title: String) = viewModelScope.launch(Dispatchers.IO) {
        c.savedMiniApps.rename(id, title)
    }

    fun deleteSavedApp(id: String) = viewModelScope.launch(Dispatchers.IO) {
        c.savedMiniApps.delete(id)
    }

    fun miniAppCard(app: SavedMiniApp): ActionCard = c.savedMiniApps.toActionCard(app)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationListScreen(
    vm: ConversationListViewModel,
    onOpen: (Long) -> Unit,
    onNew: () -> Unit,
    onOpenProject: (Long) -> Unit = {},
    onSettings: () -> Unit,
    onOpenMatch: (Long, String?) -> Unit = { id, _ -> onOpen(id) },
    onNewIncognito: () -> Unit = {},
    onOpenCodeSession: (Long, String?) -> Unit = { id, _ -> onOpen(id) },
    onNewCodeSession: (workspaceId: Long?, buildApp: Boolean) -> Unit = { _, _ -> onNew() },
    onOpenSourceConversation: (Long) -> Unit = onOpen,
) {
    val conversations by vm.conversations.collectAsStateWithLifecycle()
    val codeSessions by vm.codeSessions.collectAsStateWithLifecycle()
    val workspaces by vm.workspaces.collectAsStateWithLifecycle()
    val projects by vm.projects.collectAsStateWithLifecycle()
    val savedApps by vm.savedApps.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var searching by rememberSaveable { mutableStateOf(false) }
    if (query.isNotEmpty() && !searching) {
        searching = true
    }
    BackHandler(enabled = searching) {
        searching = false
        vm.setQuery("")
    }

    var renamingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var deletingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var showNewProject by rememberSaveable { mutableStateOf(false) }
    var editingProjectId by rememberSaveable { mutableStateOf<Long?>(null) }
    var deletingProjectId by rememberSaveable { mutableStateOf<Long?>(null) }
    var runningApp by remember { mutableStateOf<SavedMiniApp?>(null) }
    var renamingAppId by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingAppId by rememberSaveable { mutableStateOf<String?>(null) }

    val list = conversations
    val renaming = list?.firstOrNull { it.id == renamingId }
    val deleting = list?.firstOrNull { it.id == deletingId }
    val editingProject = projects?.firstOrNull { it.project.id == editingProjectId }?.project
    val deletingProject = projects?.firstOrNull { it.project.id == deletingProjectId }
    val renamingApp = savedApps.firstOrNull { it.id == renamingAppId }
    val deletingApp = savedApps.firstOrNull { it.id == deletingAppId }
    val projectNames = remember(projects) {
        projects.orEmpty().associate { it.project.id to it.project.name }
    }

    Scaffold(
        topBar = {
            if (searching) {
                val focusRequester = remember { FocusRequester() }
                LaunchedEffect(Unit) { focusRequester.requestFocus() }
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { searching = false; vm.setQuery("") }) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close search")
                        }
                    },
                    title = {
                        TextField(
                            value = query,
                            onValueChange = { vm.setQuery(it) },
                            placeholder = {
                                Text(
                                    when (tab) {
                                        0 -> "Search chats…"
                                        1 -> "Search code…"
                                        2 -> "Search notebooks…"
                                        else -> "Search mini-apps…"
                                    },
                                )
                            },
                            singleLine = true,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                                disabledIndicatorColor = Color.Transparent,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester),
                        )
                    },
                    actions = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { vm.setQuery("") }) {
                                Icon(Icons.Outlined.Close, "Clear search")
                            }
                        }
                    },
                )
            } else {
                TopAppBar(
                    title = { Text("NanoChat") },
                    actions = {
                        if (tab == 0) {
                            IconButton(onClick = onNewIncognito) {
                                Icon(Icons.Outlined.VisibilityOff, "Temporary chat")
                            }
                        }
                        IconButton(onClick = { searching = true }) { Icon(Icons.Outlined.Search, "Search") }
                        IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, "Settings") }
                    },
                )
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.AutoMirrored.Outlined.Chat, contentDescription = null) },
                    label = { Text("Chats") },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Outlined.Code, contentDescription = null) },
                    label = { Text("Code") },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.AutoMirrored.Outlined.MenuBook, contentDescription = null) },
                    label = { Text("Notebooks") },
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tab = 3 },
                    icon = { Icon(Icons.Outlined.Widgets, contentDescription = null) },
                    label = { Text("Apps") },
                )
            }
        },
        floatingActionButton = {
            when (tab) {
                0 -> ExtendedFloatingActionButton(
                    onClick = onNew,
                    icon = { Icon(Icons.Outlined.Add, null) },
                    text = { Text("New chat") },
                )
                1 -> ExtendedFloatingActionButton(
                    onClick = { onNewCodeSession(null, false) },
                    icon = { Icon(Icons.Outlined.Add, null) },
                    text = { Text("New session") },
                )
                2 -> ExtendedFloatingActionButton(
                    onClick = { showNewProject = true },
                    icon = { Icon(Icons.Outlined.Add, null) },
                    text = { Text("New notebook") },
                )
                else -> ExtendedFloatingActionButton(
                    onClick = { onNewCodeSession(null, true) },
                    icon = { Icon(Icons.Outlined.Add, null) },
                    text = { Text("Build app") },
                )
            }
        },
    ) { padding ->
        when (tab) {
            0 -> when {
                list == null -> Unit
                list.isEmpty() -> Box(Modifier.padding(padding).fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        if (query.isNotBlank()) {
                            "No matching chats"
                        } else {
                            "No chats yet.\nStart one with Gemini Nano — everything stays on this phone."
                        },
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> LazyColumn(Modifier.padding(padding), contentPadding = PaddingValues(bottom = 96.dp)) {
                    items(list, key = { it.id }) { conv ->
                        ConversationRow(
                            conv = conv,
                            projectName = conv.projectId?.let { projectNames[it] },
                            onClick = { onOpenMatch(conv.id, query.trim().ifBlank { null }) },
                            onTogglePin = { vm.setPinned(conv.id, !conv.pinned) },
                            onRename = { renamingId = conv.id },
                            onDelete = { deletingId = conv.id },
                        )
                    }
                }
            }
            1 -> CodeHomeContent(
                workspaces = workspaces,
                sessions = codeSessions.orEmpty(),
                query = query,
                onNewManagedWorkspace = vm::createManagedWorkspace,
                onLinkSafFolder = vm::linkSafWorkspace,
                onRenameWorkspace = vm::renameWorkspace,
                onDeleteWorkspace = vm::deleteWorkspace,
                onOpenWorkspaceSession = { wsId -> onNewCodeSession(wsId, false) },
                onOpenSession = onOpenCodeSession,
                onTogglePinSession = vm::setPinned,
                onRenameSession = vm::rename,
                onDeleteSession = vm::delete,
                onSuppressBiometricLock = vm::suppressBiometricLock,
                modifier = Modifier.padding(padding).fillMaxSize(),
            )
            2 -> ProjectListContent(
                projects = projects,
                query = query,
                onOpenProject = onOpenProject,
                onEditProject = { editingProjectId = it.id },
                onDeleteProject = { deletingProjectId = it.project.id },
                modifier = Modifier.padding(padding).fillMaxSize(),
            )
            else -> {
                val appQuery = query.trim()
                val filteredApps = remember(savedApps, appQuery) {
                    if (appQuery.isEmpty()) {
                        savedApps
                    } else {
                        savedApps.filter { it.title.contains(appQuery, ignoreCase = true) }
                    }
                }
                if (filteredApps.isEmpty()) {
                    Box(Modifier.padding(padding).fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text(
                            if (appQuery.isNotEmpty()) {
                                "No matching mini-apps"
                            } else {
                                "No saved mini-apps yet.\nUse Code mode to build an offline calculator or tool, then tap Bookmark to save it here."
                            },
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(Modifier.padding(padding), contentPadding = PaddingValues(bottom = 96.dp)) {
                        items(filteredApps, key = { it.id }) { app ->
                            SavedAppRow(
                                app = app,
                                onRun = { runningApp = app },
                                onRename = { renamingAppId = app.id },
                                onOpenSourceChat = app.sourceConversationId?.let { sourceId -> { onOpenSourceConversation(sourceId) } },
                                onDelete = { deletingAppId = app.id },
                            )
                        }
                    }
                }
            }
        }
    }

    renaming?.let { conv ->
        var title by rememberSaveable(conv.id) { mutableStateOf(conv.title) }
        AlertDialog(
            onDismissRequest = { renamingId = null },
            title = { Text("Rename chat") },
            text = { OutlinedTextField(title, { title = it }, singleLine = true) },
            confirmButton = {
                TextButton(
                    onClick = { vm.rename(conv.id, title); renamingId = null },
                    enabled = title.isNotBlank(),
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renamingId = null }) { Text("Cancel") } },
        )
    }
    deleting?.let { conv ->
        AlertDialog(
            onDismissRequest = { deletingId = null },
            title = { Text("Delete chat?") },
            text = { Text("“${conv.title}” and all its messages will be deleted.") },
            confirmButton = { TextButton(onClick = { vm.delete(conv.id); deletingId = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deletingId = null }) { Text("Cancel") } },
        )
    }
    if (showNewProject) {
        ProjectEditorDialog(
            initial = null,
            onDismiss = { showNewProject = false },
            onSave = { name, description, instructions ->
                showNewProject = false
                vm.createProject(name, description, instructions) { newId ->
                    onOpenProject(newId)
                }
            },
        )
    }
    editingProject?.let { proj ->
        ProjectEditorDialog(
            initial = proj,
            onDismiss = { editingProjectId = null },
            onSave = { name, description, instructions ->
                editingProjectId = null
                vm.updateProject(proj.id, name, description, instructions)
            },
        )
    }
    deletingProject?.let { overview ->
        DeleteProjectDialog(
            overview = overview,
            onDismiss = { deletingProjectId = null },
            onConfirm = {
                deletingProjectId = null
                vm.deleteProject(overview.project.id)
            },
        )
    }
    runningApp?.let { app ->
        MiniAppDialog(
            card = vm.miniAppCard(app),
            isSaved = true,
            onToggleSave = {
                vm.deleteSavedApp(app.id)
                runningApp = null
            },
            onDismiss = { runningApp = null },
        )
    }
    renamingApp?.let { app ->
        var title by rememberSaveable(app.id) { mutableStateOf(app.title) }
        AlertDialog(
            onDismissRequest = { renamingAppId = null },
            title = { Text("Rename mini-app") },
            text = { OutlinedTextField(title, { title = it }, singleLine = true) },
            confirmButton = {
                TextButton(
                    onClick = { vm.renameSavedApp(app.id, title); renamingAppId = null },
                    enabled = title.isNotBlank(),
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renamingAppId = null }) { Text("Cancel") } },
        )
    }
    deletingApp?.let { app ->
        AlertDialog(
            onDismissRequest = { deletingAppId = null },
            title = { Text("Delete mini-app?") },
            text = { Text("“${app.title}” will be removed from your saved mini-apps.") },
            confirmButton = { TextButton(onClick = { vm.deleteSavedApp(app.id); deletingAppId = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deletingAppId = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SavedAppRow(
    app: SavedMiniApp,
    onRun: () -> Unit,
    onRename: () -> Unit,
    onOpenSourceChat: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val updatedLabel = DateUtils.getRelativeTimeSpanString(
        app.updatedAt,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
    )
    ListItem(
        modifier = Modifier.clickable(onClick = onRun),
        leadingContent = {
            Icon(
                imageVector = Icons.Outlined.Widgets,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        headlineContent = { Text(app.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(
                text = "Offline mini-app · $updatedLabel",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Run") }, onClick = { menu = false; onRun() })
                    DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; onRename() })
                    if (onOpenSourceChat != null) {
                        DropdownMenuItem(
                            text = { Text("Open source chat") },
                            onClick = { menu = false; onOpenSourceChat() },
                        )
                    }
                    DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; onDelete() })
                }
            }
        },
    )
}

@Composable
private fun ConversationRow(
    conv: ConversationEntity,
    projectName: String?,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val mode = NanoMode.parse(conv.mode).label +
        (if (conv.thinking) " · thinking" else "") +
        (if (conv.webSearch) " · web" else "")
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        headlineContent = { Text(conv.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(conv.preview.ifEmpty { "No messages" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
        },
        overlineContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (conv.pinned) {
                    Icon(
                        Icons.Filled.PushPin,
                        contentDescription = "Pinned",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                if (!projectName.isNullOrBlank()) {
                    Icon(
                        Icons.AutoMirrored.Outlined.MenuBook,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = projectName,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text("·", maxLines = 1)
                }
                Text(
                    text = "$mode · " + DateUtils.getRelativeTimeSpanString(conv.updatedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailingContent = {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (conv.pinned) "Unpin" else "Pin") },
                        onClick = { menu = false; onTogglePin() },
                    )
                    DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; onRename() })
                    DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; onDelete() })
                }
            }
        },
    )
}
