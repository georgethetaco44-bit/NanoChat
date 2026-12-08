package dev.nanochat.ui.code

import android.text.format.DateUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nanochat.code.workspace.FileChangeSnapshot
import dev.nanochat.code.workspace.TurnChangeSnapshot

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChangesDiffSheet(
    snapshots: List<TurnChangeSnapshot>,
    generating: Boolean,
    initialSnapshotId: String? = null,
    onRevertSnapshot: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sorted = remember(snapshots) { snapshots.sortedByDescending { it.timestamp } }
    var confirmingRevert by remember { mutableStateOf<TurnChangeSnapshot?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Difference,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Workspace Changes",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    val activeCount = remember(sorted) { sorted.count { !it.reverted } }
                    Text(
                        text = if (sorted.isEmpty()) {
                            "No recorded edits yet"
                        } else {
                            "${sorted.size} turn(s) · $activeCount active"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            HorizontalDivider()

            if (sorted.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Edits made by Nano or the built-in editor appear here with full diffs and 1-tap revert.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(sorted, key = { it.id }) { snapshot ->
                        TurnSnapshotCard(
                            snapshot = snapshot,
                            initiallyExpanded = initialSnapshotId == snapshot.id ||
                                (initialSnapshotId == null && snapshot.id == sorted.first().id),
                            canRevert = !snapshot.reverted && !generating,
                            onRequestRevert = { confirmingRevert = snapshot },
                        )
                    }
                }
            }
        }
    }

    confirmingRevert?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmingRevert = null },
            title = { Text("Revert this turn?") },
            text = {
                Text(
                    "Restore ${target.changes.size} file(s) from “${target.summary.ifBlank { "Workspace edit" }}” back to their state before this turn?",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingRevert = null
                        onRevertSnapshot(target.id)
                    },
                ) {
                    Text("Revert")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingRevert = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun TurnSnapshotCard(
    snapshot: TurnChangeSnapshot,
    initiallyExpanded: Boolean,
    canRevert: Boolean,
    onRequestRevert: () -> Unit,
) {
    var expanded by rememberSaveable(snapshot.id) { mutableStateOf(initiallyExpanded) }
    val totalAdded = remember(snapshot.changes) { snapshot.changes.sumOf { it.addedLines } }
    val totalRemoved = remember(snapshot.changes) { snapshot.changes.sumOf { it.removedLines } }
    val relativeTime = remember(snapshot.timestamp) {
        DateUtils.getRelativeTimeSpanString(
            snapshot.timestamp,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS,
        ).toString()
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
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = snapshot.summary.ifBlank { "Workspace edits" },
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (snapshot.reverted) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ) {
                                Text(
                                    text = "Reverted",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${snapshot.changes.size} file(s)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "+$totalAdded",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "-$totalRemoved",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = "· $relativeTime",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Collapse turn" else "Expand turn",
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    snapshot.changes.forEach { change ->
                        FileDiffRow(change = change)
                    }
                    if (!snapshot.reverted) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            FilledTonalButton(
                                onClick = onRequestRevert,
                                enabled = canRevert,
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.Undo,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text("Revert turn")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileDiffRow(change: FileChangeSnapshot) {
    var expanded by rememberSaveable(change.path, change.operation, change.addedLines, change.removedLines) {
        mutableStateOf(true)
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Description,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                OperationBadge(change.operation)
                Text(
                    text = change.path,
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "+${change.addedLines} -${change.removedLines}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                UnifiedDiffView(
                    diff = change.diff,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                )
            }
        }
    }
}

@Composable
internal fun OperationBadge(operation: String) {
    val (label, container, content) = when (operation.uppercase()) {
        FileChangeSnapshot.OP_CREATE -> Triple(
            "CREATE",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        FileChangeSnapshot.OP_DELETE -> Triple(
            "DELETE",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )
        else -> Triple(
            "EDIT",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
        )
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = container,
        contentColor = content,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

@Composable
internal fun UnifiedDiffView(
    diff: String,
    modifier: Modifier = Modifier,
) {
    val lines = remember(diff) { diff.replace("\r\n", "\n").lines() }
    val addBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
    val addFg = MaterialTheme.colorScheme.onPrimaryContainer
    val delBg = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
    val delFg = MaterialTheme.colorScheme.onErrorContainer
    val hunkBg = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f)
    val hunkFg = MaterialTheme.colorScheme.onSecondaryContainer
    val normalFg = MaterialTheme.colorScheme.onSurface

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier,
    ) {
        if (diff.isBlank()) {
            Text(
                text = "(no textual diff)",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(8.dp),
            )
        } else {
            SelectionContainer {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(vertical = 6.dp),
                ) {
                    lines.forEach { line ->
                        val (bg, fg) = when {
                            line.startsWith("+++") || line.startsWith("---") ->
                                Color.Transparent to MaterialTheme.colorScheme.onSurfaceVariant
                            line.startsWith("@@") -> hunkBg to hunkFg
                            line.startsWith("+") -> addBg to addFg
                            line.startsWith("-") -> delBg to delFg
                            else -> Color.Transparent to normalFg
                        }
                        Text(
                            text = if (line.isEmpty()) " " else line,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = fg,
                            softWrap = false,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(bg)
                                .padding(horizontal = 8.dp, vertical = 1.dp),
                        )
                    }
                }
            }
        }
    }
}
