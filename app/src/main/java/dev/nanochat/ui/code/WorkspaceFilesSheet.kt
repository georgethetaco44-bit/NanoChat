package dev.nanochat.ui.code

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderSpecial
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Preview
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.sandbox.CodeExecutionResult
import dev.nanochat.code.workspace.CodePathPolicy
import dev.nanochat.code.workspace.WorkspaceFileEntry
import dev.nanochat.data.CodeWorkspaceEntity
import dev.nanochat.ui.common.MiniAppDialog
import dev.nanochat.ui.common.SvgChartDialog
import java.util.Locale

data class PythonRunUiState(
    val path: String,
    val running: Boolean = false,
    val result: CodeExecutionResult? = null,
    val error: String? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceFilesSheet(
    workspace: CodeWorkspaceEntity?,
    files: List<WorkspaceFileEntry>,
    pythonRunState: PythonRunUiState?,
    onReadFile: suspend (String) -> String?,
    onSaveFile: (path: String, content: String) -> Unit,
    onCreateFile: (path: String, content: String) -> Unit,
    onDeleteFile: (path: String) -> Unit,
    onImportFiles: (List<Uri>) -> Unit,
    onImportZip: (Uri) -> Unit,
    onExportZip: (Uri) -> Unit,
    onRefresh: () -> Unit,
    onRunPythonFile: (String) -> Unit,
    onClearPythonRunResult: () -> Unit,
    onSuppressBiometricLock: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedPath by rememberSaveable { mutableStateOf<String?>(null) }
    var loadedContent by remember { mutableStateOf<String?>(null) }
    var loadingFile by remember { mutableStateOf(false) }
    var editMode by rememberSaveable(selectedPath) { mutableStateOf(false) }
    var draftContent by remember(selectedPath) { mutableStateOf("") }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var confirmingDeletePath by remember { mutableStateOf<String?>(null) }
    var previewHtmlCard by remember { mutableStateOf<ActionCard?>(null) }
    var previewSvgCard by remember { mutableStateOf<ActionCard?>(null) }

    val importFilesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) onImportFiles(uris)
    }
    val importZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onImportZip(uri)
    }
    val exportZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) onExportZip(uri)
    }

    LaunchedEffect(selectedPath, files) {
        val path = selectedPath
        if (path == null) {
            loadedContent = null
            loadingFile = false
            return@LaunchedEffect
        }
        loadingFile = true
        val content = onReadFile(path)
        loadedContent = content
        if (!editMode) {
            draftContent = content.orEmpty()
        }
        loadingFile = false
    }

    val filteredFiles = remember(files, searchQuery) {
        val q = searchQuery.trim()
        val nonDirs = files.filter { !it.isDirectory }
        val sorted = nonDirs.sortedBy { it.path.lowercase(Locale.ROOT) }
        if (q.isEmpty()) sorted else sorted.filter { it.path.contains(q, ignoreCase = true) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (selectedPath == null) {
                WorkspaceFilesHeader(
                    workspace = workspace,
                    fileCount = files.count { !it.isDirectory },
                    onNewFile = { showNewFileDialog = true },
                    onImportFiles = {
                        onSuppressBiometricLock()
                        importFilesLauncher.launch(arrayOf("*/*"))
                    },
                    onImportZip = {
                        onSuppressBiometricLock()
                        importZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                    },
                    onExportZip = {
                        onSuppressBiometricLock()
                        val slug = (workspace?.name ?: "workspace")
                            .lowercase(Locale.ROOT)
                            .replace(Regex("[^a-z0-9_-]+"), "-")
                            .trim('-')
                            .ifEmpty { "workspace" }
                        exportZipLauncher.launch("$slug.zip")
                    },
                    onRefresh = onRefresh,
                )

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Filter files by path…") },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Outlined.Close, contentDescription = "Clear filter")
                            }
                        }
                    } else null,
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                HorizontalDivider()

                if (filteredFiles.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (searchQuery.isNotBlank()) {
                                "No files match “${searchQuery.trim()}”."
                            } else {
                                "This workspace is empty.\nCreate a new file, import files/ZIP, or ask Nano to build something."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 460.dp),
                        contentPadding = PaddingValues(bottom = 12.dp),
                    ) {
                        items(filteredFiles, key = { it.path }) { entry ->
                            ListItem(
                                modifier = Modifier.clickable {
                                    editMode = false
                                    selectedPath = entry.path
                                },
                                leadingContent = {
                                    Icon(
                                        imageVector = fileIconForPath(entry.path),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = entry.path.substringAfterLast('/'),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = {
                                    val dir = entry.path.substringBeforeLast('/', "")
                                    val meta = buildList {
                                        if (dir.isNotEmpty()) add(dir)
                                        add(formatFileSize(entry.sizeBytes))
                                    }.joinToString(" · ")
                                    Text(
                                        text = meta,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }
            } else {
                val path = selectedPath!!
                val currentText = if (editMode) draftContent else loadedContent.orEmpty()
                val lowerPath = path.lowercase(Locale.ROOT)
                val isPython = lowerPath.endsWith(".py")
                val isHtml = lowerPath.endsWith(".html") || lowerPath.endsWith(".htm")
                val isSvg = lowerPath.endsWith(".svg")
                val isDirty = editMode && draftContent != loadedContent.orEmpty()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(onClick = {
                        editMode = false
                        selectedPath = null
                    }) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to files")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = path.substringAfterLast('/'),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = path,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (editMode) {
                        FilledTonalButton(
                            onClick = {
                                onSaveFile(path, draftContent)
                                loadedContent = draftContent
                                editMode = false
                            },
                            enabled = !loadingFile,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Icon(Icons.Outlined.Check, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isDirty) "Save" else "Done")
                        }
                    } else {
                        IconButton(
                            onClick = {
                                draftContent = loadedContent.orEmpty()
                                editMode = true
                            },
                            enabled = !loadingFile && loadedContent != null,
                        ) {
                            Icon(Icons.Outlined.Edit, "Edit file")
                        }
                    }
                    IconButton(onClick = { confirmingDeletePath = path }) {
                        Icon(Icons.Outlined.Delete, "Delete file")
                    }
                }

                if (isPython || isHtml || isSvg) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (isPython) {
                            FilledTonalButton(
                                onClick = {
                                    if (isDirty) {
                                        onSaveFile(path, draftContent)
                                        loadedContent = draftContent
                                        editMode = false
                                    }
                                    onRunPythonFile(path)
                                },
                                enabled = !loadingFile && pythonRunState?.running != true,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                Icon(Icons.Outlined.PlayArrow, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Run .py")
                            }
                        }
                        if (isHtml) {
                            FilledTonalButton(
                                onClick = {
                                    val fileName = path.substringAfterLast('/')
                                    previewHtmlCard = ActionCard(
                                        kind = ActionCardKind.MINI_APP,
                                        title = fileName,
                                        subtitle = "Workspace HTML preview · offline",
                                        params = mapOf("html" to currentText, "title" to fileName),
                                    )
                                },
                                enabled = currentText.isNotBlank(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                Icon(Icons.Outlined.Preview, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Preview HTML")
                            }
                        }
                        if (isSvg) {
                            FilledTonalButton(
                                onClick = {
                                    val fileName = path.substringAfterLast('/')
                                    previewSvgCard = ActionCard(
                                        kind = ActionCardKind.SVG_CHART,
                                        title = fileName,
                                        subtitle = "Workspace SVG preview · offline",
                                        params = mapOf("svg" to currentText, "title" to fileName),
                                    )
                                },
                                enabled = currentText.isNotBlank(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                Icon(Icons.Outlined.Preview, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Preview SVG")
                            }
                        }
                    }
                }

                HorizontalDivider()

                when {
                    loadingFile -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                    loadedContent == null && !editMode -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 36.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Could not open this file as UTF-8 text (it may be binary or deleted).",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    editMode -> {
                        OutlinedTextField(
                            value = draftContent,
                            onValueChange = { draftContent = it },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 240.dp, max = 440.dp),
                        )
                    }
                    else -> {
                        NumberedCodeViewer(
                            content = loadedContent.orEmpty(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 200.dp, max = 440.dp),
                        )
                    }
                }
            }
        }
    }

    if (showNewFileDialog) {
        NewWorkspaceFileDialog(
            onDismiss = { showNewFileDialog = false },
            onCreate = { path, content ->
                showNewFileDialog = false
                onCreateFile(path, content)
                selectedPath = path
                loadedContent = content
                draftContent = content
                editMode = false
            },
        )
    }

    confirmingDeletePath?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmingDeletePath = null },
            title = { Text("Delete file?") },
            text = { Text("Delete “$target” from this workspace?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingDeletePath = null
                        onDeleteFile(target)
                        if (selectedPath == target) {
                            selectedPath = null
                            editMode = false
                        }
                    },
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDeletePath = null }) { Text("Cancel") }
            },
        )
    }

    pythonRunState?.let { runState ->
        PythonRunResultDialog(
            state = runState,
            onDismiss = onClearPythonRunResult,
        )
    }

    previewHtmlCard?.let { card ->
        MiniAppDialog(
            card = card,
            onDismiss = { previewHtmlCard = null },
        )
    }

    previewSvgCard?.let { card ->
        SvgChartDialog(
            card = card,
            onDismiss = { previewSvgCard = null },
        )
    }
}

@Composable
private fun WorkspaceFilesHeader(
    workspace: CodeWorkspaceEntity?,
    fileCount: Int,
    onNewFile: () -> Unit,
    onImportFiles: () -> Unit,
    onImportZip: () -> Unit,
    onExportZip: () -> Unit,
    onRefresh: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (workspace?.isSaf == true) Icons.Outlined.FolderOpen else Icons.Outlined.FolderSpecial,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = workspace?.name ?: "Workspace",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (workspace?.isSaf == true) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        contentColor = if (workspace?.isSaf == true) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    ) {
                        Text(
                            text = if (workspace?.isSaf == true) "Linked" else "Managed",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = if (fileCount == 1) "1 file" else "$fileCount files",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onRefresh) {
                Icon(Icons.Outlined.Refresh, "Refresh files")
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilledTonalButton(
                onClick = onNewFile,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("New file")
            }
            OutlinedButton(
                onClick = onImportFiles,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(Icons.Outlined.UploadFile, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Import files")
            }
            OutlinedButton(
                onClick = onImportZip,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(Icons.Outlined.Unarchive, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Import ZIP")
            }
            OutlinedButton(
                onClick = onExportZip,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(Icons.Outlined.Archive, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Export ZIP")
            }
        }
    }
}

@Composable
private fun NumberedCodeViewer(
    content: String,
    modifier: Modifier = Modifier,
) {
    val lines = remember(content) { content.replace("\r\n", "\n").lines() }
    val digits = remember(lines.size) { lines.size.toString().length.coerceAtLeast(2) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        modifier = modifier,
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                lines.forEachIndexed { idx, line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = (idx + 1).toString().padStart(digits, ' '),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            softWrap = false,
                        )
                        Text(
                            text = if (line.isEmpty()) " " else line,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NewWorkspaceFileDialog(
    onDismiss: () -> Unit,
    onCreate: (path: String, content: String) -> Unit,
) {
    var path by rememberSaveable { mutableStateOf("") }
    var content by rememberSaveable { mutableStateOf("") }
    val normalized = remember(path) { CodePathPolicy.normalizeRelativePath(path) }
    val pathError = if (path.isNotBlank() && normalized == null) {
        "Enter a valid relative path (e.g. src/main.py)."
    } else {
        null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New file") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text("Relative path") },
                    placeholder = { Text("src/app.py") },
                    singleLine = true,
                    isError = pathError != null,
                    supportingText = pathError?.let { { Text(it) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("Initial content (optional)") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = normalized != null,
                onClick = { normalized?.let { onCreate(it, content) } },
            ) {
                Text("Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun PythonRunResultDialog(
    state: PythonRunUiState,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Run ${state.path}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.running) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("Running in Python sandbox…")
                    }
                } else {
                    val res = state.result
                    val ok = res?.ok == true && state.error == null
                    val statusLine = buildString {
                        append(if (ok) "Succeeded" else "Failed")
                        if (res?.timedOut == true) append(" (timed out)")
                        if (res != null && res.durationMs > 0L) {
                            append(" · ${res.durationMs}ms")
                        }
                    }
                    Text(
                        text = statusLine,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                    if (res != null && res.stdout.isNotBlank()) {
                        OutputSection(label = "Stdout", text = res.stdout, isError = false)
                    }
                    if (res?.result?.isNotBlank() == true) {
                        OutputSection(label = "Result", text = res.result, isError = false)
                    }
                    if (res != null && res.stderr.isNotBlank()) {
                        OutputSection(label = "Stderr", text = res.stderr, isError = true)
                    }
                    val errText = state.error ?: res?.error
                    if (!errText.isNullOrBlank()) {
                        OutputSection(label = "Error", text = errText, isError = true)
                    }
                    if (res != null &&
                        res.stdout.isBlank() &&
                        res.stderr.isBlank() &&
                        res.result.isNullOrBlank() &&
                        errText.isNullOrBlank()
                    ) {
                        Text(
                            text = "(no output)",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun OutputSection(
    label: String,
    text: String,
    isError: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            color = if (isError) {
                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            SelectionContainer {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.padding(8.dp),
                )
            }
        }
    }
}

private fun fileIconForPath(path: String) = when (path.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
    "py", "kt", "kts", "java", "js", "ts", "tsx", "jsx", "html", "htm", "css", "json", "xml", "yaml", "yml", "sh", "sql", "rs", "go", "c", "cpp", "h" ->
        Icons.Outlined.Code
    else -> Icons.Outlined.Description
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1024L -> "${bytes} B"
    bytes < 1024L * 1024L -> "%.1f KB".format(Locale.US, bytes / 1024.0)
    else -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
}
