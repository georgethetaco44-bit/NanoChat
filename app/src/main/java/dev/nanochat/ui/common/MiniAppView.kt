package dev.nanochat.ui.common

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.ai.miniapp.MiniAppThemeColors
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class WebViewLifecycleHolder {
    @Volatile
    var destroyed: Boolean = false
}

/**
 * Configures an isolated offline [WebView] with no network loads, no file/content access,
 * no storage persistence, blocked navigations, and zero JavaScript bridges.
 */
@SuppressLint("SetJavaScriptEnabled")
internal fun configureMiniAppWebView(
    webView: WebView,
    surfaceBgArgb: Int,
    onJsError: (String) -> Unit,
    onPageLoaded: ((WebView) -> Unit)? = null,
    enableJavaScript: Boolean = true,
) {
    webView.settings.apply {
        javaScriptEnabled = enableJavaScript
        domStorageEnabled = false
        @Suppress("DEPRECATION")
        databaseEnabled = false
        allowFileAccess = false
        allowContentAccess = false
        @Suppress("DEPRECATION")
        allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        allowUniversalAccessFromFileURLs = false
        blockNetworkLoads = true
        blockNetworkImage = true
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        cacheMode = WebSettings.LOAD_NO_CACHE
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        @Suppress("DEPRECATION")
        setGeolocationEnabled(false)
        builtInZoomControls = false
        displayZoomControls = false
        safeBrowsingEnabled = true
    }
    webView.setBackgroundColor(surfaceBgArgb)
    webView.isVerticalScrollBarEnabled = true
    webView.isHorizontalScrollBarEnabled = false

    webView.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
        ): WebResourceResponse? {
            val scheme = request?.url?.scheme?.lowercase(Locale.ROOT)
            if (scheme == "data") return null
            return WebResourceResponse(
                "text/plain",
                "utf-8",
                403,
                "Blocked",
                emptyMap(),
                ByteArrayInputStream(ByteArray(0)),
            )
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (view != null) {
                onPageLoaded?.invoke(view)
            }
        }
    }

    webView.webChromeClient = object : WebChromeClient() {
        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            result?.cancel()
            return true
        }

        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            result?.cancel()
            return true
        }

        override fun onJsPrompt(
            view: WebView?,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult?,
        ): Boolean {
            result?.cancel()
            return true
        }

        override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            result?.cancel()
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            request?.deny()
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?,
        ) {
            callback?.invoke(origin, false, false)
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: android.os.Message?,
        ): Boolean = false

        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                val msg = consoleMessage.message().orEmpty().trim()
                if (msg.isNotEmpty()) {
                    onJsError(msg.take(220))
                }
            }
            return true
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun MiniAppSandboxWebView(
    html: String,
    modifier: Modifier = Modifier,
    reloadKey: Int = 0,
    inlineMode: Boolean = true,
    onContentHeightDp: ((Int) -> Unit)? = null,
    onJsError: (String) -> Unit = {},
) {
    val colorScheme = MaterialTheme.colorScheme
    val themeColors = remember(colorScheme) { colorScheme.toMiniAppThemeColors() }
    val surfaceBgArgb = colorScheme.background.toArgb()
    val wrappedHtml = remember(html, themeColors) { MiniAppHtml.wrapForSandbox(html, themeColors) }

    val hasGameTouchSurface = remember(html) {
        html.contains("<canvas", ignoreCase = true) ||
            html.contains("pointerdown", ignoreCase = true) ||
            html.contains("touchstart", ignoreCase = true)
    }
    val currentHasGameTouchSurface by rememberUpdatedState(hasGameTouchSurface)
    val currentOnJsError by rememberUpdatedState(onJsError)
    val currentOnContentHeightDp by rememberUpdatedState(onContentHeightDp)
    val lifecycleHolder = remember { WebViewLifecycleHolder() }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            lifecycleHolder.destroyed = false
            val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
            val measureHeight: (WebView) -> Unit = { view ->
                if (!lifecycleHolder.destroyed && view.isAttachedToWindow) {
                    view.evaluateJavascript(
                        "(function(){var b=document.body?document.body.scrollHeight:0;return Math.ceil(b>0?b:(document.documentElement?document.documentElement.scrollHeight:0));})();",
                    ) { raw ->
                        if (lifecycleHolder.destroyed || !view.isAttachedToWindow) return@evaluateJavascript
                        val measuredDp = raw?.trim()?.toFloatOrNull()?.toInt() ?: return@evaluateJavascript
                        currentOnContentHeightDp?.invoke((measuredDp + 8).coerceIn(220, 460))
                    }
                }
            }

            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                configureMiniAppWebView(
                    webView = this,
                    surfaceBgArgb = surfaceBgArgb,
                    onJsError = { msg -> currentOnJsError(msg) },
                    onPageLoaded = { view ->
                        if (inlineMode && currentOnContentHeightDp != null) {
                            measureHeight(view)
                            view.postDelayed({ measureHeight(view) }, 180L)
                        }
                    },
                )

                var downX = 0f
                var downY = 0f
                var decided = false
                setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.x
                            downY = event.y
                            decided = false
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (inlineMode) {
                                if (!decided) {
                                    val dx = abs(event.x - downX)
                                    val dy = abs(event.y - downY)
                                    if (currentHasGameTouchSurface) {
                                        if (dy > touchSlop * 3.5f && dy > dx * 2.2f) {
                                            decided = true
                                            v.parent?.requestDisallowInterceptTouchEvent(false)
                                        } else if (dx > touchSlop) {
                                            decided = true
                                        }
                                    } else if (dx > touchSlop || dy > touchSlop) {
                                        decided = true
                                        if (dy > dx * 1.3f) {
                                            v.parent?.requestDisallowInterceptTouchEvent(false)
                                        }
                                    }
                                }
                            } else {
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            decided = false
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                        }
                    }
                    false
                }
            }
        },
        update = { webView ->
            webView.setBackgroundColor(surfaceBgArgb)
            val loadSig = reloadKey to wrappedHtml
            if (webView.tag != loadSig) {
                webView.tag = loadSig
                webView.loadDataWithBaseURL(null, wrappedHtml, "text/html", "UTF-8", null)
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

@Composable
fun MiniAppCard(
    card: ActionCard,
    streaming: Boolean,
    autoRunInline: Boolean = true,
    onOpenExpanded: ((ActionCard) -> Unit)? = null,
    isSaved: Boolean = false,
    onToggleSave: ((ActionCard) -> Unit)? = null,
    onFixRuntimeError: ((ActionCard, String) -> Unit)? = null,
) {
    val html = card.params["html"].orEmpty()
    val appTitle = card.params["title"]?.takeIf { it.isNotBlank() } ?: card.title.ifBlank { "Mini App" }
    val appSubtitle = card.subtitle.ifBlank { "Interactive mini-app · offline" }

    var runningInline by rememberSaveable(appTitle, html.hashCode()) {
        mutableStateOf(!streaming && autoRunInline)
    }
    var showSource by rememberSaveable(appTitle, html.hashCode()) { mutableStateOf(false) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var contentHeightDp by remember(html.hashCode()) { mutableIntStateOf(320) }
    var jsError by remember(html.hashCode(), reloadKey) { mutableStateOf<String?>(null) }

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
                    imageVector = Icons.Outlined.Widgets,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = appTitle,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (streaming) "Preparing interactive app…" else appSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (runningInline && !streaming) {
                        IconButton(
                            onClick = {
                                jsError = null
                                reloadKey++
                            },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(Icons.Outlined.Refresh, "Reset app", Modifier.size(18.dp))
                        }
                    }
                    if (onToggleSave != null) {
                        IconButton(
                            onClick = { onToggleSave(card) },
                            enabled = !streaming && html.isNotBlank(),
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(
                                imageVector = if (isSaved) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                                contentDescription = if (isSaved) "Remove bookmark" else "Save mini-app",
                                modifier = Modifier.size(18.dp),
                                tint = if (isSaved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconButton(
                        onClick = { showSource = !showSource },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Code,
                            if (showSource) "Hide HTML source" else "Show HTML source",
                            Modifier.size(18.dp),
                            tint = if (showSource) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (onOpenExpanded != null) {
                        IconButton(
                            onClick = { onOpenExpanded(card) },
                            enabled = !streaming && html.isNotBlank(),
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(Icons.Outlined.OpenInFull, "Expand app", Modifier.size(18.dp))
                        }
                    }
                    if (runningInline && !streaming) {
                        IconButton(
                            onClick = { runningInline = false },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(Icons.Outlined.ExpandLess, "Collapse app", Modifier.size(18.dp))
                        }
                    } else {
                        Spacer(Modifier.width(4.dp))
                        FilledTonalButton(
                            onClick = {
                                jsError = null
                                runningInline = true
                            },
                            enabled = !streaming && html.isNotBlank(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("Run")
                        }
                    }
                }
            }

            if (runningInline && !streaming && html.isNotBlank()) {
                HorizontalDivider()
                MiniAppSandboxWebView(
                    html = html,
                    reloadKey = reloadKey,
                    inlineMode = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(contentHeightDp.dp),
                    onContentHeightDp = { h -> contentHeightDp = h },
                    onJsError = { msg -> jsError = msg },
                )
            }

            jsError?.let { err ->
                MiniAppErrorBanner(
                    error = err,
                    onDismiss = { jsError = null },
                    onFix = onFixRuntimeError?.let { fix -> { fix(card, err) } },
                )
            }

            if (showSource && html.isNotBlank()) {
                HorizontalDivider()
                Box(modifier = Modifier.padding(12.dp)) {
                    CodeBlockCard(language = "html", code = html)
                }
            }
        }
    }
}

@Composable
fun MiniAppDialog(
    card: ActionCard,
    onDismiss: () -> Unit,
    isSaved: Boolean = false,
    onToggleSave: ((ActionCard) -> Unit)? = null,
    onFixRuntimeError: ((ActionCard, String) -> Unit)? = null,
) {
    val html = card.params["html"].orEmpty()
    val appTitle = card.params["title"]?.takeIf { it.isNotBlank() } ?: card.title.ifBlank { "Mini App" }
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentHtml by rememberUpdatedState(html)

    var reloadKey by remember(card) { mutableIntStateOf(0) }
    var showSource by remember(card) { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var statusMessage by remember(card) { mutableStateOf<String?>(null) }
    var jsError by remember(card, reloadKey) { mutableStateOf<String?>(null) }

    val saveHtmlLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/html"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = writeUtf8ToUri(context, uri, MiniAppHtml.makeStandaloneExport(currentHtml))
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
                        imageVector = Icons.Outlined.Widgets,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = appTitle,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = statusMessage ?: "Offline sandbox",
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
                    if (onToggleSave != null) {
                        IconButton(
                            onClick = { onToggleSave(card) },
                            enabled = html.isNotBlank(),
                        ) {
                            Icon(
                                imageVector = if (isSaved) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                                contentDescription = if (isSaved) "Remove bookmark" else "Save mini-app",
                                tint = if (isSaved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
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
                        icon = Icons.Outlined.Refresh,
                        label = "Reset",
                        onClick = {
                            jsError = null
                            reloadKey++
                        },
                    )
                    DialogActionButton(
                        icon = if (showSource) Icons.Outlined.Widgets else Icons.Outlined.Code,
                        label = if (showSource) "App" else "Source",
                        onClick = { showSource = !showSource },
                    )
                    DialogActionButton(
                        icon = if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                        label = if (copied) "Copied" else "Copy",
                        enabled = html.isNotBlank(),
                        onClick = {
                            scope.launch {
                                clipboard.setClipEntry(
                                    ClipEntry(ClipData.newPlainText(appTitle, MiniAppHtml.makeStandaloneExport(currentHtml))),
                                )
                                copied = true
                            }
                        },
                    )
                    DialogActionButton(
                        icon = Icons.Outlined.Download,
                        label = "Save .html",
                        enabled = html.isNotBlank(),
                        onClick = {
                            saveHtmlLauncher.launch(buildExportFileName(appTitle, extension = "html", fallbackSlug = "mini-app"))
                        },
                    )
                    DialogActionButton(
                        icon = Icons.Outlined.Share,
                        label = "Share",
                        enabled = html.isNotBlank(),
                        onClick = {
                            scope.launch {
                                val shared = shareUtf8AsFile(
                                    context = context,
                                    fileName = buildExportFileName(appTitle, extension = "html", fallbackSlug = "mini-app"),
                                    mimeType = "text/html",
                                    content = MiniAppHtml.makeStandaloneExport(currentHtml),
                                    chooserTitle = appTitle,
                                )
                                if (!shared) {
                                    statusMessage = "Couldn't share"
                                }
                            }
                        },
                    )
                }
                HorizontalDivider()

                jsError?.let { err ->
                    MiniAppErrorBanner(
                        error = err,
                        onDismiss = { jsError = null },
                        onFix = onFixRuntimeError?.let { fix -> { fix(card, err) } },
                    )
                }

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
                            CodeBlockCard(language = "html", code = html)
                        }
                    } else {
                        MiniAppSandboxWebView(
                            html = html,
                            reloadKey = reloadKey,
                            inlineMode = false,
                            modifier = Modifier.fillMaxSize(),
                            onJsError = { msg -> jsError = msg },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DialogActionButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
}

@Composable
private fun MiniAppErrorBanner(
    error: String,
    onDismiss: () -> Unit,
    onFix: (() -> Unit)? = null,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onFix != null) {
                TextButton(
                    onClick = onFix,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 28.dp),
                ) {
                    Text(
                        text = "Fix",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            } else {
                Spacer(Modifier.width(4.dp))
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Dismiss error",
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

private val UNSAFE_SLUG_CHARS = Regex("[^a-z0-9_-]+")
private val SLUG_TRIM_CHARS = charArrayOf('-', '_')

internal fun buildExportFileName(title: String, extension: String, fallbackSlug: String): String {
    val ext = extension.trimStart('.').lowercase(Locale.ROOT)
    val stripped = title.trim().let { raw ->
        val suffix = ".$ext"
        if (raw.endsWith(suffix, ignoreCase = true)) raw.dropLast(suffix.length) else raw
    }
    val slug = UNSAFE_SLUG_CHARS
        .replace(stripped.lowercase(Locale.ROOT), "-")
        .trim(*SLUG_TRIM_CHARS)
        .take(48)
        .trim(*SLUG_TRIM_CHARS)
        .ifEmpty { fallbackSlug }
    return "$slug.$ext"
}

internal suspend fun writeUtf8ToUri(
    context: Context,
    uri: Uri,
    content: String,
): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        context.contentResolver.openOutputStream(uri)?.use { stream ->
            stream.write(content.toByteArray(Charsets.UTF_8))
            stream.flush()
        } != null
    }.getOrDefault(false)
}

internal suspend fun shareUtf8AsFile(
    context: Context,
    fileName: String,
    mimeType: String,
    content: String,
    chooserTitle: String? = null,
): Boolean {
    val shareUri = withContext(Dispatchers.IO) {
        runCatching {
            val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val exportFile = File(exportsDir, fileName)
            exportFile.writeText(content, Charsets.UTF_8)
            FileProvider.getUriForFile(context, "${context.packageName}.files", exportFile)
        }.getOrNull()
    } ?: return false

    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, shareUri)
        clipData = ClipData.newRawUri(fileName, shareUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return runCatching {
        val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context.findActivity() == null) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(chooser)
        true
    }.getOrDefault(false)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal fun ColorScheme.toMiniAppThemeColors(): MiniAppThemeColors = MiniAppThemeColors(
    isDark = surface.luminance() < 0.5f,
    backgroundHex = background.toHexRgb(),
    surfaceHex = surface.toHexRgb(),
    surfaceHighHex = surfaceContainerHigh.toHexRgb(),
    onSurfaceHex = onSurface.toHexRgb(),
    onSurfaceVariantHex = onSurfaceVariant.toHexRgb(),
    primaryHex = primary.toHexRgb(),
    onPrimaryHex = onPrimary.toHexRgb(),
    outlineHex = outlineVariant.toHexRgb(),
    errorHex = error.toHexRgb(),
)

private fun Color.toHexRgb(): String {
    val rgb = toArgb() and 0x00FFFFFF
    return String.format(Locale.US, "#%06X", rgb)
}
