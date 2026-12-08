package dev.nanochat

import android.app.Application
import android.content.ComponentCallbacks2
import dev.nanochat.ai.NanoEngine
import dev.nanochat.ai.VoiceInput
import dev.nanochat.ai.VoiceOutput
import dev.nanochat.ai.agent.AgentCheckpointStore
import dev.nanochat.ai.embeddings.EmbeddingIndexStore
import dev.nanochat.ai.embeddings.MlKitEmbeddingClient
import dev.nanochat.ai.miniapp.AndroidMiniAppRuntimeVerifier
import dev.nanochat.ai.miniapp.MiniAppRuntimeVerifier
import dev.nanochat.ai.sandbox.AndroidPythonSandbox
import dev.nanochat.ai.sandbox.CodeSandbox
import dev.nanochat.ai.wiki.WikiStore
import dev.nanochat.chat.ChatGenerator
import dev.nanochat.chat.ContextCompactor
import dev.nanochat.chat.NotebookSyncManager
import dev.nanochat.chat.TitleGenerator
import dev.nanochat.code.subagents.SubagentStore
import dev.nanochat.code.workspace.TurnSnapshotStore
import dev.nanochat.code.workspace.WorkspaceBackendFactory
import dev.nanochat.data.AttachmentStore
import dev.nanochat.data.BackupManager
import dev.nanochat.data.ChatDatabase
import dev.nanochat.data.ChatRepository
import dev.nanochat.data.CodeWorkspaceRepository
import dev.nanochat.data.ProjectRepository
import dev.nanochat.data.SavedMiniAppStore
import dev.nanochat.security.BiometricLockController
import dev.nanochat.settings.PresetStore
import dev.nanochat.settings.SettingsStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AppContainer(app: Application) {
    val appContext: android.content.Context = app
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = SettingsStore(app)
    val presets = PresetStore(app)
    val engine = NanoEngine()
    val db = ChatDatabase.create(app)
    val repo = ChatRepository(db.dao(), AttachmentStore.attachmentsDir(app))
    val projects = ProjectRepository(db.projectDao(), AttachmentStore.attachmentsDir(app))
    val attachments = AttachmentStore(app)
    val voice = VoiceInput()
    val voiceOutput = VoiceOutput(app)
    val notebookSync = NotebookSyncManager(repo, projects, engine, settings, scope)
    val compactor = ContextCompactor(repo, engine, settings, scope)
    val titleGenerator = TitleGenerator(repo, engine, settings, scope)
    val backupManager = BackupManager(app, db, settings, presets, attachments)
    val biometricLock = BiometricLockController()
    val wiki = WikiStore(app)
    val codeSandbox: CodeSandbox = AndroidPythonSandbox(app)
    val agentCheckpoints = AgentCheckpointStore(app)
    val savedMiniApps = SavedMiniAppStore(app)
    val miniAppVerifier: MiniAppRuntimeVerifier = AndroidMiniAppRuntimeVerifier(app)
    val embeddingClient = MlKitEmbeddingClient()
    val embeddingIndex = EmbeddingIndexStore(app)
    val codeWorkspaces = CodeWorkspaceRepository(db.codeWorkspaceDao(), File(app.filesDir, "code_workspaces"))
    val subagents = SubagentStore(app)
    val turnSnapshots = TurnSnapshotStore(File(app.filesDir, "code_snapshots"))
    val workspaceBackends = WorkspaceBackendFactory(app, codeWorkspaces)
    val generator = ChatGenerator(
        app,
        repo,
        engine,
        settings,
        presets,
        projects,
        notebookSync,
        titleGenerator,
        compactor,
        wiki,
        codeSandbox,
        agentCheckpoints,
        miniAppVerifier,
        embeddingClient,
        embeddingIndex,
    )
}

class NanoChatApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName().endsWith(":python_sandbox")) return
        container = AppContainer(this)
        container.scope.launch {
            runCatching {
                val keep = (container.repo.allAttachmentPaths() + container.projects.allSourceImagePaths()).toSet()
                container.attachments.pruneOrphans(keep)
            }
        }
        container.scope.launch {
            runCatching { container.wiki.refresh() }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::container.isInitialized) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            container.codeSandbox.release()
            container.embeddingClient.close()
            container.scope.launch {
                container.engine.clearCaches()
                container.engine.release(keep = null)
            }
        }
    }
}

val android.content.Context.container: AppContainer
    get() = (applicationContext as NanoChatApp).container
