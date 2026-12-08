package dev.nanochat.ui.common

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nanochat.ai.NanoMode
import dev.nanochat.settings.PromptPreset

/** Fast | Full segmented button plus Thinking and (optionally) Web, Wiki and Preset chips. */
@Composable
fun ModelControls(
    mode: NanoMode,
    thinking: Boolean,
    thinkingAvailable: Boolean?,
    enabled: Boolean,
    onModeChange: (NanoMode) -> Unit,
    onThinkingChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    web: Boolean = false,
    /** null hides the chip; false shows it disabled (no API key or no function calling). */
    webAvailable: Boolean? = null,
    webDisabledLabel: String = "Web (no key)",
    onWebChange: (Boolean) -> Unit = {},
    wiki: Boolean = false,
    /** null or false hides the chip so users without an installed offline Wikipedia DB don't see clutter. */
    wikiAvailable: Boolean? = null,
    onWikiChange: (Boolean) -> Unit = {},
    presets: List<PromptPreset> = emptyList(),
    activePreset: PromptPreset? = null,
    onPresetChange: ((PromptPreset?) -> Unit)? = null,
    agent: Boolean = false,
    agentAvailable: Boolean? = null,
    onAgentChange: (Boolean) -> Unit = {},
) {
    Row(modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        SingleChoiceSegmentedButtonRow(Modifier.widthIn(max = 220.dp)) {
            NanoMode.entries.forEachIndexed { i, m ->
                SegmentedButton(
                    selected = mode == m,
                    onClick = { onModeChange(m) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(i, NanoMode.entries.size),
                    icon = {
                        SegmentedButtonDefaults.Icon(active = mode == m) {
                            Icon(
                                if (m == NanoMode.FAST) Icons.Outlined.Bolt else Icons.Outlined.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(SegmentedButtonDefaults.IconSize),
                            )
                        }
                    },
                ) { Text(m.label) }
            }
        }
        val unsupported = thinkingAvailable == false
        FilterChip(
            selected = thinking && !unsupported,
            onClick = { onThinkingChange(!thinking) },
            enabled = enabled && !unsupported,
            label = { Text(if (unsupported) "No thinking" else "Thinking") },
            leadingIcon = {
                Icon(
                    if (thinking && !unsupported) Icons.Outlined.Check else Icons.Outlined.Psychology,
                    contentDescription = null,
                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                )
            },
        )
        if (agentAvailable != null) {
            FilterChip(
                selected = agent && agentAvailable,
                onClick = { onAgentChange(!agent) },
                enabled = enabled && agentAvailable,
                label = { Text("Agent") },
                leadingIcon = {
                    Icon(
                        if (agent && agentAvailable) Icons.Outlined.Check else Icons.Outlined.AccountTree,
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                },
            )
        }
        if (webAvailable != null) {
            FilterChip(
                selected = web && webAvailable,
                onClick = { onWebChange(!web) },
                enabled = enabled && webAvailable,
                label = { Text(if (webAvailable) "Web" else webDisabledLabel) },
                leadingIcon = {
                    Icon(
                        if (web && webAvailable) Icons.Outlined.Check else Icons.Outlined.Public,
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                },
            )
        }
        if (wikiAvailable == true) {
            FilterChip(
                selected = wiki,
                onClick = { onWikiChange(!wiki) },
                enabled = enabled,
                label = { Text("Wiki") },
                leadingIcon = {
                    Icon(
                        if (wiki) Icons.Outlined.Check else Icons.AutoMirrored.Outlined.MenuBook,
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                },
            )
        }
        if (onPresetChange != null) {
            PresetChip(
                presets = presets,
                activePreset = activePreset,
                enabled = enabled,
                onSelect = onPresetChange,
            )
        }
    }
}

@Composable
fun PresetChip(
    presets: List<PromptPreset>,
    activePreset: PromptPreset?,
    enabled: Boolean,
    onSelect: (PromptPreset?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        FilterChip(
            selected = activePreset != null,
            onClick = { expanded = true },
            enabled = enabled,
            label = { Text(activePreset?.name ?: "Preset", maxLines = 1) },
            leadingIcon = {
                Icon(
                    if (activePreset != null) Icons.Outlined.Check else Icons.Outlined.Tune,
                    contentDescription = null,
                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                )
            },
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            DropdownMenuItem(
                text = { Text("None (Default)") },
                leadingIcon = if (activePreset == null) {
                    { Icon(Icons.Outlined.Check, contentDescription = null) }
                } else null,
                onClick = {
                    expanded = false
                    onSelect(null)
                },
            )
            presets.forEach { p ->
                DropdownMenuItem(
                    text = { Text(p.name) },
                    leadingIcon = if (activePreset?.id == p.id) {
                        { Icon(Icons.Outlined.Check, contentDescription = null) }
                    } else null,
                    onClick = {
                        expanded = false
                        onSelect(p)
                    },
                )
            }
        }
    }
}

/** Shown when the selected model isn't ready. Hidden when it is. */
@Composable
fun ModelStatusBanner(state: ModelUi, onDownload: (NanoMode) -> Unit, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    if (state is ModelUi.Ready) return
    val colors = MaterialTheme.colorScheme
    val isError = state is ModelUi.Failed || state is ModelUi.Unavailable
    val contentColor = if (isError) colors.onErrorContainer else colors.onSecondaryContainer
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = if (isError) colors.errorContainer else colors.secondaryContainer,
        contentColor = contentColor,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (state) {
                    ModelUi.Checking -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    is ModelUi.NeedsDownload, is ModelUi.Downloading -> Icon(Icons.Outlined.CloudDownload, null)
                    else -> Icon(Icons.Outlined.ErrorOutline, null)
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    when (state) {
                        ModelUi.Checking -> "Checking Gemini Nano…"
                        is ModelUi.NeedsDownload -> "Nano ${state.info.mode.label} needs to be downloaded."
                        is ModelUi.Downloading -> "Downloading Nano ${state.mode.label}…"
                        is ModelUi.Unavailable ->
                            "Nano ${state.info.mode.label} isn't available on this device (AICore may still be setting up)."
                        is ModelUi.Failed -> "Nano ${state.mode.label}: ${state.message}"
                        is ModelUi.Ready -> ""
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                when (state) {
                    is ModelUi.NeedsDownload -> TextButton(
                        onClick = { onDownload(state.info.mode) },
                        colors = ButtonDefaults.textButtonColors(contentColor = contentColor),
                    ) { Text("Download") }
                    is ModelUi.Unavailable, is ModelUi.Failed -> TextButton(
                        onClick = onRetry,
                        colors = ButtonDefaults.textButtonColors(contentColor = contentColor),
                    ) { Text("Retry") }
                    else -> Unit
                }
            }
            if (state is ModelUi.Downloading) {
                Spacer(Modifier.padding(top = 8.dp))
                if (state.total > 0) {
                    LinearProgressIndicator(
                        progress = { (state.bytes.toFloat() / state.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "%.0f / %.0f MB".format(state.bytes / 1e6, state.total / 1e6),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }
}
