package dev.nanochat.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.google.mlkit.genai.common.FeatureStatus
import dev.nanochat.AppContainer
import dev.nanochat.ai.IMAGE_TOKENS
import dev.nanochat.ai.MAX_IMAGES_PER_REQUEST
import dev.nanochat.ai.ModelInfo
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.SpeechLocales
import dev.nanochat.ai.TtsVoiceInfo
import dev.nanochat.ai.isGenAiVoiceId
import dev.nanochat.ai.wiki.WikiSearchHit
import dev.nanochat.ai.wiki.WikiStatus
import dev.nanochat.data.BackupInspectResult
import dev.nanochat.data.BackupPayload
import dev.nanochat.data.BackupSummary
import dev.nanochat.security.authenticate
import dev.nanochat.security.canAuthenticate
import dev.nanochat.settings.BUILT_IN_PRESETS
import dev.nanochat.settings.PromptPreset
import dev.nanochat.settings.Settings
import dev.nanochat.ui.common.ModelControls
import dev.nanochat.widget.CompactNanoWidgetReceiver
import dev.nanochat.widget.NanoWidget
import dev.nanochat.widget.NanoWidgetReceiver
import java.text.DateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface BackupDialogState {
    data object Idle : BackupDialogState
    data object ExportPassphrase : BackupDialogState
    data class ImportPassphrase(val rawBytes: ByteArray, val error: String? = null) : BackupDialogState
    data class ConfirmRestore(val payload: BackupPayload, val summary: BackupSummary) : BackupDialogState
}

class SettingsViewModel(private val c: AppContainer) : ViewModel() {
    val settings = c.settings.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val presets = c.presets.presets.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BUILT_IN_PRESETS)
    val infos = MutableStateFlow<Map<NanoMode, ModelInfo>>(emptyMap())

    /** Speech recognizer status: (advanced, basic). */
    val speech = MutableStateFlow<Pair<Int, Int>?>(null)
    val speechDownloading = MutableStateFlow(false)

    private val _ttsVoices = MutableStateFlow<List<TtsVoiceInfo>>(emptyList())
    val ttsVoices: StateFlow<List<TtsVoiceInfo>> = _ttsVoices.asStateFlow()

    private val _backupDialog = MutableStateFlow<BackupDialogState>(BackupDialogState.Idle)
    val backupDialog: StateFlow<BackupDialogState> = _backupDialog.asStateFlow()

    private val _backupBusy = MutableStateFlow(false)
    val backupBusy: StateFlow<Boolean> = _backupBusy.asStateFlow()

    private val _restoreRevision = MutableStateFlow(0)
    val restoreRevision: StateFlow<Int> = _restoreRevision.asStateFlow()

    private var pendingExportPassphrase: String? = null

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    val wikiStatus: StateFlow<WikiStatus> = c.wiki.status
    val wikiAdbPath: String = c.wiki.adbPushPath

    private val _wikiTestResults = MutableStateFlow<List<WikiSearchHit>?>(null)
    val wikiTestResults: StateFlow<List<WikiSearchHit>?> = _wikiTestResults.asStateFlow()

    private val _wikiTestBusy = MutableStateFlow(false)
    val wikiTestBusy: StateFlow<Boolean> = _wikiTestBusy.asStateFlow()

    init { refreshInfo() }

    fun downloadSpeech() = viewModelScope.launch {
        speechDownloading.value = true
        val localeTag = c.settings.current().speechLocaleTag
        runCatching { c.voice.downloadAdvanced(localeTag) }
            .onFailure { _notices.tryEmit(it.message ?: "Couldn't download advanced speech model.") }
        speech.value = c.voice.status(localeTag)
        speechDownloading.value = false
    }

    fun setBraveKey(key: String) = c.scope.launch { c.settings.setBraveApiKey(key) }
    fun setWeb(on: Boolean) = viewModelScope.launch { c.settings.setDefaultWebSearch(on) }

    fun refreshInfo() = viewModelScope.launch {
        val current = c.settings.current()
        launch { speech.value = c.voice.status(current.speechLocaleTag) }
        launch { _ttsVoices.value = c.voiceOutput.availableVoices() }
        val preview = current.preferPreview
        infos.value = NanoMode.entries.associateWith { c.engine.info(it, preview, refresh = true) }
    }

    fun setDefaultMode(mode: NanoMode) = viewModelScope.launch {
        c.settings.setDefaultMode(mode)
        NanoWidget.refresh(c.appContext)
    }

    fun setDefaultThinking(on: Boolean) = viewModelScope.launch {
        c.settings.setDefaultThinking(on)
        NanoWidget.refresh(c.appContext)
    }

    fun setPreferPreview(on: Boolean) = viewModelScope.launch {
        c.settings.setPreferPreview(on)
        refreshInfo()
    }

    fun pinWidget() = pinWidgetReceiver(NanoWidgetReceiver::class.java)

    fun pinCompactWidget() = pinWidgetReceiver(CompactNanoWidgetReceiver::class.java)

    private fun <T : GlanceAppWidgetReceiver> pinWidgetReceiver(receiver: Class<T>) = viewModelScope.launch {
        val pinned = runCatching {
            GlanceAppWidgetManager(c.appContext).requestPinGlanceAppWidget(receiver)
        }.getOrDefault(false)
        if (!pinned) {
            _notices.tryEmit("Pinning widgets isn't supported by your home screen launcher.")
        }
    }

    fun setSystemPrompt(text: String) = c.scope.launch { c.settings.setSystemPrompt(text) }
    fun setTemperature(value: Float?) = viewModelScope.launch { c.settings.setTemperature(value) }
    fun savePreset(preset: PromptPreset) = viewModelScope.launch { c.presets.saveCustom(preset) }
    fun deletePreset(id: String) = viewModelScope.launch { c.presets.deleteCustom(id) }

    fun setLocalToolsEnabled(on: Boolean) = viewModelScope.launch { c.settings.setLocalToolsEnabled(on) }
    fun setUrlFetchEnabled(on: Boolean) = viewModelScope.launch { c.settings.setUrlFetchEnabled(on) }
    fun setOfflineWikiEnabled(on: Boolean) = viewModelScope.launch { c.settings.setOfflineWikiEnabled(on) }
    fun setDeviceActionsEnabled(on: Boolean) = viewModelScope.launch { c.settings.setDeviceActionsEnabled(on) }
    fun setCodeExecutionEnabled(on: Boolean) = viewModelScope.launch { c.settings.setCodeExecutionEnabled(on) }
    fun setAgentMaxCalls(calls: Int) = viewModelScope.launch { c.settings.setAgentMaxCalls(calls) }
    fun setAgentSandboxTimeoutSec(seconds: Int) = viewModelScope.launch { c.settings.setAgentSandboxTimeoutSec(seconds) }
    fun setMiniAppAutoRunInline(on: Boolean) = viewModelScope.launch { c.settings.setMiniAppAutoRunInline(on) }

    fun refreshWiki() = viewModelScope.launch {
        when (val status = c.wiki.refresh()) {
            is WikiStatus.Ready -> _notices.tryEmit("Loaded ${status.info.articleCount} Wikipedia articles.")
            is WikiStatus.NotInstalled -> _notices.tryEmit("No offline Wikipedia database found.")
            is WikiStatus.Invalid -> _notices.tryEmit(status.message)
            is WikiStatus.Importing -> Unit
        }
    }

    fun importWiki(uri: Uri) = viewModelScope.launch {
        when (val status = c.wiki.importFromUri(uri)) {
            is WikiStatus.Ready -> _notices.tryEmit("Imported ${status.info.articleCount} Wikipedia articles.")
            is WikiStatus.Invalid -> _notices.tryEmit(status.message)
            else -> Unit
        }
    }

    fun removeWiki() = viewModelScope.launch {
        c.wiki.remove()
        _wikiTestResults.value = null
        _notices.tryEmit("Removed offline Wikipedia database.")
    }

    fun testWikiSearch(query: String) = viewModelScope.launch {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@launch
        _wikiTestBusy.value = true
        _wikiTestResults.value = runCatching { c.wiki.search(trimmed, limit = 5) }
            .onFailure { _notices.tryEmit(it.message ?: "Wikipedia search failed.") }
            .getOrDefault(emptyList())
        _wikiTestBusy.value = false
    }

    fun clearWikiTest() {
        _wikiTestResults.value = null
        _wikiTestBusy.value = false
    }
    fun setAutoTitleEnabled(on: Boolean) = viewModelScope.launch { c.settings.setAutoTitleEnabled(on) }
    fun setAutoCompactEnabled(on: Boolean) = viewModelScope.launch { c.settings.setAutoCompactEnabled(on) }

    fun setSpeechLocaleTag(tag: String) = viewModelScope.launch {
        c.settings.setSpeechLocaleTag(tag)
        speech.value = c.voice.status(tag)
    }

    fun setTtsRate(rate: Float) = viewModelScope.launch { c.settings.setTtsRate(rate) }
    fun refreshTtsVoices() = viewModelScope.launch {
        _ttsVoices.value = c.voiceOutput.availableVoices()
    }
    fun setTtsVoiceName(name: String) = viewModelScope.launch {
        c.settings.setTtsVoiceName(name)
        if (!isGenAiVoiceId(name)) return@launch
        val preStatus = _ttsVoices.value.firstOrNull { it.name == name }?.status
        if (preStatus == FeatureStatus.DOWNLOADABLE || preStatus == FeatureStatus.DOWNLOADING) {
            _notices.tryEmit("Downloading neural voice… Using device voice until ready.")
        }
        val finalStatus = runCatching { c.voiceOutput.prepareVoice(name) }.getOrNull()
        _ttsVoices.value = c.voiceOutput.availableVoices()
        when {
            finalStatus == FeatureStatus.AVAILABLE && preStatus != FeatureStatus.AVAILABLE ->
                _notices.tryEmit("Neural voice ready.")
            finalStatus != null && finalStatus != FeatureStatus.AVAILABLE ->
                _notices.tryEmit("Couldn't download neural voice; using device voice.")
        }
    }
    fun setTtsAutoSpeak(on: Boolean) = viewModelScope.launch { c.settings.setTtsAutoSpeak(on) }
    fun setSessionCacheEnabled(on: Boolean) = viewModelScope.launch { c.settings.setSessionCacheEnabled(on) }

    fun enableBiometricLock() = viewModelScope.launch {
        c.settings.setBiometricLockEnabled(true)
        c.biometricLock.onSettingChanged(true)
        c.biometricLock.unlock()
        runCatching { NanoWidget.refresh(c.appContext) }
    }

    fun disableBiometricLock() = viewModelScope.launch {
        c.settings.setBiometricLockEnabled(false)
        c.biometricLock.onSettingChanged(false)
        runCatching { NanoWidget.refresh(c.appContext) }
    }

    fun suppressBiometricLock() {
        c.biometricLock.suppressNextLock()
    }

    fun showNotice(message: String) {
        _notices.tryEmit(message)
    }

    fun openExportBackupDialog() {
        if (_backupBusy.value) return
        _backupDialog.value = BackupDialogState.ExportPassphrase
    }

    fun prepareExport(passphrase: String?) {
        pendingExportPassphrase = passphrase?.takeIf { it.isNotBlank() }
        _backupDialog.value = BackupDialogState.Idle
    }

    fun clearPendingExport() {
        pendingExportPassphrase = null
    }

    fun exportBackup(uri: Uri, passphrase: String? = pendingExportPassphrase) = viewModelScope.launch {
        pendingExportPassphrase = null
        if (_backupBusy.value) return@launch
        _backupBusy.value = true
        runCatching {
            c.backupManager.exportToUri(uri, passphrase?.takeIf { it.isNotBlank() })
        }.onSuccess { summary ->
            _notices.tryEmit(
                "Exported ${summary.conversations} chats, ${summary.projects} notebooks, ${summary.images} images."
            )
        }.onFailure { e ->
            _notices.tryEmit(e.message?.takeIf { it.isNotBlank() } ?: "Couldn't export backup.")
        }
        _backupBusy.value = false
    }

    fun inspectBackup(uri: Uri) = viewModelScope.launch {
        if (_backupBusy.value) return@launch
        _backupBusy.value = true
        runCatching {
            c.backupManager.inspectUri(uri)
        }.onSuccess { result ->
            _backupDialog.value = when (result) {
                is BackupInspectResult.Encrypted -> BackupDialogState.ImportPassphrase(result.rawBytes)
                is BackupInspectResult.Ready -> BackupDialogState.ConfirmRestore(result.payload, result.summary)
            }
        }.onFailure { e ->
            _notices.tryEmit(e.message?.takeIf { it.isNotBlank() } ?: "Couldn't read backup file.")
        }
        _backupBusy.value = false
    }

    fun decryptBackup(rawBytes: ByteArray, passphrase: String) = viewModelScope.launch {
        if (_backupBusy.value) return@launch
        _backupBusy.value = true
        runCatching {
            c.backupManager.decryptAndInspect(rawBytes, passphrase)
        }.onSuccess { (payload, summary) ->
            _backupDialog.value = BackupDialogState.ConfirmRestore(payload, summary)
        }.onFailure { e ->
            val message = e.message?.takeIf { it.isNotBlank() } ?: "Wrong passphrase or corrupted backup file."
            _backupDialog.value = BackupDialogState.ImportPassphrase(rawBytes, error = message)
        }
        _backupBusy.value = false
    }

    fun confirmRestore(payload: BackupPayload) = viewModelScope.launch {
        if (_backupBusy.value) return@launch
        _backupBusy.value = true
        runCatching {
            c.backupManager.restore(payload)
        }.onSuccess { summary ->
            _backupDialog.value = BackupDialogState.Idle
            val current = c.settings.current()
            c.biometricLock.onSettingChanged(current.biometricLockEnabled)
            if (current.biometricLockEnabled) c.biometricLock.unlock()
            _restoreRevision.value += 1
            refreshInfo()
            _notices.tryEmit("Restored ${summary.conversations} chats and ${summary.projects} notebooks.")
        }.onFailure { e ->
            _backupDialog.value = BackupDialogState.Idle
            _notices.tryEmit(e.message?.takeIf { it.isNotBlank() } ?: "Couldn't restore backup.")
        }
        _backupBusy.value = false
    }

    fun dismissBackupDialog() {
        pendingExportPassphrase = null
        _backupDialog.value = BackupDialogState.Idle
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: SettingsViewModel, onBack: () -> Unit) {
    val s = vm.settings.collectAsStateWithLifecycle().value ?: return
    val presets by vm.presets.collectAsStateWithLifecycle()
    val infos by vm.infos.collectAsStateWithLifecycle()
    val speech by vm.speech.collectAsStateWithLifecycle()
    val speechDownloading by vm.speechDownloading.collectAsStateWithLifecycle()
    val ttsVoices by vm.ttsVoices.collectAsStateWithLifecycle()
    val backupDialog by vm.backupDialog.collectAsStateWithLifecycle()
    val backupBusy by vm.backupBusy.collectAsStateWithLifecycle()
    val restoreRevision by vm.restoreRevision.collectAsStateWithLifecycle()
    val wikiStatus by vm.wikiStatus.collectAsStateWithLifecycle()
    val wikiTestResults by vm.wikiTestResults.collectAsStateWithLifecycle()
    val wikiTestBusy by vm.wikiTestBusy.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(vm) {
        vm.notices.collect { snackbarHostState.showSnackbar(it) }
    }

    var showLocaleDialog by rememberSaveable { mutableStateOf(false) }
    var showVoiceDialog by rememberSaveable { mutableStateOf(false) }
    var showWikiTestDialog by rememberSaveable { mutableStateOf(false) }
    var showWikiRemoveDialog by rememberSaveable { mutableStateOf(false) }

    val wikiImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.importWiki(uri)
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            vm.exportBackup(uri)
        } else {
            vm.clearPendingExport()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.inspectBackup(uri)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (backupBusy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }

            SectionTitle("Defaults for new chats & the widget")
            ModelControls(
                mode = s.defaultMode,
                thinking = s.defaultThinking,
                thinkingAvailable = null,
                enabled = true,
                onModeChange = vm::setDefaultMode,
                onThinkingChange = vm::setDefaultThinking,
                web = s.defaultWebSearch,
                webAvailable = s.braveApiKey.isNotBlank(),
                onWebChange = vm::setWeb,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )

            ListItem(
                headlineContent = { Text("Home screen widget") },
                supportingContent = { Text("Ask Nano from your home screen with quick Fast/Full and Thinking toggles.") },
                trailingContent = { FilledTonalButton(onClick = { vm.pinWidget() }) { Text("Add") } },
            )
            ListItem(
                headlineContent = { Text("Compact widget") },
                supportingContent = { Text("Single-row Ask Nano bar with chat and voice shortcuts (1\u00d71 to 1\u00d75).") },
                trailingContent = { FilledTonalButton(onClick = { vm.pinCompactWidget() }) { Text("Add") } },
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle("Generation")
            key(restoreRevision) {
                SystemPromptField(s, vm::setSystemPrompt)
            }
            TemperatureRow(s, vm::setTemperature)

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            PresetsSection(
                presets = presets,
                onSave = vm::savePreset,
                onDelete = vm::deletePreset,
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle("Tools & Actions")
            ListItem(
                headlineContent = { Text("Local utilities (time, math, units)") },
                supportingContent = { Text("Let Nano evaluate time, calculations, and unit conversions locally.") },
                trailingContent = { Switch(s.localToolsEnabled, vm::setLocalToolsEnabled) },
            )
            ListItem(
                headlineContent = { Text("Webpage reader (fetch URLs)") },
                supportingContent = { Text("Allow Nano to fetch and read webpage links referenced in chat.") },
                trailingContent = { Switch(s.urlFetchEnabled, vm::setUrlFetchEnabled) },
            )
            ListItem(
                headlineContent = { Text("Device action cards (alarms, calendar, emails, SMS)") },
                supportingContent = { Text("Offer one-tap cards to draft alarms, timers, calendar events, emails, and SMS.") },
                trailingContent = { Switch(s.deviceActionsEnabled, vm::setDeviceActionsEnabled) },
            )
            ListItem(
                headlineContent = { Text("Python code sandbox") },
                supportingContent = { Text("Let Code mode write and run sandboxed Python 3 code on-device in an isolated process.") },
                trailingContent = { Switch(s.codeExecutionEnabled, vm::setCodeExecutionEnabled) },
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle("Code Mode & Sandbox")
            ListItem(
                headlineContent = { Text("Agent call budget") },
                supportingContent = { Text("Maximum sequential Gemini Nano calls per turn/run (currently ${s.agentMaxCalls}).") },
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    8 to "Quick (8)",
                    14 to "Balanced (14)",
                    20 to "Deep (20)",
                ).forEach { (calls, label) ->
                    FilterChip(
                        selected = s.agentMaxCalls == calls,
                        onClick = { vm.setAgentMaxCalls(calls) },
                        label = { Text(label) },
                    )
                }
            }
            var draftTimeout by remember(s.agentSandboxTimeoutSec) {
                mutableFloatStateOf(s.agentSandboxTimeoutSec.toFloat().coerceIn(3f, 20f))
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Sandbox timeout", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "${draftTimeout.roundToInt()} s",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = draftTimeout,
                    onValueChange = { draftTimeout = it },
                    onValueChangeFinished = { vm.setAgentSandboxTimeoutSec(draftTimeout.roundToInt()) },
                    valueRange = 3f..20f,
                    steps = 16,
                )
            }
            ListItem(
                headlineContent = { Text("Auto-run mini-apps inline") },
                supportingContent = { Text("Automatically load interactive mini-apps inside chat messages instead of tapping Run.") },
                trailingContent = { Switch(s.miniAppAutoRunInline, vm::setMiniAppAutoRunInline) },
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle("Offline Wikipedia")
            ListItem(
                headlineContent = { Text("Offline Wikipedia") },
                supportingContent = { Text("Let Nano search and read an on-device English Wikipedia database via tool calling.") },
                trailingContent = { Switch(s.offlineWikiEnabled, vm::setOfflineWikiEnabled) },
            )
            OfflineWikiCard(
                status = wikiStatus,
                adbPushPath = vm.wikiAdbPath,
                onImport = {
                    vm.suppressBiometricLock()
                    runCatching {
                        wikiImportLauncher.launch(arrayOf("*/*"))
                    }.onFailure {
                        vm.showNotice("No file manager available.")
                    }
                },
                onRefresh = vm::refreshWiki,
                onTest = { showWikiTestDialog = true },
                onRemove = { showWikiRemoveDialog = true },
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle("Conversation")
            ListItem(
                headlineContent = { Text("Auto-generate chat titles") },
                supportingContent = { Text("Summarize early turns locally to name new chats automatically.") },
                trailingContent = { Switch(s.autoTitleEnabled, vm::setAutoTitleEnabled) },
            )
            ListItem(
                headlineContent = { Text("Auto-compact long chats") },
                supportingContent = { Text("Summarize older history automatically when a conversation nears context capacity.") },
                trailingContent = { Switch(s.autoCompactEnabled, vm::setAutoCompactEnabled) },
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle("Web search")
            BraveKeyField(s.braveApiKey, vm::setBraveKey)

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle("Voice & Speech")
            ListItem(
                modifier = Modifier.clickable { showLocaleDialog = true },
                headlineContent = { Text("Dictation language") },
                supportingContent = { Text(SpeechLocales.displayLabel(s.speechLocaleTag)) },
            )
            val (adv, basic) = speech ?: (null to null)
            ListItem(
                headlineContent = { Text("Speech recognition") },
                supportingContent = {
                    Text(
                        when {
                            speech == null -> "Checking\u2026"
                            adv == FeatureStatus.AVAILABLE -> "Advanced model ready (on-device)"
                            basic == FeatureStatus.AVAILABLE -> "Basic model ready (on-device)"
                            else -> "Not available on this device"
                        }
                    )
                },
                trailingContent = {
                    if (adv == FeatureStatus.DOWNLOADABLE || adv == FeatureStatus.DOWNLOADING || speechDownloading) {
                        FilledTonalButton(onClick = { vm.downloadSpeech() }, enabled = !speechDownloading) {
                            Text(if (speechDownloading) "Downloading\u2026" else "Get advanced")
                        }
                    }
                },
            )
            ListItem(
                headlineContent = { Text("Auto-read replies aloud") },
                supportingContent = { Text("Speak assistant replies automatically as they finish or in hands-free mode.") },
                trailingContent = { Switch(s.ttsAutoSpeak, vm::setTtsAutoSpeak) },
            )
            SpeechRateRow(s.ttsRate, vm::setTtsRate)
            val currentVoiceLabel = remember(s.ttsVoiceName, ttsVoices) {
                if (s.ttsVoiceName.isBlank()) {
                    SpeechLocales.SYSTEM_DEFAULT_LABEL
                } else {
                    ttsVoices.firstOrNull { it.name == s.ttsVoiceName }?.let { v ->
                        when {
                            v.status == FeatureStatus.DOWNLOADING -> "${v.label} (Downloading…)"
                            v.status == FeatureStatus.DOWNLOADABLE -> "${v.label} (Download on select)"
                            v.isOffline -> "${v.label} (Offline)"
                            else -> v.label
                        }
                    } ?: s.ttsVoiceName
                }
            }
            ListItem(
                modifier = Modifier.clickable {
                    vm.refreshTtsVoices()
                    showVoiceDialog = true
                },
                headlineContent = { Text("Speech voice") },
                supportingContent = { Text(currentVoiceLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle("Privacy & Backup")
            ListItem(
                headlineContent = { Text("Biometric app lock") },
                supportingContent = { Text("Require fingerprint, face, or device PIN when reopening NanoChat and redact widget previews.") },
                trailingContent = {
                    Switch(
                        checked = s.biometricLockEnabled,
                        onCheckedChange = { enable ->
                            if (enable) {
                                val hostContext = context.findActivity() ?: context
                                if (!canAuthenticate(hostContext)) {
                                    vm.showNotice("Set up a screen lock or biometric in Android Settings first.")
                                } else {
                                    authenticate(
                                        context = hostContext,
                                        title = "Enable app lock",
                                        subtitle = "Verify your identity to lock NanoChat",
                                        onSuccess = { vm.enableBiometricLock() },
                                        onFailure = { err -> vm.showNotice(err) },
                                    )
                                }
                            } else {
                                vm.disableBiometricLock()
                            }
                        },
                    )
                },
            )
            ListItem(
                headlineContent = { Text("Session KV-cache") },
                supportingContent = { Text("Reuse on-device session state across turns") },
                trailingContent = { Switch(s.sessionCacheEnabled, vm::setSessionCacheEnabled) },
            )
            ListItem(
                headlineContent = { Text("Export backup") },
                supportingContent = { Text("Save chats, notebooks, images, custom presets, and settings (excludes API key).") },
                trailingContent = {
                    FilledTonalButton(
                        enabled = !backupBusy,
                        onClick = { vm.openExportBackupDialog() },
                    ) { Text("Export") }
                },
            )
            ListItem(
                headlineContent = { Text("Restore backup") },
                supportingContent = { Text("Inspect and restore a NanoChat backup archive.") },
                trailingContent = {
                    FilledTonalButton(
                        enabled = !backupBusy,
                        onClick = {
                            vm.suppressBiometricLock()
                            runCatching {
                                importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                            }.onFailure {
                                vm.showNotice("No file manager available.")
                            }
                        },
                    ) { Text("Restore") }
                },
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle("Models")
            ListItem(
                headlineContent = { Text("Use preview models") },
                supportingContent = { Text("Newest Nano builds from the AICore developer preview. Falls back to stable if unavailable.") },
                trailingContent = { Switch(s.preferPreview, vm::setPreferPreview) },
            )
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("On this device", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                IconButton(onClick = { vm.refreshInfo() }) { Icon(Icons.Outlined.Refresh, "Refresh") }
            }
            NanoMode.entries.forEach { mode -> ModelInfoCard(mode, infos[mode]) }
        }
    }

    if (showLocaleDialog) {
        DictationLanguageDialog(
            selectedTag = s.speechLocaleTag,
            onSelect = { tag ->
                vm.setSpeechLocaleTag(tag)
                showLocaleDialog = false
            },
            onDismiss = { showLocaleDialog = false },
        )
    }

    if (showVoiceDialog) {
        SpeechVoiceDialog(
            selectedVoiceName = s.ttsVoiceName,
            voices = ttsVoices,
            onSelect = { name ->
                vm.setTtsVoiceName(name)
                showVoiceDialog = false
            },
            onDismiss = { showVoiceDialog = false },
        )
    }

    when (val dialog = backupDialog) {
        BackupDialogState.Idle -> Unit
        BackupDialogState.ExportPassphrase -> {
            ExportPassphraseDialog(
                onDismiss = vm::dismissBackupDialog,
                onConfirm = { passphrase ->
                    vm.prepareExport(passphrase)
                    vm.suppressBiometricLock()
                    runCatching {
                        exportLauncher.launch("nanochat-backup-${LocalDate.now()}.zip")
                    }.onFailure {
                        vm.clearPendingExport()
                        vm.showNotice("No file manager available.")
                    }
                },
            )
        }
        is BackupDialogState.ImportPassphrase -> {
            ImportPassphraseDialog(
                error = dialog.error,
                busy = backupBusy,
                onDismiss = vm::dismissBackupDialog,
                onDecrypt = { passphrase -> vm.decryptBackup(dialog.rawBytes, passphrase) },
            )
        }
        is BackupDialogState.ConfirmRestore -> {
            ConfirmRestoreDialog(
                summary = dialog.summary,
                busy = backupBusy,
                onDismiss = vm::dismissBackupDialog,
                onConfirm = { vm.confirmRestore(dialog.payload) },
            )
        }
    }

    if (showWikiTestDialog) {
        WikiTestSearchDialog(
            busy = wikiTestBusy,
            results = wikiTestResults,
            onSearch = vm::testWikiSearch,
            onDismiss = {
                showWikiTestDialog = false
                vm.clearWikiTest()
            },
        )
    }

    if (showWikiRemoveDialog) {
        AlertDialog(
            onDismissRequest = { showWikiRemoveDialog = false },
            title = { Text("Remove offline Wikipedia?") },
            text = {
                Text("This deletes the installed Wikipedia database file from app storage. You can re-import or push it again later.")
            },
            confirmButton = {
                TextButton(onClick = {
                    showWikiRemoveDialog = false
                    vm.removeWiki()
                }) { Text("Remove") }
            },
            dismissButton = {
                TextButton(onClick = { showWikiRemoveDialog = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SectionTitle(text: String) = Text(
    text,
    style = MaterialTheme.typography.labelLarge,
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
)

@Composable
private fun BraveKeyField(saved: String, onChange: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(saved) }
    var show by remember { mutableStateOf(false) }
    val latestText by rememberUpdatedState(text)
    val latestSaved by rememberUpdatedState(saved)
    val latestOnChange by rememberUpdatedState(onChange)
    val uri = LocalUriHandler.current
    LaunchedEffect(text) {
        kotlinx.coroutines.delay(500)
        if (text.trim() != latestSaved) latestOnChange(text)
    }
    DisposableEffect(Unit) {
        onDispose {
            if (latestText.trim() != latestSaved) latestOnChange(latestText)
        }
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text("Brave Search API key") },
        singleLine = true,
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show") } },
        supportingText = { Text("Needed for the Web chip. Queries go to Brave; everything else stays on this phone.") },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    )
    TextButton(onClick = { uri.openUri("https://brave.com/search/api/") }, modifier = Modifier.padding(horizontal = 8.dp)) {
        Text("Get a free key")
    }
}

@Composable
private fun SystemPromptField(s: Settings, onChange: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(s.systemPrompt) }
    val latestText by rememberUpdatedState(text)
    val latestSaved by rememberUpdatedState(s.systemPrompt)
    val latestOnChange by rememberUpdatedState(onChange)
    LaunchedEffect(text) {
        kotlinx.coroutines.delay(400)
        if (text != latestSaved) latestOnChange(text)
    }
    DisposableEffect(Unit) {
        onDispose {
            if (latestText != latestSaved) latestOnChange(latestText)
        }
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text("System prompt") },
        placeholder = { Text("e.g. You are a concise, friendly assistant.") },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        minLines = 2,
        maxLines = 6,
    )
}

@Composable
private fun TemperatureRow(s: Settings, onChange: (Float?) -> Unit) {
    var value by remember(s.temperature) { mutableFloatStateOf(s.temperature ?: 0.7f) }
    ListItem(
        headlineContent = { Text("Custom temperature") },
        supportingContent = { Text(if (s.temperature == null) "Using the model default" else "%.2f".format(Locale.US, value)) },
        trailingContent = { Switch(s.temperature != null, { on -> onChange(if (on) value else null) }) },
    )
    if (s.temperature != null) {
        Slider(
            value = value,
            onValueChange = { value = it },
            onValueChangeFinished = { onChange(value) },
            valueRange = 0f..1.5f,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
}

@Composable
private fun SpeechRateRow(rate: Float, onRateChange: (Float) -> Unit) {
    var sliderRate by remember(rate) { mutableFloatStateOf(rate) }
    ListItem(
        headlineContent = { Text("Speech playback speed") },
        supportingContent = { Text("%.2fx".format(Locale.US, sliderRate)) },
    )
    Slider(
        value = sliderRate,
        onValueChange = { sliderRate = it },
        onValueChangeFinished = { onRateChange(sliderRate) },
        valueRange = 0.5f..2.0f,
        modifier = Modifier.padding(horizontal = 24.dp),
    )
}

@Composable
private fun DictationLanguageDialog(
    selectedTag: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Dictation language") },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                items(SpeechLocales.options, key = { it.tag }) { option ->
                    val isSelected = if (option.tag.isEmpty()) {
                        selectedTag.isBlank()
                    } else {
                        option.tag.equals(selectedTag.trim(), ignoreCase = true)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(option.tag) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = isSelected, onClick = { onSelect(option.tag) })
                        Text(option.label, style = MaterialTheme.typography.bodyLarge)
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
private fun SpeechVoiceDialog(
    selectedVoiceName: String,
    voices: List<TtsVoiceInfo>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Speech voice") },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                item(key = "__system_default__") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect("") }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selectedVoiceName.isBlank(),
                            onClick = { onSelect("") },
                        )
                        Text(SpeechLocales.SYSTEM_DEFAULT_LABEL, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                items(voices, key = { it.name }) { voice ->
                    val selected = voice.name == selectedVoiceName
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(voice.name) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected, onClick = { onSelect(voice.name) })
                        Column(Modifier.weight(1f)) {
                            Text(voice.label, style = MaterialTheme.typography.bodyLarge)
                            val badge = when {
                                voice.status == FeatureStatus.DOWNLOADING -> "Downloading…"
                                voice.status == FeatureStatus.DOWNLOADABLE -> "Neural · Download required"
                                isGenAiVoiceId(voice.name) -> "Neural · Offline"
                                voice.isOffline -> "Offline"
                                else -> null
                            }
                            if (badge != null) {
                                Text(
                                    badge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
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
private fun ExportPassphraseDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var passphrase by rememberSaveable { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export backup") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Set a passphrase to encrypt your backup with AES-256-GCM. Leave blank for an unencrypted .zip backup.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("Passphrase (optional)") },
                    singleLine = true,
                    visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show") } },
                    supportingText = { Text("Leave blank for an unencrypted .zip backup") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(passphrase) }) {
                Text("Choose file")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun ImportPassphraseDialog(
    error: String?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onDecrypt: (String) -> Unit,
) {
    var passphrase by rememberSaveable { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Encrypted backup") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Enter the passphrase used to encrypt this backup.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("Passphrase") },
                    singleLine = true,
                    enabled = !busy,
                    isError = error != null,
                    visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show") } },
                    supportingText = error?.let { msg -> { Text(msg) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = passphrase.isNotBlank() && !busy,
                onClick = { onDecrypt(passphrase) },
            ) {
                Text(if (busy) "Decrypting\u2026" else "Unlock")
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun ConfirmRestoreDialog(
    summary: BackupSummary,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val exportedDate = remember(summary.exportedAt) {
        if (summary.exportedAt > 0L) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(Date(summary.exportedAt))
        } else {
            null
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Restore backup?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (exportedDate != null) {
                    Text(
                        "Exported $exportedDate",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    "${summary.conversations} chats · ${summary.messages} messages · " +
                        "${summary.projects} notebooks (${summary.sources} sources) · " +
                        "${summary.customPresets} custom presets · ${summary.images} images",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Restoring replaces your current local chats, notebooks, custom presets, and non-secret settings. Your Brave Search API key will be kept.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onConfirm) {
                Text(if (busy) "Restoring\u2026" else "Restore")
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun OfflineWikiCard(
    status: WikiStatus,
    adbPushPath: String,
    onImport: () -> Unit,
    onRefresh: () -> Unit,
    onTest: () -> Unit,
    onRemove: () -> Unit,
) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (status) {
                WikiStatus.NotInstalled -> {
                    Text("Not installed", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Import a built enwiki-nano.db file or push it via adb directly to app storage:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectionContainer {
                        Text(
                            "adb push enwiki-nano.db \"$adbPushPath\"",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onImport) { Text("Import .db") }
                        TextButton(onClick = onRefresh) { Text("Scan") }
                    }
                }
                is WikiStatus.Importing -> {
                    Text("Importing Wikipedia database…", style = MaterialTheme.typography.titleMedium)
                    if (status.totalBytes > 0L) {
                        val progress = (status.bytesCopied.toDouble() / status.totalBytes.toDouble())
                            .toFloat()
                            .coerceIn(0f, 1f)
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        Text(
                            "%.1f / %.1f MB".format(Locale.US, status.bytesCopied / 1e6, status.totalBytes / 1e6),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            "%.1f MB copied".format(Locale.US, status.bytesCopied / 1e6),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                is WikiStatus.Ready -> {
                    val info = status.info
                    Text("Ready (${info.fileName})", style = MaterialTheme.typography.titleMedium)
                    InfoLine("Articles", "%,d".format(Locale.US, info.articleCount))
                    InfoLine("Redirects", "%,d".format(Locale.US, info.redirectCount))
                    InfoLine("Size", formatBytes(info.fileSizeBytes))
                    if (info.builtAt.isNotBlank()) InfoLine("Built", info.builtAt.take(10))
                    if (info.ftsDetail.isNotBlank()) InfoLine("FTS detail", info.ftsDetail)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onTest) { Text("Test search") }
                        TextButton(onClick = onRefresh) { Text("Scan") }
                        TextButton(onClick = onRemove) { Text("Remove") }
                    }
                }
                is WikiStatus.Invalid -> {
                    Text("Database error", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                    Text(status.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onImport) { Text("Import .db") }
                        TextButton(onClick = onRefresh) { Text("Scan") }
                        TextButton(onClick = onRemove) { Text("Remove") }
                    }
                }
            }
        }
    }
}

@Composable
private fun WikiTestSearchDialog(
    busy: Boolean,
    results: List<WikiSearchHit>?,
    onSearch: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Test offline Wikipedia") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Query") },
                    placeholder = { Text("e.g. transistor, Apollo 11") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (results != null) {
                    if (results.isEmpty()) {
                        Text("No results found.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        LazyColumn(
                            modifier = Modifier.heightIn(max = 260.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(results, key = { it.articleId }) { hit ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(hit.title, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        hit.snippet,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = query.isNotBlank() && !busy,
                onClick = { onSearch(query) },
            ) { Text("Search") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.2f GB".format(Locale.US, bytes / 1e9)
    bytes >= 1_000_000L -> "%.1f MB".format(Locale.US, bytes / 1e6)
    bytes >= 1_000L -> "%.1f KB".format(Locale.US, bytes / 1e3)
    else -> "$bytes B"
}

@Composable
private fun ModelInfoCard(mode: NanoMode, info: ModelInfo?) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("Nano ${mode.label}", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.padding(top = 4.dp))
            if (info == null) {
                Text("Checking…")
                return@Column
            }
            val status = when (info.status) {
                FeatureStatus.AVAILABLE -> "Ready"
                FeatureStatus.DOWNLOADABLE -> "Not downloaded"
                FeatureStatus.DOWNLOADING -> "Downloading"
                else -> "Unavailable"
            }
            InfoLine("Status", status)
            InfoLine("Channel", info.channel.name.lowercase().replaceFirstChar { it.uppercase() })
            info.baseModelName?.let { InfoLine("Model", it) }
            info.thinkingAvailable?.let { InfoLine("Thinking", if (it) "Supported" else "Not supported") }
            info.systemPromptAvailable?.let { InfoLine("System prompt", if (it) "Supported" else "Not supported") }
            info.functionCallingAvailable?.let { InfoLine("Web search (tools)", if (it) "Supported" else "Not supported") }
            if (info.isReady) InfoLine("Images", "Up to $MAX_IMAGES_PER_REQUEST per message (~$IMAGE_TOKENS tokens each)")
            info.tokenLimit?.let { InfoLine("Context", "$it tokens (app uses ${minOf(it, info.mode.historyCap)})") }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.padding(vertical = 2.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
