package dev.nanochat.ui.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.SubdirectoryArrowLeft
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nanochat.ai.SpeechLocales
import dev.nanochat.ai.VoiceEvent
import dev.nanochat.ai.VoiceInput
import dev.nanochat.ai.VoiceMemoRecorder
import dev.nanochat.data.ProjectOverview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class VoiceMemoMode(val label: String) {
    RECORD("Record memo"),
    FILE("Audio file"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceMemoSheet(
    voiceInput: VoiceInput,
    localeTag: String,
    projects: List<ProjectOverview>,
    canSummarizeInChat: Boolean,
    onSuppressBiometricLock: () -> Unit = {},
    onSummarizeInChat: (transcript: String) -> Unit,
    onInsertIntoChat: (transcript: String) -> Unit,
    onSaveToNotebook: (projectId: Long, title: String, transcript: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val recorder = remember(context) { VoiceMemoRecorder(context) }

    val recording by recorder.recording.collectAsStateWithLifecycle()
    val elapsedMs by recorder.elapsedMs.collectAsStateWithLifecycle()
    val micLevel by recorder.level.collectAsStateWithLifecycle()

    var mode by rememberSaveable { mutableStateOf(VoiceMemoMode.RECORD) }
    var title by rememberSaveable { mutableStateOf("") }
    var transcript by rememberSaveable { mutableStateOf("") }
    var selectedFileName by rememberSaveable { mutableStateOf<String?>(null) }

    var isTranscribing by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var notebookMenuOpen by remember { mutableStateOf(false) }

    var transcribeJob by remember { mutableStateOf<Job?>(null) }
    var tempWavFile by remember { mutableStateOf<File?>(null) }
    val latestTempWavFile by rememberUpdatedState(tempWavFile)

    fun startTranscription(
        flow: Flow<VoiceEvent>,
        cleanupFile: File? = null,
    ) {
        transcribeJob?.cancel()
        errorMessage = null
        statusMessage = "Starting transcription…"
        isTranscribing = true
        transcript = ""

        transcribeJob = scope.launch {
            var committed = ""
            try {
                flow.collect { ev ->
                    when (ev) {
                        is VoiceEvent.Preparing -> statusMessage = ev.message
                        VoiceEvent.Listening -> statusMessage = "Transcribing audio…"
                        is VoiceEvent.Partial -> {
                            transcript = joinTranscriptChunks(committed, ev.text)
                        }
                        is VoiceEvent.Final -> {
                            if (ev.text.isNotBlank()) {
                                committed = joinTranscriptChunks(committed, ev.text)
                                transcript = committed
                            }
                        }
                        is VoiceEvent.Error -> errorMessage = ev.message
                        is VoiceEvent.Level -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorMessage = e.message ?: "Transcription failed."
            } finally {
                isTranscribing = false
                statusMessage = null
                if (cleanupFile != null) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { cleanupFile.delete() }
                    }
                    if (tempWavFile === cleanupFile) {
                        tempWavFile = null
                    }
                }
            }
        }
    }

    fun startRecordingInternal() {
        errorMessage = null
        transcribeJob?.cancel()
        val stale = tempWavFile
        if (stale != null) {
            tempWavFile = null
            scope.launch(Dispatchers.IO) { runCatching { stale.delete() } }
        }
        try {
            val file = recorder.start()
            tempWavFile = file
            if (title.isBlank()) {
                title = defaultMemoTitle()
            }
        } catch (e: SecurityException) {
            errorMessage = "Allow microphone access to record a voice memo."
        } catch (e: Exception) {
            errorMessage = e.message ?: "Couldn't start audio recording."
        }
    }

    fun stopRecordingAndTranscribe() {
        scope.launch {
            val wavFile = recorder.stop()
            if (wavFile == null) {
                tempWavFile = null
                errorMessage = "No audio was captured."
                return@launch
            }
            tempWavFile = wavFile
            startTranscription(
                flow = voiceInput.transcribeFile(wavFile, localeTag),
                cleanupFile = wavFile,
            )
        }
    }

    fun cancelRecording() {
        scope.launch {
            recorder.cancel()
            tempWavFile = null
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startRecordingInternal()
        } else {
            errorMessage = "Allow microphone access to record a voice memo."
        }
    }

    val audioFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val displayName = withContext(Dispatchers.IO) { resolveDisplayName(context, uri) }
            selectedFileName = displayName ?: "Selected audio file"
            if (title.isBlank() && !displayName.isNullOrBlank()) {
                title = displayName.substringBeforeLast('.').ifBlank { displayName }
            }
            startTranscription(flow = voiceInput.transcribeUri(context, uri, localeTag))
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            transcribeJob?.cancel()
            recorder.cancelAsync()
            val fileToDelete = latestTempWavFile
            if (fileToDelete != null) {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    runCatching { fileToDelete.delete() }
                }
            }
        }
    }

    fun closeSheet() {
        transcribeJob?.cancel()
        scope.launch { voiceInput.stop() }
        recorder.cancelAsync()
        onDismiss()
    }

    val canAct = transcript.isNotBlank() && !recording && !isTranscribing
    val resolvedTitle = title.trim().ifBlank { defaultMemoTitle() }
    val cleanTranscript = transcript.trim()

    ModalBottomSheet(
        onDismissRequest = { closeSheet() },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Voice memo & transcription",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Language: ${SpeechLocales.displayLabel(localeTag)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { closeSheet() }) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close")
                }
            }

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                VoiceMemoMode.entries.forEachIndexed { index, item ->
                    SegmentedButton(
                        selected = mode == item,
                        onClick = {
                            if (mode != item) {
                                errorMessage = null
                                mode = item
                            }
                        },
                        enabled = !recording && !isTranscribing,
                        shape = SegmentedButtonDefaults.itemShape(index, VoiceMemoMode.entries.size),
                        icon = {
                            SegmentedButtonDefaults.Icon(active = mode == item) {
                                Icon(
                                    imageVector = if (item == VoiceMemoMode.RECORD) {
                                        Icons.Outlined.Mic
                                    } else {
                                        Icons.Outlined.AudioFile
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(SegmentedButtonDefaults.IconSize),
                                )
                            }
                        },
                    ) {
                        Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (mode == VoiceMemoMode.RECORD) {
                    val levelScale by animateFloatAsState(
                        targetValue = if (recording) 1f + (micLevel.coerceIn(0, 100) / 100f) * 0.3f else 1f,
                        label = "memo_mic_scale",
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = formatDurationMs(elapsedMs),
                            style = MaterialTheme.typography.headlineMedium,
                            color = if (recording) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )

                        LinearProgressIndicator(
                            progress = { if (recording) (micLevel.coerceIn(0, 100) / 100f) else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            FilledIconButton(
                                onClick = {
                                    if (recording) {
                                        stopRecordingAndTranscribe()
                                    } else if (
                                        ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.RECORD_AUDIO,
                                        ) == PackageManager.PERMISSION_GRANTED
                                    ) {
                                        startRecordingInternal()
                                    } else {
                                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                },
                                enabled = !isTranscribing,
                                shape = CircleShape,
                                colors = if (recording) {
                                    IconButtonDefaults.filledIconButtonColors(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError,
                                    )
                                } else {
                                    IconButtonDefaults.filledIconButtonColors()
                                },
                                modifier = Modifier
                                    .size(56.dp)
                                    .scale(levelScale),
                            ) {
                                Icon(
                                    imageVector = if (recording) Icons.Outlined.Stop else Icons.Outlined.Mic,
                                    contentDescription = if (recording) "Stop and transcribe" else "Start recording",
                                )
                            }

                            if (recording) {
                                OutlinedButton(onClick = { cancelRecording() }) {
                                    Text("Cancel")
                                }
                            } else {
                                Text(
                                    text = if (isTranscribing) {
                                        "Transcribing recording…"
                                    } else {
                                        "Tap mic to record, tap stop to transcribe"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = selectedFileName ?: "No audio file selected",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "On-device transcription via ML Kit",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            FilledTonalButton(
                                onClick = {
                                    onSuppressBiometricLock()
                                    audioFileLauncher.launch(arrayOf("audio/*"))
                                },
                                enabled = !isTranscribing,
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = if (selectedFileName == null) "Pick audio" else "Change",
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                        }
                    }
                }
            }

            if (isTranscribing) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = statusMessage ?: "Transcribing…",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    TextButton(
                        onClick = {
                            transcribeJob?.cancel()
                            scope.launch { voiceInput.stop() }
                        },
                    ) {
                        Text("Cancel")
                    }
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            }

            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text("Title (optional)") },
                placeholder = { Text("Voice memo") },
                singleLine = true,
                enabled = !recording,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = transcript,
                onValueChange = { transcript = it },
                label = { Text("Transcript") },
                placeholder = { Text("Record a voice memo or pick an audio file to transcribe…") },
                minLines = 4,
                maxLines = 8,
                enabled = !recording,
                modifier = Modifier.fillMaxWidth(),
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        onSummarizeInChat(cleanTranscript)
                        closeSheet()
                    },
                    enabled = canAct && canSummarizeInChat,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Summarize in Chat",
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        FilledTonalButton(
                            onClick = { notebookMenuOpen = true },
                            enabled = canAct && projects.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = "Save to Notebook",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = notebookMenuOpen,
                            onDismissRequest = { notebookMenuOpen = false },
                        ) {
                            projects.forEach { overview ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = overview.project.name,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = "${overview.sourceCount} sources",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    },
                                    onClick = {
                                        notebookMenuOpen = false
                                        onSaveToNotebook(
                                            overview.project.id,
                                            resolvedTitle,
                                            cleanTranscript,
                                        )
                                        closeSheet()
                                    },
                                )
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            onInsertIntoChat(cleanTranscript)
                            closeSheet()
                        },
                        enabled = canAct,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.SubdirectoryArrowLeft,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Insert",
                            maxLines = 1,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }

                if (projects.isEmpty()) {
                    Text(
                        text = "Create a notebook first to enable Save to Notebook.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun joinTranscriptChunks(base: String, add: String): String {
    val cleanBase = base.trimEnd()
    val cleanAdd = add.trim()
    return when {
        cleanBase.isEmpty() -> cleanAdd
        cleanAdd.isEmpty() -> cleanBase
        else -> "$cleanBase $cleanAdd"
    }
}

private fun formatDurationMs(elapsedMs: Long): String {
    val totalSeconds = (elapsedMs.coerceAtLeast(0L) / 1000L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

private fun defaultMemoTitle(): String {
    val stamp = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date())
    return "Voice memo · $stamp"
}

private fun resolveDisplayName(context: Context, uri: Uri): String? =
    runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
            } else {
                null
            }
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
