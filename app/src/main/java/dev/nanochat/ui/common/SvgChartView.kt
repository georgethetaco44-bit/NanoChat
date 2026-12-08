package dev.nanochat.ui.common

import android.content.ClipData
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.miniapp.SvgSanitizer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Renders sanitized SVG markup inside a locked-down offline [WebView] with JavaScript disabled.
 */
@Composable
fun SvgSandboxWebView(
    svg: String,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val themeColors = remember(colorScheme) { colorScheme.toMiniAppThemeColors() }
    val surfaceBgArgb = colorScheme.background.toArgb()
    val wrappedDoc = remember(svg, themeColors) { SvgSanitizer.wrapSvgDocument(svg, themeColors) }
    val lifecycleHolder = remember { WebViewLifecycleHolder() }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            lifecycleHolder.destroyed = false
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                configureMiniAppWebView(
                    webView = this,
                    surfaceBgArgb = surfaceBgArgb,
                    onJsError = {},
                    onPageLoaded = null,
                    enableJavaScript = false,
                )
            }
        },
        update = { webView ->
            if (!lifecycleHolder.destroyed) {
                webView.setBackgroundColor(surfaceBgArgb)
                if (webView.tag != wrappedDoc) {
                    webView.tag = wrappedDoc
                    webView.loadDataWithBaseURL(null, wrappedDoc, "text/html", "UTF-8", null)
                }
            }
        },
        onRelease = { webView ->
            lifecycleHolder.destroyed = true
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.clearHistory()
            webView.removeAllViews()
            webView.destroy()
        },
    )
}

/**
 * Inline action card rendering an offline SVG chart with optional source toggle and expand action.
 */
@Composable
fun SvgChartCard(
    card: ActionCard,
    streaming: Boolean,
    onOpenExpanded: ((ActionCard) -> Unit)? = null,
) {
    val svg = card.params["svg"].orEmpty()
    val chartTitle = card.params["title"]?.takeIf { it.isNotBlank() } ?: card.title.ifBlank { "Chart" }
    val chartSubtitle = card.subtitle.ifBlank { "Vector chart · offline" }

    var showSource by rememberSaveable(chartTitle, svg.hashCode()) { mutableStateOf(false) }

    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.BarChart,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = chartTitle,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (streaming) "Preparing chart…" else chartSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { showSource = !showSource },
                        enabled = !streaming && svg.isNotBlank(),
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Code,
                            contentDescription = if (showSource) "Hide SVG source" else "Show SVG source",
                            modifier = Modifier.size(18.dp),
                            tint = if (showSource) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (onOpenExpanded != null) {
                        IconButton(
                            onClick = { onOpenExpanded(card) },
                            enabled = !streaming && svg.isNotBlank(),
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.OpenInFull,
                                contentDescription = "Expand chart",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            if (!streaming && svg.isNotBlank()) {
                HorizontalDivider()
                SvgSandboxWebView(
                    svg = svg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp),
                )
            }

            if (showSource && svg.isNotBlank()) {
                HorizontalDivider()
                Box(modifier = Modifier.padding(12.dp)) {
                    CodeBlockCard(language = "xml", code = svg)
                }
            }
        }
    }
}

/**
 * Full-height Material 3 dialog for viewing, inspecting, copying, saving, and sharing an SVG chart.
 */
@Composable
fun SvgChartDialog(
    card: ActionCard,
    onDismiss: () -> Unit,
) {
    val svg = card.params["svg"].orEmpty()
    val chartTitle = card.params["title"]?.takeIf { it.isNotBlank() } ?: card.title.ifBlank { "Chart" }
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentSvg by rememberUpdatedState(svg)

    var showSource by remember(card) { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var statusMessage by remember(card) { mutableStateOf<String?>(null) }

    val saveSvgLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("image/svg+xml"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = writeUtf8ToUri(context, uri, currentSvg)
            statusMessage = if (saved) "Saved" else "Couldn't save"
        }
    }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    LaunchedEffect(statusMessage) {
        if (statusMessage != null) {
            delay(1800)
            statusMessage = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .padding(horizontal = 12.dp, vertical = 16.dp)
                .widthIn(max = 680.dp),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.BarChart,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = chartTitle,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = statusMessage ?: "Vector chart · offline",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (statusMessage != null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Outlined.Close, "Close")
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DialogActionButton(
                        icon = if (showSource) Icons.Outlined.BarChart else Icons.Outlined.Code,
                        label = if (showSource) "Chart" else "Source",
                        onClick = { showSource = !showSource },
                    )
                    DialogActionButton(
                        icon = if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                        label = if (copied) "Copied" else "Copy",
                        enabled = svg.isNotBlank(),
                        onClick = {
                            scope.launch {
                                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(chartTitle, svg)))
                                copied = true
                            }
                        },
                    )
                    DialogActionButton(
                        icon = Icons.Outlined.Download,
                        label = "Save .svg",
                        enabled = svg.isNotBlank(),
                        onClick = {
                            saveSvgLauncher.launch(buildExportFileName(chartTitle, extension = "svg", fallbackSlug = "chart"))
                        },
                    )
                    DialogActionButton(
                        icon = Icons.Outlined.Share,
                        label = "Share",
                        enabled = svg.isNotBlank(),
                        onClick = {
                            scope.launch {
                                val shared = shareUtf8AsFile(
                                    context = context,
                                    fileName = buildExportFileName(chartTitle, extension = "svg", fallbackSlug = "chart"),
                                    mimeType = "image/svg+xml",
                                    content = svg,
                                    chooserTitle = chartTitle,
                                )
                                if (!shared) {
                                    statusMessage = "Couldn't share"
                                }
                            }
                        },
                    )
                }
                HorizontalDivider()

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    if (showSource) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp),
                        ) {
                            CodeBlockCard(language = "xml", code = svg)
                        }
                    } else {
                        SvgSandboxWebView(
                            svg = svg,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}
