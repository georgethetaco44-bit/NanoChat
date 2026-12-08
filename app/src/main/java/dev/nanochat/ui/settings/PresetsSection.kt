package dev.nanochat.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nanochat.ai.NanoMode
import dev.nanochat.settings.PromptPreset
import dev.nanochat.settings.PromptTemplates
import java.util.Locale

@Composable
fun PresetsSection(
    presets: List<PromptPreset>,
    onSave: (PromptPreset) -> Unit,
    onDelete: (String) -> Unit,
) {
    var inspecting by remember { mutableStateOf<PromptPreset?>(null) }
    var editing by remember { mutableStateOf<PromptPreset?>(null) }
    var creatingNew by rememberSaveable { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Prompt presets",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        FilledTonalButton(onClick = { creatingNew = true }) {
            Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Add")
        }
    }

    presets.forEach { preset ->
        val summary = remember(preset) { presetSummary(preset) }
        ListItem(
            modifier = Modifier.clickable {
                if (preset.builtIn) {
                    inspecting = preset
                } else {
                    editing = preset
                }
            },
            headlineContent = { Text(preset.name) },
            overlineContent = { Text(summary) },
            supportingContent = {
                Text(
                    preset.systemPrompt,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = if (!preset.builtIn) {
                {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { editing = preset }) {
                            Icon(Icons.Outlined.Edit, contentDescription = "Edit ${preset.name}")
                        }
                        IconButton(onClick = { onDelete(preset.id) }) {
                            Icon(Icons.Outlined.Delete, contentDescription = "Delete ${preset.name}")
                        }
                    }
                }
            } else null,
        )
    }

    inspecting?.let { preset ->
        PresetReadOnlyDialog(
            preset = preset,
            onDismiss = { inspecting = null },
        )
    }

    if (creatingNew) {
        PresetEditDialog(
            initial = null,
            onDismiss = { creatingNew = false },
            onSave = { saved ->
                onSave(saved)
                creatingNew = false
            },
            onDelete = null,
        )
    }

    editing?.let { preset ->
        PresetEditDialog(
            initial = preset,
            onDismiss = { editing = null },
            onSave = { saved ->
                onSave(saved)
                editing = null
            },
            onDelete = {
                onDelete(preset.id)
                editing = null
            },
        )
    }
}

private fun presetSummary(preset: PromptPreset): String {
    val parts = ArrayList<String>(6)
    parts += if (preset.builtIn) "Built-in" else "Custom"
    preset.defaultMode?.let { parts += it.label }
    preset.defaultThinking?.let { parts += if (it) "Thinking" else "No thinking" }
    preset.defaultWebSearch?.let { parts += if (it) "Web" else "No web" }
    preset.temperature?.let { parts += "Temp %.2f".format(Locale.US, it) }
    preset.maxOutputTokens?.let { parts += "$it tok" }
    return parts.joinToString(" · ")
}

@Composable
private fun PresetReadOnlyDialog(
    preset: PromptPreset,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(preset.name) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    presetSummary(preset),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    preset.systemPrompt,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (preset.temperature != null || preset.maxOutputTokens != null) {
                    val details = buildList {
                        preset.temperature?.let { add("Temperature: %.2f".format(Locale.US, it)) }
                        preset.maxOutputTokens?.let { add("Max output tokens: $it") }
                    }.joinToString(" · ")
                    Text(
                        details,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun PresetEditDialog(
    initial: PromptPreset?,
    onDismiss: () -> Unit,
    onSave: (PromptPreset) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var name by rememberSaveable(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var systemPrompt by rememberSaveable(initial?.id) { mutableStateOf(initial?.systemPrompt.orEmpty()) }
    var defaultMode by remember(initial?.id) { mutableStateOf(initial?.defaultMode) }
    var defaultThinking by remember(initial?.id) { mutableStateOf(initial?.defaultThinking) }
    var defaultWebSearch by remember(initial?.id) { mutableStateOf(initial?.defaultWebSearch) }
    var customTemperatureEnabled by rememberSaveable(initial?.id) { mutableStateOf(initial?.temperature != null) }
    var temperatureValue by rememberSaveable(initial?.id) {
        mutableStateOf((initial?.temperature ?: 0.7f).coerceIn(0f, 1.5f))
    }
    var maxOutputTokens by rememberSaveable(initial?.id) { mutableStateOf(initial?.maxOutputTokens) }

    val canSave = name.isNotBlank() && systemPrompt.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New preset" else "Edit preset") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = { systemPrompt = it },
                    label = { Text("System prompt") },
                    supportingText = {
                        Text("Variables: ${PromptTemplates.SUPPORTED_VARIABLES.joinToString(", ")}")
                    },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                DefaultChoiceRow(
                    label = "Mode",
                    options = listOf(
                        "Default" to null,
                        "Fast" to NanoMode.FAST,
                        "Full" to NanoMode.FULL,
                    ),
                    selected = defaultMode,
                    onSelect = { defaultMode = it },
                )
                DefaultChoiceRow(
                    label = "Thinking",
                    options = listOf(
                        "Default" to null,
                        "On" to true,
                        "Off" to false,
                    ),
                    selected = defaultThinking,
                    onSelect = { defaultThinking = it },
                )
                DefaultChoiceRow(
                    label = "Web",
                    options = listOf(
                        "Default" to null,
                        "On" to true,
                        "Off" to false,
                    ),
                    selected = defaultWebSearch,
                    onSelect = { defaultWebSearch = it },
                )
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Custom temperature",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                if (customTemperatureEnabled) "%.2f".format(Locale.US, temperatureValue)
                                else "Global / model default",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = customTemperatureEnabled,
                            onCheckedChange = { customTemperatureEnabled = it },
                        )
                    }
                    if (customTemperatureEnabled) {
                        Slider(
                            value = temperatureValue,
                            onValueChange = { temperatureValue = it },
                            valueRange = 0f..1.5f,
                        )
                    }
                }
                DefaultChoiceRow(
                    label = "Max output tokens",
                    options = listOf(
                        "Default" to null,
                        "512" to 512,
                        "1024" to 1024,
                        "2048" to 2048,
                        "4096" to 4096,
                    ),
                    selected = maxOutputTokens,
                    onSelect = { maxOutputTokens = it },
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSave,
                onClick = {
                    onSave(
                        PromptPreset(
                            id = initial?.id.orEmpty(),
                            name = name.trim(),
                            systemPrompt = systemPrompt.trim(),
                            defaultMode = defaultMode,
                            defaultThinking = defaultThinking,
                            defaultWebSearch = defaultWebSearch,
                            builtIn = false,
                            temperature = if (customTemperatureEnabled) temperatureValue else null,
                            maxOutputTokens = maxOutputTokens,
                        )
                    )
                },
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) {
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        },
    )
}

@Composable
private fun <T> DefaultChoiceRow(
    label: String,
    options: List<Pair<String, T>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { (title, value) ->
                FilterChip(
                    selected = selected == value,
                    onClick = { onSelect(value) },
                    label = { Text(title) },
                )
            }
        }
    }
}
