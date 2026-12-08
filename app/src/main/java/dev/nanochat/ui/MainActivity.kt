package dev.nanochat.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.nanochat.container
import dev.nanochat.security.BiometricLockScreen
import dev.nanochat.security.authenticate
import dev.nanochat.ui.chat.ChatScreen
import dev.nanochat.ui.chat.ChatViewModel
import dev.nanochat.ui.code.CodeScreen
import dev.nanochat.ui.code.CodeViewModel
import dev.nanochat.ui.list.ConversationListScreen
import dev.nanochat.ui.list.ConversationListViewModel
import dev.nanochat.ui.projects.ProjectDetailScreen
import dev.nanochat.ui.projects.ProjectDetailViewModel
import dev.nanochat.ui.settings.SettingsScreen
import dev.nanochat.ui.settings.SettingsViewModel
import dev.nanochat.ui.theme.NanoChatTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** Conversation to open, from the widget or quick-ask "Open in app". */
    private val pendingOpen = MutableStateFlow<Long?>(null)
    private val settingsLoaded = MutableStateFlow(false)
    @Volatile private var biometricEnabled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handle(intent)
        val app = container
        lifecycleScope.launch {
            app.settings.settings.collect { s ->
                val firstLoad = !settingsLoaded.value
                biometricEnabled = s.biometricLockEnabled
                settingsLoaded.value = true
                if (firstLoad && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    app.biometricLock.onAppStarted(s.biometricLockEnabled)
                }
            }
        }
        setContent {
            NanoChatTheme {
                val loaded by settingsLoaded.collectAsStateWithLifecycle()
                val isLocked by app.biometricLock.isLocked.collectAsStateWithLifecycle()
                var biometricError by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(isLocked) {
                    if (!isLocked) biometricError = null
                }

                if (!loaded) {
                    Surface(Modifier.fillMaxSize()) {}
                } else {
                    val nav = rememberNavController()
                    val open by pendingOpen.collectAsStateWithLifecycle()
                    LaunchedEffect(open) {
                        open?.let { id ->
                            val isCodeSession = if (id > 0L) {
                                app.repo.conversationOnce(id)?.agentMode == true
                            } else {
                                false
                            }
                            val current = nav.currentBackStackEntry
                            val currentRoute = current?.destination?.route.orEmpty()
                            val currentChatId = when {
                                currentRoute.startsWith("chat/{id}") ->
                                    current?.savedStateHandle?.get<Long>(ChatViewModel.KEY_CONVERSATION_ID)
                                        ?: current?.arguments?.getLong("id")
                                currentRoute.startsWith("code/{id}") ->
                                    current?.savedStateHandle?.get<Long>(CodeViewModel.KEY_CONVERSATION_ID)
                                        ?: current?.arguments?.getLong("id")
                                else -> null
                            }
                            val targetRoute = if (isCodeSession) "code/$id" else "chat/$id"
                            val routeMatches = if (isCodeSession) {
                                currentRoute.startsWith("code/{id}")
                            } else {
                                currentRoute.startsWith("chat/{id}")
                            }
                            if (currentChatId != id || !routeMatches) {
                                nav.navigate(targetRoute) {
                                    popUpTo("list")
                                    launchSingleTop = true
                                }
                            }
                            pendingOpen.value = null
                        }
                    }
                    Box(Modifier.fillMaxSize()) {
                        NavHost(nav, startDestination = "list") {
                            composable("list") {
                                ConversationListScreen(
                                    vm = viewModel { ConversationListViewModel(app) },
                                    onOpen = { nav.navigate("chat/$it") },
                                    onNew = { nav.navigate("chat/0") },
                                    onOpenProject = { nav.navigate("project/$it") },
                                    onSettings = { nav.navigate("settings") },
                                    onOpenMatch = { id, q ->
                                        if (q.isNullOrBlank()) {
                                            nav.navigate("chat/$id")
                                        } else {
                                            nav.navigate("chat/$id?query=${Uri.encode(q)}")
                                        }
                                    },
                                    onNewIncognito = { nav.navigate("chat/0?incognito=true") },
                                    onOpenCodeSession = { id, q ->
                                        if (q.isNullOrBlank()) {
                                            nav.navigate("code/$id")
                                        } else {
                                            nav.navigate("code/$id?query=${Uri.encode(q)}")
                                        }
                                    },
                                    onNewCodeSession = { workspaceId, buildApp ->
                                        val params = buildList {
                                            if (workspaceId != null && workspaceId > 0L) add("workspaceId=$workspaceId")
                                            if (buildApp) add("buildApp=true")
                                        }
                                        val suffix = if (params.isEmpty()) "" else "?" + params.joinToString("&")
                                        nav.navigate("code/0$suffix")
                                    },
                                    onOpenSourceConversation = { id ->
                                        pendingOpen.value = id
                                    },
                                )
                            }
                            composable(
                                "project/{projectId}",
                                arguments = listOf(navArgument("projectId") { type = NavType.LongType }),
                            ) { entry ->
                                val projectId = entry.arguments?.getLong("projectId") ?: 0L
                                ProjectDetailScreen(
                                    vm = viewModel { ProjectDetailViewModel(app, projectId) },
                                    onBack = { nav.popBackStack() },
                                    onOpenChat = { nav.navigate("chat/$it") },
                                    onNewChat = { nav.navigate("chat/0?projectId=$it") },
                                )
                            }
                            composable(
                                "chat/{id}?projectId={projectId}&query={query}&incognito={incognito}",
                                arguments = listOf(
                                    navArgument("id") { type = NavType.LongType },
                                    navArgument("projectId") {
                                        type = NavType.LongType
                                        defaultValue = -1L
                                    },
                                    navArgument("query") {
                                        type = NavType.StringType
                                        nullable = true
                                        defaultValue = null
                                    },
                                    navArgument("incognito") {
                                        type = NavType.BoolType
                                        defaultValue = false
                                    },
                                ),
                            ) { entry ->
                                val id = entry.arguments?.getLong("id") ?: 0L
                                val projectId = entry.arguments?.getLong("projectId")?.takeIf { it > 0L }
                                val query = entry.arguments?.getString("query")?.takeIf { it.isNotBlank() }
                                val incognito = entry.arguments?.getBoolean("incognito") ?: false
                                ChatScreen(
                                    vm = viewModel {
                                        ChatViewModel(
                                            c = app,
                                            initialId = id,
                                            initialProjectId = projectId,
                                            savedState = createSavedStateHandle(),
                                            initialSearchQuery = query,
                                            initialIncognito = incognito,
                                        )
                                    },
                                    onBack = { nav.popBackStack() },
                                    onOpenProject = { pid -> nav.navigate("project/$pid") { launchSingleTop = true } },
                                    onOpenForked = { forkedId -> nav.navigate("chat/$forkedId") },
                                )
                            }
                            composable(
                                "code/{id}?workspaceId={workspaceId}&query={query}&buildApp={buildApp}",
                                arguments = listOf(
                                    navArgument("id") { type = NavType.LongType },
                                    navArgument("workspaceId") {
                                        type = NavType.LongType
                                        defaultValue = -1L
                                    },
                                    navArgument("query") {
                                        type = NavType.StringType
                                        nullable = true
                                        defaultValue = null
                                    },
                                    navArgument("buildApp") {
                                        type = NavType.BoolType
                                        defaultValue = false
                                    },
                                ),
                            ) { entry ->
                                val id = entry.arguments?.getLong("id") ?: 0L
                                val workspaceId = entry.arguments?.getLong("workspaceId")?.takeIf { it > 0L }
                                val query = entry.arguments?.getString("query")?.takeIf { it.isNotBlank() }
                                val buildApp = entry.arguments?.getBoolean("buildApp") ?: false
                                CodeScreen(
                                    vm = viewModel {
                                        CodeViewModel(
                                            c = app,
                                            initialId = id,
                                            initialWorkspaceId = workspaceId,
                                            savedState = createSavedStateHandle(),
                                            initialSearchQuery = query,
                                            initialBuildApp = buildApp,
                                        )
                                    },
                                    onBack = { nav.popBackStack() },
                                    onOpenForked = { forkedId -> nav.navigate("code/$forkedId") },
                                )
                            }
                            composable("settings") {
                                SettingsScreen(vm = viewModel { SettingsViewModel(app) }, onBack = { nav.popBackStack() })
                            }
                        }

                        if (isLocked) {
                            BiometricLockScreen(
                                onUnlockClick = {
                                    biometricError = null
                                    authenticate(
                                        context = this@MainActivity,
                                        onSuccess = {
                                            biometricError = null
                                            app.biometricLock.unlock()
                                        },
                                        onFailure = { err ->
                                            biometricError = err
                                        },
                                    )
                                },
                                errorMessage = biometricError,
                                autoPrompt = true,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (settingsLoaded.value) {
            container.biometricLock.onAppStarted(biometricEnabled)
        }
    }

    override fun onStop() {
        super.onStop()
        if (settingsLoaded.value) {
            container.biometricLock.onAppStopped(biometricEnabled, isChangingConfigurations)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val id = intent?.getLongExtra(EXTRA_CONVERSATION_ID, -1L) ?: -1L
        if (id >= 0) pendingOpen.value = id
    }

    companion object {
        const val EXTRA_CONVERSATION_ID = "conversation_id"

        fun openConversation(context: Context, id: Long) = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_CONVERSATION_ID, id)
    }
}
