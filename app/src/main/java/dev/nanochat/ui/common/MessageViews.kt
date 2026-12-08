package dev.nanochat.ui.common

import android.content.ClipData
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.rememberMarkdownState
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.WebSource
import dev.nanochat.ai.agent.AgentRunProgress
import dev.nanochat.ai.agent.AgentStepState
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.chat.formatTokensPerSecond
import dev.nanochat.code.agent.CodePlanJson
import dev.nanochat.code.agent.CodePlanStep
import dev.nanochat.code.agent.RunSummaryJson
import dev.nanochat.code.subagents.SubagentRunStatus
import dev.nanochat.code.subagents.SubagentRunTraceJson
import dev.nanochat.code.workspace.FileChangeSnapshot
import dev.nanochat.code.workspace.FileChangesJson
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.MessageEntity
import java.util.Locale
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private val NoTextSizeAnimation: Modifier.() -> Modifier = { this }

@Composable
fun UserBubble(
    text: String,
    modifier: Modifier = Modifier,
    attachments: List<AttachmentEntity> = emptyList(),
    onRetry: (() -> Unit)? = null,
    highlighted: Boolean = false,
    onEdit: (() -> Unit)? = null,
    onFork: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
            border = if (highlighted) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
            tonalElevation = if (highlighted) 4.dp else 0.dp,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AttachmentsView(attachments)
                if (text.isNotBlank()) SelectionContainer { Text(text, style = MaterialTheme.typography.bodyLarge) }
            }
        }
        if (onRetry != null || onEdit != null || onFork != null || onDelete != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (onRetry != null) {
                    TextButton(onClick = onRetry) {
                        Icon(Icons.Outlined.Refresh, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Retry")
                    }
                }
                if (onEdit != null || onFork != null || onDelete != null) {
                    var menuOpen by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Outlined.MoreVert, "Message actions", Modifier.size(18.dp))
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            if (onEdit != null) {
                                DropdownMenuItem(
                                    text = { Text("Edit") },
                                    leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                                    onClick = { menuOpen = false; onEdit() },
                                )
                            }
                            if (onFork != null) {
                                DropdownMenuItem(
                                    text = { Text("Fork chat here") },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Outlined.CallSplit, null) },
                                    onClick = { menuOpen = false; onFork() },
                                )
                            }
                            if (onDelete != null) {
                                DropdownMenuItem(
                                    text = { Text("Delete") },
                                    leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                                    onClick = { menuOpen = false; onDelete() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * A model reply: optional collapsible thoughts, markdown body, sources, action cards and a footer.
 * [streaming] shows a live indicator; [onRetry] is offered on errors and for the last reply.
 */
@Composable
fun ModelReply(
    text: String,
    thoughts: String?,
    label: String?,
    elapsedMs: Long?,
    status: String,
    error: String?,
    streaming: Boolean,
    onRetry: (() -> Unit)?,
    modifier: Modifier = Modifier,
    activity: String? = null,
    searchQuery: String? = null,
    sources: List<WebSource> = emptyList(),
    actionCards: List<ActionCard> = emptyList(),
    onLaunchAction: ((ActionCard) -> Unit)? = null,
    highlighted: Boolean = false,
    speaking: Boolean = false,
    onToggleSpeak: (() -> Unit)? = null,
    onFork: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onEscalate: (() -> Unit)? = null,
    onOpenSource: ((WebSource) -> Unit)? = null,
    agentProgress: AgentRunProgress? = null,
    onOpenMiniApp: ((ActionCard) -> Unit)? = null,
    autoRunMiniAppsInline: Boolean = true,
    onOpenSvgChart: ((ActionCard) -> Unit)? = null,
    onFixMiniAppError: ((ActionCard, String) -> Unit)? = null,
    savedMiniAppHtmlSet: Set<String> = emptySet(),
    onToggleSaveMiniApp: ((ActionCard) -> Unit)? = null,
    onApprovePlan: ((ActionCard) -> Unit)? = null,
    onOpenSubagentTrace: ((ActionCard) -> Unit)? = null,
    onOpenFileChanges: ((ActionCard) -> Unit)? = null,
) {
    Surface(
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else Color.Transparent,
        shape = MaterialTheme.shapes.medium,
        border = if (highlighted) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(if (highlighted) 10.dp else 0.dp)
                .let { if (!streaming) it.animateContentSize() else it },
        ) {
            if (streaming && agentProgress != null) {
                AgentProgressCard(agentProgress)
                Spacer(Modifier.padding(top = 8.dp))
            }
            if (!thoughts.isNullOrBlank()) {
                ThoughtsBlock(thoughts, thinkingNow = streaming && text.isEmpty())
                Spacer(Modifier.padding(top = 6.dp))
            }
            if (text.isNotEmpty()) {
                MarkdownBody(text = text, streaming = streaming, onOpenMiniApp = onOpenMiniApp)
            }
            if (status == MessageEntity.STATUS_ERROR) {
                if (text.isNotEmpty()) {
                    Spacer(Modifier.padding(top = 6.dp))
                }
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Text(
                        error ?: "Something went wrong.",
                        Modifier.padding(12.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            } else if (text.isEmpty() && streaming && agentProgress == null && (thoughts.isNullOrBlank() || activity != null)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(activity ?: "Nano is writing…", style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (sources.isNotEmpty()) {
                Spacer(Modifier.padding(top = 6.dp))
                SourcesBlock(searchQuery, sources, onOpenSource = onOpenSource)
            }
            if (actionCards.isNotEmpty()) {
                Spacer(Modifier.padding(top = 6.dp))
                ActionCardsBlock(
                    cards = actionCards,
                    streaming = streaming,
                    autoRunMiniAppsInline = autoRunMiniAppsInline,
                    onLaunchAction = onLaunchAction,
                    onOpenMiniApp = onOpenMiniApp,
                    onOpenSvgChart = onOpenSvgChart,
                    onFixMiniAppError = onFixMiniAppError,
                    savedMiniAppHtmlSet = savedMiniAppHtmlSet,
                    onToggleSaveMiniApp = onToggleSaveMiniApp,
                    onApprovePlan = onApprovePlan,
                    onOpenSubagentTrace = onOpenSubagentTrace,
                    onOpenFileChanges = onOpenFileChanges,
                )
            }
            if (!streaming) {
                ReplyFooter(
                    text = text,
                    thoughts = thoughts,
                    label = label,
                    elapsedMs = elapsedMs,
                    status = status,
                    onRetry = onRetry,
                    speaking = speaking,
                    onToggleSpeak = onToggleSpeak,
                    onFork = onFork,
                    onDelete = onDelete,
                    onEscalate = onEscalate,
                )
            }
        }
    }
}

@Composable
private fun ActionCardsBlock(
    cards: List<ActionCard>,
    streaming: Boolean,
    autoRunMiniAppsInline: Boolean,
    onLaunchAction: ((ActionCard) -> Unit)?,
    onOpenMiniApp: ((ActionCard) -> Unit)?,
    onOpenSvgChart: ((ActionCard) -> Unit)?,
    onFixMiniAppError: ((ActionCard, String) -> Unit)?,
    savedMiniAppHtmlSet: Set<String>,
    onToggleSaveMiniApp: ((ActionCard) -> Unit)?,
    onApprovePlan: ((ActionCard) -> Unit)? = null,
    onOpenSubagentTrace: ((ActionCard) -> Unit)? = null,
    onOpenFileChanges: ((ActionCard) -> Unit)? = null,
) {
    val hasRunSummary = cards.any { it.kind == ActionCardKind.RUN_SUMMARY }
    val primaryMiniAppCard = cards.firstOrNull { it.kind == ActionCardKind.MINI_APP }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        cards.forEach { card ->
            when (card.kind) {
                ActionCardKind.CODE_RUN -> CodeRunCard(card)
                ActionCardKind.AGENT_TRACE -> AgentTraceCard(card)
                ActionCardKind.CODE_PLAN -> CodePlanCard(card, onApprovePlan)
                ActionCardKind.SUBAGENT_RUN -> SubagentRunCard(card, onOpenSubagentTrace)
                ActionCardKind.FILE_CHANGES -> if (!hasRunSummary) {
                    FileChangesCard(card, onOpenFileChanges)
                }
                ActionCardKind.RUN_SUMMARY -> RunSummaryCard(
                    card = card,
                    miniAppCard = primaryMiniAppCard,
                    onOpenFileChanges = onOpenFileChanges,
                    onOpenMiniApp = onOpenMiniApp,
                )
                ActionCardKind.MINI_APP -> MiniAppCard(
                    card = card,
                    streaming = streaming,
                    autoRunInline = autoRunMiniAppsInline,
                    onOpenExpanded = onOpenMiniApp,
                    isSaved = card.params["html"].orEmpty() in savedMiniAppHtmlSet,
                    onToggleSave = onToggleSaveMiniApp,
                    onFixRuntimeError = onFixMiniAppError,
                )
                ActionCardKind.SVG_CHART -> SvgChartCard(
                    card = card,
                    streaming = streaming,
                    onOpenExpanded = onOpenSvgChart,
                )
                else -> {
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = actionCardIcon(card.kind),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = card.title,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (card.subtitle.isNotBlank()) {
                                Text(
                                    text = card.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                            FilledTonalButton(
                                onClick = { onLaunchAction?.invoke(card) },
                                enabled = onLaunchAction != null,
                            ) {
                                Text("Open")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentProgressCard(progress: AgentRunProgress) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    text = progress.phase,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${progress.callsUsed}/${progress.maxCalls} calls",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (progress.steps.isEmpty()) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                val leafSteps = progress.steps.filter { it.state != AgentStepState.SPLIT }
                val total = leafSteps.size.coerceAtLeast(1)
                val completedCount = leafSteps.count { it.state == AgentStepState.PASSED || it.state == AgentStepState.FAILED }
                val runningCount = leafSteps.count { it.state == AgentStepState.RUNNING }
                val fraction = ((completedCount + runningCount * 0.3f) / total.toFloat()).coerceIn(0.05f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    progress.steps.forEach { step ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StepStateIcon(step.state)
                            Text(
                                text = "${step.id}. ${step.title}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (step.state == AgentStepState.PENDING) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StepStateIcon(state: AgentStepState) {
    when (state) {
        AgentStepState.PASSED -> Icon(
            imageVector = Icons.Outlined.CheckCircle,
            contentDescription = "Passed",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp),
        )
        AgentStepState.FAILED -> Icon(
            imageVector = Icons.Outlined.ErrorOutline,
            contentDescription = "Failed",
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp),
        )
        AgentStepState.SPLIT -> Icon(
            imageVector = Icons.AutoMirrored.Outlined.CallSplit,
            contentDescription = "Split",
            tint = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(16.dp),
        )
        AgentStepState.RUNNING -> CircularProgressIndicator(
            modifier = Modifier.size(14.dp),
            strokeWidth = 2.dp,
        )
        AgentStepState.PENDING -> Icon(
            imageVector = Icons.Outlined.RadioButtonUnchecked,
            contentDescription = "Pending",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

private data class TraceStepUi(
    val id: String,
    val title: String,
    val state: AgentStepState,
    val attempts: Int,
    val summary: String,
    val error: String,
    val durationMs: Long = 0L,
)

@Composable
private fun AgentTraceCard(card: ActionCard) {
    val stepsJson = card.params["steps_json"].orEmpty()
    val filesJson = card.params["files_json"].orEmpty()
    var expanded by rememberSaveable(card.title, stepsJson) { mutableStateOf(false) }
    val completed = card.params["completed"] != "false"
    val parsedSteps = remember(stepsJson) { decodeTraceSteps(stepsJson) }
    val parsedFiles = remember(filesJson) { decodeTraceFiles(filesJson) }

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.AccountTree,
                    contentDescription = null,
                    tint = if (completed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = card.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (card.subtitle.isNotBlank()) {
                        Text(
                            text = card.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Collapse agent trace" else "Expand agent trace",
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    parsedSteps.forEach { st ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    StepStateIcon(st.state)
                                    Text(
                                        text = "${st.id}. ${st.title}",
                                        style = MaterialTheme.typography.labelLarge,
                                        modifier = Modifier.weight(1f),
                                    )
                                    val tryLabel = when {
                                        st.attempts == 1 -> "1 try"
                                        st.attempts > 1 -> "${st.attempts} tries"
                                        else -> ""
                                    }
                                    val durLabel = if (st.durationMs > 0L) "%.1fs".format(Locale.US, st.durationMs / 1000f) else ""
                                    val metaLabel = listOf(tryLabel, durLabel).filter { it.isNotEmpty() }.joinToString(" · ")
                                    if (metaLabel.isNotEmpty()) {
                                        Text(
                                            text = metaLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (st.summary.isNotBlank()) {
                                    Text(
                                        text = st.summary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (st.error.isNotBlank()) {
                                    Text(
                                        text = st.error,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                    parsedFiles.forEach { (filename, content) ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = filename,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            val lang = when {
                                filename.endsWith(".py") -> "python"
                                filename.endsWith(".html", ignoreCase = true) ||
                                    filename.endsWith(".htm", ignoreCase = true) -> "html"
                                filename.endsWith(".svg", ignoreCase = true) -> "xml"
                                else -> "text"
                            }
                            CodeBlockCard(language = lang, code = content)
                        }
                    }
                }
            }
        }
    }
}

private fun decodeTraceSteps(json: String): List<TraceStepUi> {
    if (json.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(json)
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val stateName = obj.optString("state", AgentStepState.PENDING.name)
                val state = AgentStepState.entries.firstOrNull { it.name == stateName } ?: AgentStepState.PENDING
                add(
                    TraceStepUi(
                        id = obj.optString("id", ""),
                        title = obj.optString("title", ""),
                        state = state,
                        attempts = obj.optInt("attempts", 0),
                        summary = obj.optString("summary", ""),
                        error = if (obj.isNull("error")) "" else obj.optString("error", ""),
                        durationMs = obj.optLong("duration_ms", 0L),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())
}

private fun decodeTraceFiles(json: String): List<Pair<String, String>> {
    if (json.isBlank()) return emptyList()
    return runCatching {
        val obj = JSONObject(json)
        buildList {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                if (!obj.isNull(name)) {
                    add(name to obj.optString(name, ""))
                }
            }
        }
    }.getOrDefault(emptyList())
}

@Composable
private fun CodeRunCard(card: ActionCard) {
    var expanded by rememberSaveable(card.title, card.subtitle, card.params["code"]) { mutableStateOf(false) }
    val ok = card.params["ok"] != "false"
    val code = card.params["code"].orEmpty()
    val output = card.params["output"].orEmpty()
    val error = card.params["error"].orEmpty()
    val distilled = card.params["distilled"] == "true"

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Terminal,
                    contentDescription = null,
                    tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = card.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (card.subtitle.isNotBlank()) {
                        Text(
                            text = card.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Collapse code run" else "Expand code run",
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (code.isNotBlank()) {
                        CodeBlockCard(language = "python", code = code)
                    }
                    val bodyText = when {
                        output.isNotBlank() -> output
                        error.isNotBlank() -> error
                        else -> "(no output)"
                    }
                    Surface(
                        color = if (ok) {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        } else {
                            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (ok) "Output" else "Error",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (ok) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    },
                                )
                                if (distilled) {
                                    Text(
                                        text = "Distilled by Nano",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            SelectionContainer {
                                Text(
                                    text = bodyText,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CodePlanCard(
    card: ActionCard,
    onApprovePlan: ((ActionCard) -> Unit)?,
) {
    val plan = remember(card.params) { CodePlanJson.decodeFromCardParams(card.params) }
    val title = plan?.title?.ifBlank { null } ?: card.title.ifBlank { "Implementation plan" }
    val summary = plan?.summary?.ifBlank { null } ?: card.subtitle

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Checklist,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (summary.isNotBlank()) {
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (plan?.approved == true) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Text(
                            text = "Approved",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            val designSpec = plan?.designSpec?.takeIf { it.isNotBlank() }?.trim()
            if (designSpec != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = designSpec,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }

            if (plan != null && plan.steps.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    plan.steps.forEachIndexed { index, step ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    CodePlanStepStatusIcon(step.status)
                                    Text(
                                        text = "${index + 1}. ${step.title}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (step.status == CodePlanStep.STATUS_SKIPPED) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                    val assignee = step.assignee.trim().removePrefix("@")
                                    if (assignee.isNotEmpty()) {
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer,
                                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        ) {
                                            Text(
                                                text = "@$assignee",
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                                if (step.details.isNotBlank()) {
                                    Text(
                                        text = step.details,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (step.acceptanceCheck.isNotBlank()) {
                                    Text(
                                        text = "Check: ${step.acceptanceCheck.trim()}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (step.note.isNotBlank()) {
                                    Text(
                                        text = step.note,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                if (step.files.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        step.files.forEach { filePath ->
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                            ) {
                                                Text(
                                                    text = filePath,
                                                    style = MaterialTheme.typography.labelSmall.copy(
                                                        fontFamily = FontFamily.Monospace,
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (plan != null && !plan.approved && onApprovePlan != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    FilledTonalButton(onClick = { onApprovePlan(card) }) {
                        Icon(
                            imageVector = Icons.Outlined.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Approve & Implement")
                    }
                }
            }
        }
    }
}

@Composable
private fun CodePlanStepStatusIcon(status: String) {
    when (status) {
        CodePlanStep.STATUS_DONE -> Icon(
            imageVector = Icons.Outlined.CheckCircle,
            contentDescription = "Done",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp),
        )
        CodePlanStep.STATUS_FAILED -> Icon(
            imageVector = Icons.Outlined.ErrorOutline,
            contentDescription = "Failed",
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp),
        )
        CodePlanStep.STATUS_IN_PROGRESS -> CircularProgressIndicator(
            modifier = Modifier.size(14.dp),
            strokeWidth = 2.dp,
        )
        CodePlanStep.STATUS_SKIPPED -> Icon(
            imageVector = Icons.Outlined.SkipNext,
            contentDescription = "Skipped",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        else -> Icon(
            imageVector = Icons.Outlined.RadioButtonUnchecked,
            contentDescription = "Pending",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubagentRunCard(
    card: ActionCard,
    onOpenSubagentTrace: ((ActionCard) -> Unit)?,
) {
    val trace = remember(card.params) { SubagentRunTraceJson.decodeFromCardParams(card.params) }
    var expanded by rememberSaveable(card.title, card.params["run_id"]) { mutableStateOf(false) }

    val handle = trace?.subagentHandle ?: card.params["handle"].orEmpty().ifBlank { "subagent" }
    val status = trace?.status ?: SubagentRunStatus.COMPLETED
    val toolCount = trace?.toolCalls?.size ?: (card.params["tool_count"]?.toIntOrNull() ?: 0)
    val durationMs = trace?.durationMs ?: (card.params["duration_ms"]?.toLongOrNull() ?: 0L)
    val durationLabel = if (durationMs > 0L) "%.1fs".format(Locale.US, durationMs / 1000f) else null
    val tierLabel = trace?.permissionTier?.label
    val reportPreview = trace?.report?.trim().orEmpty()

    val (statusLabel, statusContainer, statusContent) = when (status) {
        SubagentRunStatus.COMPLETED -> Triple(
            "Done",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        SubagentRunStatus.FAILED -> Triple(
            "Failed",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )
        SubagentRunStatus.CANCELLED -> Triple(
            "Cancelled",
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SubagentRunStatus.RUNNING -> Triple(
            "Running",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.SmartToy,
                    contentDescription = null,
                    tint = if (status == SubagentRunStatus.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "@$handle",
                            style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = statusContainer,
                            contentColor = statusContent,
                        ) {
                            Text(
                                text = statusLabel,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                            )
                        }
                    }
                    val meta = buildList {
                        tierLabel?.let { add(it) }
                        add(if (toolCount == 1) "1 tool" else "$toolCount tools")
                        durationLabel?.let { add(it) }
                    }.joinToString(" · ")
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Collapse subagent run" else "Expand subagent run",
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (trace != null && trace.task.isNotBlank()) {
                        Text(
                            text = trace.task,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (reportPreview.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = reportPreview.take(400) + if (reportPreview.length > 400) "…" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 8,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    }
                    if (trace != null && trace.modifiedFiles.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            trace.modifiedFiles.forEach { filePath ->
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                ) {
                                    Text(
                                        text = filePath,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontFamily = FontFamily.Monospace,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (onOpenSubagentTrace != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            FilledTonalButton(onClick = { onOpenSubagentTrace(card) }) {
                                Text("Inspect transcript")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileChangesCard(
    card: ActionCard,
    onOpenFileChanges: ((ActionCard) -> Unit)?,
) {
    val filesJson = card.params["files_json"]
    val items = remember(filesJson) { FileChangesJson.decodeSummaryItems(filesJson) }
    val fileCount = card.params["file_count"]?.toIntOrNull() ?: items.size
    val added = card.params["added"]?.toIntOrNull() ?: items.sumOf { it.addedLines }
    val removed = card.params["removed"]?.toIntOrNull() ?: items.sumOf { it.removedLines }
    val reverted = card.params["reverted"] == "true"

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Difference,
                    contentDescription = null,
                    tint = if (reverted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = card.title.ifBlank {
                                if (fileCount == 1) "1 file changed" else "$fileCount files changed"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (reverted) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ) {
                                Text(
                                    text = "Reverted",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "+$added",
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "-$removed",
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.error,
                        )
                        if (items.isEmpty() && card.subtitle.isNotBlank()) {
                            Text(
                                text = card.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (onOpenFileChanges != null) {
                    FilledTonalButton(
                        onClick = { onOpenFileChanges(card) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text("View diffs")
                    }
                }
            }

            if (items.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items.take(5).forEach { item ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Description,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                            val opLetter = when (item.operation) {
                                FileChangeSnapshot.OP_CREATE -> "A"
                                FileChangeSnapshot.OP_DELETE -> "D"
                                else -> "M"
                            }
                            Text(
                                text = opLetter,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = when (item.operation) {
                                    FileChangeSnapshot.OP_CREATE -> MaterialTheme.colorScheme.primary
                                    FileChangeSnapshot.OP_DELETE -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.tertiary
                                },
                            )
                            Text(
                                text = item.path,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "+${item.addedLines} -${item.removedLines}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (items.size > 5) {
                        Text(
                            text = "+${items.size - 5} more file(s)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunSummaryCard(
    card: ActionCard,
    miniAppCard: ActionCard?,
    onOpenFileChanges: ((ActionCard) -> Unit)?,
    onOpenMiniApp: ((ActionCard) -> Unit)?,
) {
    val summary = remember(card.params) { RunSummaryJson.decodeFromCardParams(card.params) }
    val hasFailure = summary != null && (
        summary.failedSteps > 0 ||
            summary.subagents.any { it.status == SubagentRunStatus.FAILED }
        )
    val durationLabel = summary?.elapsedMs?.takeIf { it > 0L }?.let {
        "%.1fs".format(Locale.US, it / 1000f)
    }
    val metaParts = buildList {
        if (summary != null && summary.totalSteps > 0) {
            val stepText = "${summary.completedSteps}/${summary.totalSteps} steps"
            add(if (summary.failedSteps > 0) "$stepText (${summary.failedSteps} failed)" else stepText)
        }
        durationLabel?.let { add(it) }
        summary?.tokPerSec?.let { add(it) }
    }

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (hasFailure) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = if (hasFailure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = summary?.planTitle ?: card.title.ifBlank { "Run complete" },
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (metaParts.isNotEmpty()) {
                        Text(
                            text = metaParts.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (summary != null && summary.subagents.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    summary.subagents.forEach { sub ->
                        val (bg, fg, mark) = when (sub.status) {
                            SubagentRunStatus.COMPLETED -> Triple(
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.onPrimaryContainer,
                                "✓",
                            )
                            SubagentRunStatus.FAILED -> Triple(
                                MaterialTheme.colorScheme.errorContainer,
                                MaterialTheme.colorScheme.onErrorContainer,
                                "✕",
                            )
                            else -> Triple(
                                MaterialTheme.colorScheme.surfaceContainerHighest,
                                MaterialTheme.colorScheme.onSurfaceVariant,
                                "–",
                            )
                        }
                        val subDur = if (sub.durationMs > 0L) {
                            " %.1fs".format(Locale.US, sub.durationMs / 1000f)
                        } else {
                            ""
                        }
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = bg,
                            contentColor = fg,
                        ) {
                            Text(
                                text = "@${sub.handle} $mark$subDur",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }

            if (summary != null && summary.fileCount > 0) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (summary.fileCount == 1) "1 file changed" else "${summary.fileCount} files changed",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "+${summary.addedLines}",
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "-${summary.removedLines}",
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    summary.files.take(4).forEach { item ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val opLetter = when (item.operation) {
                                FileChangeSnapshot.OP_CREATE -> "A"
                                FileChangeSnapshot.OP_DELETE -> "D"
                                else -> "M"
                            }
                            Text(
                                text = opLetter,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = when (item.operation) {
                                    FileChangeSnapshot.OP_CREATE -> MaterialTheme.colorScheme.primary
                                    FileChangeSnapshot.OP_DELETE -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.tertiary
                                },
                            )
                            Text(
                                text = item.path,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "+${item.addedLines} -${item.removedLines}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (summary.files.size > 4) {
                        Text(
                            text = "+${summary.files.size - 4} more file(s)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            val canViewDiffs = summary?.snapshotId != null && onOpenFileChanges != null
            val canOpenApp = miniAppCard != null && onOpenMiniApp != null
            if (canViewDiffs || canOpenApp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (canViewDiffs) {
                        OutlinedButton(
                            onClick = { onOpenFileChanges(card) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Difference,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("View diffs")
                        }
                    }
                    if (canOpenApp) {
                        FilledTonalButton(
                            onClick = { onOpenMiniApp(miniAppCard) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Open app")
                        }
                    }
                }
            }
        }
    }
}

private fun actionCardIcon(kind: ActionCardKind): ImageVector = when (kind) {
    ActionCardKind.ALARM -> Icons.Outlined.Alarm
    ActionCardKind.TIMER -> Icons.Outlined.Timer
    ActionCardKind.CALENDAR_EVENT -> Icons.Outlined.Event
    ActionCardKind.EMAIL -> Icons.Outlined.Email
    ActionCardKind.SMS -> Icons.Outlined.Sms
    ActionCardKind.CODE_RUN -> Icons.Outlined.Terminal
    ActionCardKind.AGENT_TRACE -> Icons.Outlined.AccountTree
    ActionCardKind.MINI_APP -> Icons.Outlined.Widgets
    ActionCardKind.SVG_CHART -> Icons.Outlined.BarChart
    ActionCardKind.CODE_PLAN -> Icons.Outlined.Checklist
    ActionCardKind.SUBAGENT_RUN -> Icons.Outlined.SmartToy
    ActionCardKind.FILE_CHANGES -> Icons.Outlined.Difference
    ActionCardKind.RUN_SUMMARY -> Icons.Outlined.CheckCircle
}

@Composable
private fun ReplyFooter(
    text: String,
    thoughts: String?,
    label: String?,
    elapsedMs: Long?,
    status: String,
    onRetry: (() -> Unit)?,
    speaking: Boolean,
    onToggleSpeak: (() -> Unit)?,
    onFork: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onEscalate: (() -> Unit)?,
) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val tokPerSec = remember(text, thoughts, elapsedMs) {
            formatTokensPerSecond(text, thoughts, elapsedMs)
        }
        val parts = buildList {
            label?.let { add(it) }
            elapsedMs?.let { add("%.1fs".format(Locale.US, it / 1000f)) }
            tokPerSec?.let { add(it) }
            if (status == MessageEntity.STATUS_STOPPED) add("stopped")
        }
        Text(
            parts.joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (text.isNotEmpty() && onToggleSpeak != null) {
            IconButton(onClick = onToggleSpeak, modifier = Modifier.size(36.dp)) {
                Icon(
                    if (speaking) Icons.Outlined.StopCircle else Icons.AutoMirrored.Outlined.VolumeUp,
                    if (speaking) "Stop reading aloud" else "Read aloud",
                    Modifier.size(18.dp),
                )
            }
        }
        if (text.isNotEmpty()) {
            IconButton(
                onClick = {
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Nano reply", text))) }
                },
                modifier = Modifier.size(36.dp),
            ) { Icon(Icons.Outlined.ContentCopy, "Copy", Modifier.size(18.dp)) }
            IconButton(
                onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    runCatching { context.startActivity(Intent.createChooser(send, null)) }
                },
                modifier = Modifier.size(36.dp),
            ) { Icon(Icons.Outlined.Share, "Share", Modifier.size(18.dp)) }
        }
        if (onRetry != null) {
            IconButton(onClick = onRetry, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Outlined.Refresh, "Regenerate", Modifier.size(18.dp))
            }
        }
        if (onEscalate != null) {
            TextButton(
                onClick = onEscalate,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier
                    .defaultMinSize(minWidth = 1.dp, minHeight = 32.dp)
                    .semantics { contentDescription = "Retry with Full + Thinking" },
            ) {
                Text("Full + Think", style = MaterialTheme.typography.labelSmall)
            }
        }
        if (onFork != null || onDelete != null) {
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Outlined.MoreVert, "Reply actions", Modifier.size(18.dp))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (onFork != null) {
                        DropdownMenuItem(
                            text = { Text("Fork chat here") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Outlined.CallSplit, null) },
                            onClick = { menuOpen = false; onFork() },
                        )
                    }
                    if (onDelete != null) {
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                            onClick = { menuOpen = false; onDelete() },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun MarkdownBody(
    text: String,
    modifier: Modifier = Modifier,
    streaming: Boolean = false,
    onOpenMiniApp: ((ActionCard) -> Unit)? = null,
) {
    val segments = remember(text) { splitMarkdownBlocks(text) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        segments.forEachIndexed { index, seg ->
            key(index) {
                when (seg) {
                    is MarkdownSegment.Prose -> SelectionContainer {
                        val markdownState = rememberMarkdownState(
                            content = seg.markdown,
                            retainState = true,
                            immediate = true,
                        )
                        Markdown(
                            markdownState = markdownState,
                            modifier = Modifier.fillMaxWidth(),
                            animations = if (streaming) {
                                markdownAnimations(animateTextSize = NoTextSizeAnimation)
                            } else {
                                markdownAnimations()
                            },
                        )
                    }
                    is MarkdownSegment.CodeBlock -> {
                        val openMiniApp = onOpenMiniApp
                        val isHtmlBlock = seg.language.equals("html", ignoreCase = true) ||
                            seg.language.equals("htm", ignoreCase = true)
                        val isRunnableHtml = if (isHtmlBlock) {
                            remember(seg.code) { MiniAppHtml.looksLikeMiniApp(seg.code) }
                        } else {
                            false
                        }
                        CodeBlockCard(
                            language = seg.language,
                            code = seg.code,
                            onRunAction = if (!streaming && isRunnableHtml && openMiniApp != null) {
                                {
                                    openMiniApp(
                                        ActionCard(
                                            kind = ActionCardKind.MINI_APP,
                                            title = MiniAppHtml.extractTitle(seg.code),
                                            subtitle = "HTML preview · offline",
                                            params = mapOf("html" to seg.code),
                                        ),
                                    )
                                }
                            } else {
                                null
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SourcesBlock(
    query: String?,
    sources: List<WebSource>,
    onOpenSource: ((WebSource) -> Unit)? = null,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.clickable { expanded = !expanded }.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Public, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text(
                    "Sources (${sources.size})" + (query?.let { " \u00b7 \u201c$it\u201d" } ?: ""),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
            }
            AnimatedVisibility(expanded) {
                Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    sources.forEachIndexed { i, s ->
                        Column(
                            Modifier.fillMaxWidth().clickable {
                                if (onOpenSource != null) {
                                    onOpenSource(s)
                                } else {
                                    runCatching { uriHandler.openUri(s.url) }
                                }
                            },
                        ) {
                            Text("[${i + 1}] ${s.title}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                s.url.removePrefix("https://").removePrefix("http://"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThoughtsBlock(thoughts: String, thinkingNow: Boolean) {
    var userOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(thinkingNow) {
        if (!thinkingNow) userOverride = null
    }
    val show = userOverride ?: thinkingNow
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.clickable { userOverride = !show }.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Psychology, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (thinkingNow) "Thinking…" else "Thoughts",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(if (show) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
            }
            AnimatedVisibility(show) {
                Text(
                    thoughts,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

