package dev.nanochat.ui.common

import android.content.ClipData
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

sealed interface MarkdownSegment {
    data class Prose(val markdown: String) : MarkdownSegment
    data class CodeBlock(val language: String, val code: String) : MarkdownSegment
}

private val WHITESPACE_REGEX = Regex("\\s+")

internal fun splitMarkdownBlocks(markdown: String): List<MarkdownSegment> {
    if (markdown.isEmpty()) return emptyList()
    val lines = markdown.replace("\r\n", "\n").lines()
    val segments = mutableListOf<MarkdownSegment>()
    val proseLines = mutableListOf<String>()
    val codeLines = mutableListOf<String>()

    var inCodeBlock = false
    var openChar = '`'
    var openLen = 3
    var codeLang = ""

    fun flushProse() {
        if (proseLines.any { it.isNotBlank() }) {
            segments += MarkdownSegment.Prose(proseLines.joinToString("\n").trim('\n'))
        }
        proseLines.clear()
    }

    for (line in lines) {
        if (!inCodeBlock) {
            val trimmedStart = line.trimStart(' ')
            val indent = line.length - trimmedStart.length
            val firstChar = trimmedStart.firstOrNull()
            if (indent <= 3 && (firstChar == '`' || firstChar == '~')) {
                val fenceLen = trimmedStart.takeWhile { it == firstChar }.length
                if (fenceLen >= 3) {
                    val info = trimmedStart.substring(fenceLen).trim()
                    if (firstChar != '`' || !info.contains('`')) {
                        flushProse()
                        inCodeBlock = true
                        openChar = firstChar
                        openLen = fenceLen
                        codeLang = info.split(WHITESPACE_REGEX).firstOrNull().orEmpty()
                        codeLines.clear()
                        continue
                    }
                }
            }
            proseLines += line
        } else {
            val trimmedStart = line.trimStart(' ', '\t')
            if (trimmedStart.isNotEmpty() && trimmedStart[0] == openChar) {
                val closeLen = trimmedStart.takeWhile { it == openChar }.length
                if (closeLen >= openLen && trimmedStart.substring(closeLen).all { it == ' ' || it == '\t' }) {
                    segments += MarkdownSegment.CodeBlock(codeLang, codeLines.joinToString("\n"))
                    codeLines.clear()
                    inCodeBlock = false
                    continue
                }
            }
            codeLines += line
        }
    }

    if (inCodeBlock) {
        segments += MarkdownSegment.CodeBlock(codeLang, codeLines.joinToString("\n"))
    } else {
        flushProse()
    }

    return segments
}

@Composable
internal fun CodeBlockCard(
    language: String,
    code: String,
    modifier: Modifier = Modifier,
    onRunAction: (() -> Unit)? = null,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = language.ifEmpty { "code" },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (onRunAction != null) {
                    TextButton(
                        onClick = onRunAction,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Run", style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (copied) {
                    Text(
                        text = "Copied",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Code", code)))
                            copied = true
                        }
                    },
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                        contentDescription = if (copied) "Copied" else "Copy code",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
            ) {
                SelectionContainer {
                    Text(
                        text = code,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
        }
    }
}
