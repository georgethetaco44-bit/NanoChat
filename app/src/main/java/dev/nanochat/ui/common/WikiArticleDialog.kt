package dev.nanochat.ui.common

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.nanochat.ai.wiki.WikiArticlePage
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val WIKI_URL_HOSTS = listOf(
    "en.wikipedia.org/wiki/",
    "en.m.wikipedia.org/wiki/",
)

/**
 * Extracts and decodes the article title from an English Wikipedia `/wiki/<slug>` URL,
 * returning `null` for non-Wikipedia URLs or blank slugs.
 */
fun extractWikipediaTitleFromUrl(url: String): String? {
    val trimmed = url.trim()
    val afterScheme = when {
        trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
        trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring(7)
        else -> return null
    }
    val matchedPrefix = WIKI_URL_HOSTS.firstOrNull { afterScheme.startsWith(it, ignoreCase = true) } ?: return null
    val rawSlug = afterScheme.substring(matchedPrefix.length)
        .substringBefore('#')
        .substringBefore('?')
    if (rawSlug.isBlank()) return null
    val decoded = runCatching {
        URLDecoder.decode(rawSlug.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    }.getOrNull() ?: return null
    return decoded.replace('_', ' ').trim().ifBlank { null }
}

/**
 * In-app Material 3 dialog for reading an offline Wikipedia article from the local database,
 * with section jump chips, incremental pagination, and a fallback link to open in the browser.
 */
@Composable
fun WikiArticleDialog(
    title: String,
    url: String,
    onLoadArticle: suspend (title: String, section: String?, offsetChars: Int) -> WikiArticlePage?,
    onDismiss: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val bodyScroll = rememberScrollState()

    var selectedSection by remember(title) { mutableStateOf<String?>(null) }
    var currentPage by remember(title) { mutableStateOf<WikiArticlePage?>(null) }
    var content by remember(title) { mutableStateOf("") }
    var sections by remember(title) { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember(title) { mutableStateOf(true) }
    var loadingMore by remember(title) { mutableStateOf(false) }
    var loadMoreJob by remember(title) { mutableStateOf<Job?>(null) }
    var notFound by remember(title) { mutableStateOf(false) }
    var error by remember(title) { mutableStateOf<String?>(null) }

    LaunchedEffect(title, selectedSection) {
        loadMoreJob?.cancel()
        loadMoreJob = null
        loading = true
        loadingMore = false
        notFound = false
        error = null
        try {
            val loaded = onLoadArticle(title, selectedSection, 0)
            if (loaded == null) {
                currentPage = null
                content = ""
                notFound = true
            } else {
                currentPage = loaded
                if (loaded.sections.isNotEmpty()) {
                    sections = loaded.sections
                }
                content = loaded.content
                bodyScroll.scrollTo(0)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Couldn't load offline Wikipedia article."
        } finally {
            loading = false
        }
    }

    val browserUrl = currentPage?.url?.takeIf { it.isNotBlank() } ?: url

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp)
                .widthIn(max = 600.dp)
                .heightIn(min = 240.dp, max = 680.dp),
        ) {
            Column(Modifier.padding(20.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = currentPage?.title ?: title,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }

                currentPage?.let { page ->
                    val subtitleParts = buildList {
                        page.resolvedFromRedirect?.takeIf { it.isNotBlank() }?.let {
                            add("Redirected from $it")
                        }
                        if (page.wordCount > 0) {
                            add("%,d words".format(Locale.US, page.wordCount))
                        }
                    }
                    if (subtitleParts.isNotEmpty()) {
                        Text(
                            text = subtitleParts.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                if (currentPage != null || sections.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = selectedSection == null,
                            onClick = { selectedSection = null },
                            label = { Text("Full article") },
                        )
                        FilterChip(
                            selected = selectedSection == "Lead",
                            onClick = { selectedSection = "Lead" },
                            label = { Text("Lead") },
                        )
                        sections.forEach { sectionName ->
                            FilterChip(
                                selected = selectedSection == sectionName,
                                onClick = { selectedSection = sectionName },
                                label = {
                                    Text(
                                        text = sectionName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 12.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                ) {
                    when {
                        loading -> {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = "Loading article…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        error != null -> {
                            Text(
                                text = error.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(vertical = 12.dp),
                            )
                        }

                        notFound -> {
                            Text(
                                text = "“$title” wasn't found in your offline Wikipedia database.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 12.dp),
                            )
                        }

                        currentPage?.sectionFound == false -> {
                            Text(
                                text = "Section “${currentPage?.section.orEmpty()}” wasn't found in this article.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 12.dp),
                            )
                        }

                        else -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(bodyScroll),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (content.isNotBlank()) {
                                    MarkdownBody(text = content)
                                }
                                val nextOffset = currentPage?.nextOffset
                                if (currentPage?.hasMore == true && nextOffset != null) {
                                    OutlinedButton(
                                        onClick = {
                                            if (loadingMore) return@OutlinedButton
                                            loadMoreJob = scope.launch {
                                                loadingMore = true
                                                error = null
                                                try {
                                                    val next = onLoadArticle(
                                                        currentPage?.title ?: title,
                                                        selectedSection,
                                                        nextOffset,
                                                    )
                                                    if (next != null) {
                                                        currentPage = next
                                                        content = if (content.isBlank()) {
                                                            next.content
                                                        } else {
                                                            content.trimEnd() + "\n\n" + next.content.trimStart()
                                                        }
                                                    }
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    error = e.message ?: "Couldn't load more of this article."
                                                } finally {
                                                    loadingMore = false
                                                }
                                            }
                                        },
                                        enabled = !loadingMore,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        if (loadingMore) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text("Loading…")
                                        } else {
                                            Text("Load more")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(Modifier.padding(top = 12.dp, bottom = 8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { runCatching { uriHandler.openUri(browserUrl) } },
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Open in browser")
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }
            }
        }
    }
}
