package dev.nanochat.ui.code

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderSpecial
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nanochat.ai.CodeInteractionMode
import dev.nanochat.data.CodeWorkspaceEntity
import dev.nanochat.data.CodeWorkspaceOverview
import dev.nanochat.data.ConversationEntity
import kotlinx.coroutines.launch

@Composable
fun CodeHomeContent(
    workspaces: List<CodeWorkspaceOverview>,
    sessions: List<ConversationEntity>,
    query: String,
    onNewManagedWorkspace: suspend (name: String, description: String) -> Result<CodeWorkspaceEntity>,
    onLinkSafFolder: (uri: Uri, displayName: String) -> Unit,
    onRenameWorkspace: suspend (id: Long, name: String, description: String) -> Result<Unit>,
    onDeleteWorkspace: (id: Long) -> Unit,
    onOpenWorkspaceSession: (workspaceId: Long) -> Unit,
    onOpenSession: (id: Long, query: String?) -> Unit,
    onTogglePinSession: (id: Long, pinned: Boolean) -> Unit,
    onRenameSession: (id: Long, title: String) -> Unit,
    onDeleteSession: (id: Long) -> Unit,
    onSuppressBiometricLock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val trimmedQuery = query.trim()

    var showNewWorkspaceDialog by rememberSaveable { mutableStateOf(false) }
    var scrollToWorkspaceId by rememberSaveable { mutableStateOf<Long?>(null) }
    var editingWorkspace by remember { mutableStateOf<CodeWorkspaceEntity?>(null) }
    var deletingWorkspace by remember { mutableStateOf<CodeWorkspaceOverview?>(null) }
    var renamingSession by remember { mutableStateOf<ConversationEntity?>(null) }
    var deletingSession by remember { mutableStateOf<ConversationEntity?>(null) }
    val workspacesRowState = rememberLazyListState()

    val linkFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            val displayName = resolveSafTreeDisplayName(context, treeUri)
            onLinkSafFolder(treeUri, displayName)
        }
    }

    val workspaceById = remember(workspaces) {
        workspaces.associate { it.workspace.id to it.workspace }
    }

    val filteredWorkspaces = remember(workspaces, trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            workspaces
        } else {
            workspaces.filter {
                it.workspace.name.contains(trimmedQuery, ignoreCase = true) ||
                    it.workspace.description.contains(trimmedQuery, ignoreCase = true)
            }
        }
    }

    LaunchedEffect(filteredWorkspaces, scrollToWorkspaceId) {
        val targetId = scrollToWorkspaceId ?: return@LaunchedEffect
        val index = filteredWorkspaces.indexOfFirst { it.workspace.id == targetId }
        if (index >= 0) {
            workspacesRowState.animateScrollToItem(index)
            scrollToWorkspaceId = null
        }
    }

    val filteredSessions = remember(sessions, trimmedQuery, workspaceById) {
        if (trimmedQuery.isEmpty()) {
            sessions
        } else {
            sessions.filter { session ->
                val wsName = session.workspaceId?.let { workspaceById[it]?.name }.orEmpty()
                session.title.contains(trimmedQuery, ignoreCase = true) ||
                    session.preview.contains(trimmedQuery, ignoreCase = true) ||
                    wsName.contains(trimmedQuery, ignoreCase = true)
            }
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item(key = "workspaces_header") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Workspaces",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = { showNewWorkspaceDialog = true },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Outlined.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("New workspace")
                    }
                    OutlinedButton(
                        onClick = {
                            onSuppressBiometricLock()
                            linkFolderLauncher.launch(null)
                        },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Link folder")
                    }
                }
            }
        }

        if (filteredWorkspaces.isNotEmpty()) {
            item(key = "workspaces_strip") {
                LazyRow(
                    state = workspacesRowState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(filteredWorkspaces, key = { it.workspace.id }) { overview ->
                        WorkspaceOverviewCard(
                            overview = overview,
                            onOpen = { onOpenWorkspaceSession(overview.workspace.id) },
                            onRename = { editingWorkspace = overview.workspace },
                            onDelete = { deletingWorkspace = overview },
                        )
                    }
                }
            }
        } else if (trimmedQuery.isEmpty()) {
            item(key = "workspaces_empty_hint") {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "Create an in-app workspace or link a device folder to browse files, edit code, run Python, and delegate tasks to subagents.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        item(key = "sessions_header") {
            Text(
                text = "Code Sessions",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            )
        }

        if (filteredSessions.isEmpty()) {
            item(key = "sessions_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 32.dp, vertical = 36.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (trimmedQuery.isNotEmpty()) {
                            "No matching code sessions"
                        } else {
                            "No code sessions yet.\nStart a new Code session or tap a workspace above."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            items(filteredSessions, key = { it.id }) { session ->
                CodeSessionRow(
                    session = session,
                    workspace = session.workspaceId?.let { workspaceById[it] },
                    onClick = { onOpenSession(session.id, trimmedQuery.takeIf { it.isNotEmpty() }) },
                    onTogglePin = { onTogglePinSession(session.id, !session.pinned) },
                    onRename = { renamingSession = session },
                    onDelete = { deletingSession = session },
                )
            }
        }
    }

    if (showNewWorkspaceDialog) {
        WorkspaceEditorDialog(
            initial = null,
            onDismiss = { showNewWorkspaceDialog = false },
            onSave = { name, desc ->
                onNewManagedWorkspace(name, desc).map { created ->
                    scrollToWorkspaceId = created.id
                    showNewWorkspaceDialog = false
                }
            },
        )
    }

    editingWorkspace?.let { target ->
        WorkspaceEditorDialog(
            initial = target,
            onDismiss = { editingWorkspace = null },
            onSave = { name, desc ->
                onRenameWorkspace(target.id, name, desc).map {
                    editingWorkspace = null
                }
            },
        )
    }

    deletingWorkspace?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingWorkspace = null },
            title = { Text(if (target.workspace.isSaf) "Unlink folder?" else "Delete workspace?") },
            text = {
                Text(
                    if (target.workspace.isSaf) {
                        "Remove “${target.workspace.name}” from NanoChat? Your files on device storage will not be deleted."
                    } else {
                        "Delete “${target.workspace.name}” and all files stored inside this managed workspace?"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingWorkspace = null
                        onDeleteWorkspace(target.workspace.id)
                    },
                ) {
                    Text(if (target.workspace.isSaf) "Unlink" else "Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingWorkspace = null }) { Text("Cancel") }
            },
        )
    }

    renamingSession?.let { target ->
        var draftTitle by rememberSaveable(target.id) { mutableStateOf(target.title) }
        AlertDialog(
            onDismissRequest = { renamingSession = null },
            title = { Text("Rename session") },
            text = {
                OutlinedTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = draftTitle.isNotBlank(),
                    onClick = {
                        val clean = draftTitle.trim()
                        renamingSession = null
                        onRenameSession(target.id, clean)
                    },
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingSession = null }) { Text("Cancel") }
            },
        )
    }

    deletingSession?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingSession = null },
            title = { Text("Delete code session?") },
            text = { Text("Delete “${target.title}”? Workspace files remain intact.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingSession = null
                        onDeleteSession(target.id)
                    },
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingSession = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun WorkspaceOverviewCard(
    overview: CodeWorkspaceOverview,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val ws = overview.workspace
    var menuOpen by remember { mutableStateOf(false) }

    OutlinedCard(
        onClick = onOpen,
        modifier = Modifier.width(210.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (ws.isSaf) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    modifier = Modifier.size(34.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (ws.isSaf) Icons.Outlined.FolderOpen else Icons.Outlined.FolderSpecial,
                            contentDescription = null,
                            tint = if (ws.isSaf) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = ws.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = (if (ws.isSaf) "Linked" else "Managed") +
                            " · " +
                            if (overview.sessionCount == 1) "1 session" else "${overview.sessionCount} sessions",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Outlined.MoreVert, "Workspace actions", modifier = Modifier.size(18.dp))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                            onClick = {
                                menuOpen = false
                                onRename()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(if (ws.isSaf) "Unlink" else "Delete") },
                            leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            },
                        )
                    }
                }
            }

            if (ws.description.isNotBlank()) {
                Text(
                    text = ws.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Spacer(Modifier.height(2.dp))
            }
        }
    }
}

@Composable
private fun CodeSessionRow(
    session: ConversationEntity,
    workspace: CodeWorkspaceEntity?,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val mode = remember(session.codeInteractionMode) {
        CodeInteractionMode.parse(session.codeInteractionMode)
    }
    val relativeTime = DateUtils.getRelativeTimeSpanString(
        session.updatedAt,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
    ).toString()

    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        leadingContent = {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Outlined.Code,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        },
        overlineContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Text(
                        text = mode.label,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
                if (workspace != null) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ) {
                        Text(
                            text = workspace.name,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
                if (session.pinned) {
                    Icon(
                        imageVector = Icons.Filled.PushPin,
                        contentDescription = "Pinned",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp),
                    )
                }
                Text(
                    text = relativeTime,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        },
        headlineContent = {
            Text(
                text = session.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = if (session.preview.isNotBlank()) {
            {
                Text(
                    text = session.preview,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else null,
        trailingContent = {
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Outlined.MoreVert, "More")
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(if (session.pinned) "Unpin" else "Pin") },
                        leadingIcon = {
                            Icon(
                                if (session.pinned) Icons.Outlined.PushPin else Icons.Filled.PushPin,
                                null,
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onTogglePin()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Rename") },
                        leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                        onClick = {
                            menuOpen = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete") },
                        leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                    )
                }
            }
        },
    )
}

@Composable
internal fun WorkspaceEditorDialog(
    initial: CodeWorkspaceEntity?,
    onDismiss: () -> Unit,
    onSave: suspend (name: String, description: String) -> Result<Unit>,
) {
    var name by rememberSaveable(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var description by rememberSaveable(initial?.id) { mutableStateOf(initial?.description.orEmpty()) }
    var nameError by rememberSaveable(initial?.id) { mutableStateOf<String?>(null) }
    var saveError by rememberSaveable(initial?.id) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(if (initial == null) "New workspace" else "Rename workspace") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        if (it.isNotBlank()) nameError = null
                        saveError = null
                    },
                    label = { Text("Name") },
                    placeholder = { Text("My App") },
                    singleLine = true,
                    enabled = !saving,
                    isError = nameError != null,
                    supportingText = nameError?.let { msg -> { Text(msg) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = {
                        description = it
                        saveError = null
                    },
                    label = { Text("Description (optional)") },
                    minLines = 1,
                    maxLines = 3,
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                )
                saveError?.let { err ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = {
                    val cleanName = name.trim()
                    if (cleanName.isEmpty()) {
                        nameError = "Enter a workspace name."
                        saveError = null
                        return@TextButton
                    }
                    nameError = null
                    saveError = null
                    saving = true
                    scope.launch {
                        val result = onSave(cleanName, description.trim())
                        saving = false
                        result.onFailure { e ->
                            saveError = e.message?.takeIf { it.isNotBlank() }
                                ?: "Couldn't save workspace."
                        }
                    }
                },
            ) {
                Text(if (saving) "Saving…" else "Save")
            }
        },
        dismissButton = {
            TextButton(
                enabled = !saving,
                onClick = onDismiss,
            ) {
                Text("Cancel")
            }
        },
    )
}

internal fun resolveSafTreeDisplayName(context: Context, treeUri: Uri): String {
    val queried = runCatching {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        context.contentResolver.query(
            docUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()
    if (!queried.isNullOrBlank()) return queried
    val rawDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull().orEmpty()
    val fromDocId = rawDocId.substringAfterLast(':').substringAfterLast('/').trim()
    if (fromDocId.isNotEmpty()) return fromDocId
    return treeUri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.ifBlank { null }
        ?: "Linked folder"
}
