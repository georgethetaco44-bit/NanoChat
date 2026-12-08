package dev.nanochat.ui.common

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.AttachmentStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object BitmapCache {
    private const val MAX_CACHE_SIDE = 512
    private val maxKb = minOf(16 * 1024, (Runtime.getRuntime().maxMemory() / 1024 / 16).toInt().coerceAtLeast(1024))
    private val lru = object : LruCache<String, Bitmap>(maxKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = synchronized(lru) { lru.get(key) }

    fun putIfThumbnail(key: String, maxSide: Int, bitmap: Bitmap?) {
        if (bitmap != null && maxSide <= MAX_CACHE_SIDE) {
            synchronized(lru) { lru.put(key, bitmap) }
        }
    }
}

/** Decodes [path] at about [maxSide] px on a background thread. */
@Composable
private fun rememberBitmap(path: String?, maxSide: Int): Bitmap? {
    val context = LocalContext.current
    val resolved = remember(context, path) { path?.let { AttachmentStore.resolvePath(context, it) } }
    val cacheKey = resolved?.let { "$it:$maxSide" }
    val cached = remember(cacheKey) { cacheKey?.let(BitmapCache::get) }
    return produceState(initialValue = cached, resolved, maxSide) {
        if (resolved == null) {
            value = null
            return@produceState
        }
        val key = "$resolved:$maxSide"
        val hit = BitmapCache.get(key)
        if (hit != null) {
            value = hit
            return@produceState
        }
        val decoded = withContext(Dispatchers.IO) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(resolved, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            BitmapFactory.decodeFile(resolved, BitmapFactory.Options().apply { inSampleSize = sample })
        }
        BitmapCache.putIfThumbnail(key, maxSide, decoded)
        value = decoded
    }.value
}

@Composable
fun ImageThumb(path: String?, size: Dp, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val bmp = rememberBitmap(path, with(LocalDensity.current) { size.roundToPx() })
    Box(
        modifier.size(size).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .let { if (onClick != null) it.clickable(onClick = onClick) else it },
    ) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
fun FullImageDialog(path: String, onDismiss: () -> Unit) {
    val bmp = rememberBitmap(path, 2048)
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(20.dp), modifier = Modifier.clickable(onClick = onDismiss)) {
            bmp?.let { Image(it.asImageBitmap(), null, Modifier.padding(4.dp), contentScale = ContentScale.Fit) }
        }
    }
}

/** Images (tap to enlarge) and document chips for a sent message. */
@Composable
fun AttachmentsView(attachments: List<AttachmentEntity>, modifier: Modifier = Modifier) {
    if (attachments.isEmpty()) return
    var open by remember { mutableStateOf<String?>(null) }
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        attachments.forEach { a ->
            key(a.path ?: "${a.kind}:${a.name}:${a.createdAt}") {
                if (a.isImage) ImageThumb(a.path, 96.dp, onClick = { open = a.path })
                else DocChip(a, onRemove = null)
            }
        }
    }
    open?.let { FullImageDialog(it) { open = null } }
}

@Composable
fun DocChip(a: AttachmentEntity, onRemove: (() -> Unit)?) {
    val labelText = a.name + if (a.truncated) " (truncated)" else ""
    if (onRemove != null) {
        AssistChip(
            onClick = onRemove,
            label = { Text(labelText, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Outlined.Description, null, Modifier.size(18.dp)) },
            trailingIcon = { Icon(Icons.Outlined.Close, "Remove", Modifier.size(16.dp)) },
        )
    } else {
        Surface(
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            color = Color.Transparent,
        ) {
            Row(
                modifier = Modifier.heightIn(min = 32.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Outlined.Description,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    labelText,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** The not-yet-sent attachments above the input field, each removable. */
@Composable
fun PendingAttachments(items: List<AttachmentEntity>, onRemove: (AttachmentEntity) -> Unit, modifier: Modifier = Modifier) {
    if (items.isEmpty()) return
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        items.forEach { a ->
            key(a.path ?: "${a.kind}:${a.name}:${a.createdAt}") {
                if (a.isImage) {
                    Box {
                        ImageThumb(a.path, 64.dp)
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(48.dp)
                                .clickable(onClickLabel = "Remove") { onRemove(a) }
                                .padding(2.dp),
                            contentAlignment = Alignment.TopEnd,
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f),
                                modifier = Modifier.size(20.dp),
                            ) {
                                Icon(Icons.Outlined.Close, "Remove", Modifier.padding(3.dp), tint = Color.White)
                            }
                        }
                    }
                } else DocChip(a, onRemove = { onRemove(a) })
            }
        }
        Spacer(Modifier.width(4.dp))
    }
}
