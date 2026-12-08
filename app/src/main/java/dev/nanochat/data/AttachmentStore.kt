package dev.nanochat.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ext.SdkExtensions
import android.provider.OpenableColumns
import dev.nanochat.ai.PromptFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID

class UnsupportedAttachment(message: String) : Exception(message)

/**
 * Copies picked files into app-private storage and turns them into [AttachmentEntity]s:
 * images are downscaled JPEGs, text files and PDFs (including scanned PDFs via on-device OCR)
 * are reduced to text, falling back to page images when OCR finds insufficient text.
 */
class AttachmentStore(
    private val context: Context,
    private val ocrRecognizer: BitmapTextRecognizer? = MlKitBitmapTextRecognizer(),
) {
    private val dir: File get() = attachmentsDir(context)

    /** Imports [uri]. Document text is cut to [docCharBudget] characters. */
    suspend fun import(uri: Uri, docCharBudget: Int): List<AttachmentEntity> = withContext(Dispatchers.IO) {
        val name = displayName(uri)
        val mime = context.contentResolver.getType(uri)?.takeIf { it.isNotBlank() }
            ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            .orEmpty()
        when {
            mime.startsWith("image/") -> listOf(importImage(uri, name))
            mime == "application/pdf" || name.endsWith(".pdf", ignoreCase = true) -> importPdf(uri, name, docCharBudget)
            else -> listOf(importText(uri, name, docCharBudget))
        }
    }

    suspend fun delete(entities: List<AttachmentEntity>) = withContext(Dispatchers.IO) {
        entities.mapNotNull { it.path }.forEach { runCatching { File(resolvePath(context, it)).delete() } }
    }

    suspend fun pruneOrphans(
        referencedPaths: Set<String>,
        minAgeMs: Long = 60_000L,
        cameraMaxAgeMs: Long = 3_600_000L,
    ) = withContext(Dispatchers.IO) {
        pruneOrphanFiles(
            attachmentsDir = dir,
            cameraDir = File(context.cacheDir, "camera"),
            referencedPaths = referencedPaths,
            minAgeMs = minAgeMs,
            cameraMaxAgeMs = cameraMaxAgeMs,
        )
    }

    private fun importImage(uri: Uri, name: String): AttachmentEntity {
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longSide = maxOf(info.size.width, info.size.height)
                if (longSide > MAX_IMAGE_SIDE) {
                    val scale = MAX_IMAGE_SIDE.toFloat() / longSide
                    decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
                }
            }
        } catch (e: Exception) {
            throw UnsupportedAttachment("Couldn't read that image.")
        }
        var white: Bitmap? = null
        val savedName = try {
            val target = if (bitmap.hasAlpha()) {
                Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also {
                    white = it
                    Canvas(it).apply {
                        drawColor(android.graphics.Color.WHITE)
                        drawBitmap(bitmap, 0f, 0f, null)
                    }
                }
            } else {
                bitmap
            }
            saveJpeg(target)
        } catch (e: Exception) {
            throw UnsupportedAttachment("Couldn't save that image.")
        } finally {
            white?.recycle()
        }
        return AttachmentEntity(kind = AttachmentEntity.KIND_IMAGE, name = name, path = savedName)
    }

    private fun saveJpeg(bitmap: Bitmap): String {
        dir.mkdirs()
        val file = File(dir, UUID.randomUUID().toString() + ".jpg")
        try {
            FileOutputStream(file).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)) {
                    throw IOException("Failed to compress JPEG")
                }
            }
            return file.name
        } catch (t: Throwable) {
            runCatching { file.delete() }
            throw t
        }
    }

    private fun importText(uri: Uri, name: String, budget: Int): AttachmentEntity {
        val input = context.contentResolver.openInputStream(uri) ?: throw UnsupportedAttachment("Couldn't open $name.")
        val maxBytes = budget * 4 + 4096
        val (bytes, moreBytes) = input.use { readBoundedBytes(it, maxBytes) }
        val head = bytes.copyOf(minOf(bytes.size, 4096))
        if (head.any { it == 0.toByte() }) throw UnsupportedAttachment("$name isn't a text or PDF file, so Nano can't read it.")
        val (text, cut) = PromptFormat.clamp(String(bytes, Charsets.UTF_8), budget)
        return AttachmentEntity(kind = AttachmentEntity.KIND_DOCUMENT, name = name, text = text, truncated = cut || moreBytes)
    }

    private suspend fun importPdf(uri: Uri, name: String, budget: Int): List<AttachmentEntity> {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw UnsupportedAttachment("Couldn't open $name.")
        try {
            PdfRenderer(pfd).use { renderer ->
                val canExtract = Build.VERSION.SDK_INT >= 35 && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13
                if (canExtract) {
                    val sb = StringBuilder()
                    for (i in 0 until renderer.pageCount) {
                        renderer.openPage(i).use { page ->
                            page.textContents.joinTo(sb, "\n") { it.text }
                        }
                        sb.append("\n\n")
                        if (sb.length > budget * 2) break
                    }
                    val all = sb.toString().trim()
                    if (all.length >= MIN_PDF_TEXT) {
                        val (text, cut) = PromptFormat.clamp(all, budget)
                        return listOf(AttachmentEntity(kind = AttachmentEntity.KIND_DOCUMENT, name = name, text = text, truncated = cut || sb.length > budget * 2))
                    }
                }
                if (ocrRecognizer != null && renderer.pageCount > 0) {
                    val ocrLimit = minOf(renderer.pageCount, MAX_OCR_PDF_PAGES)
                    val ocrPages = ArrayList<String>(ocrLimit)
                    var totalChars = 0
                    var processedPages = 0
                    for (i in 0 until ocrLimit) {
                        currentCoroutineContext().ensureActive()
                        val pageText = renderer.openPage(i).use { page ->
                            val longSide = maxOf(page.width, page.height, 1)
                            val scale = OCR_RENDER_MAX_SIDE.toFloat() / longSide
                            val w = (page.width * scale).toInt().coerceAtLeast(1)
                            val h = (page.height * scale).toInt().coerceAtLeast(1)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            try {
                                bmp.eraseColor(android.graphics.Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                ocrRecognizer.recognize(bmp).orEmpty()
                            } finally {
                                bmp.recycle()
                            }
                        }
                        processedPages++
                        val trimmed = pageText.trim()
                        ocrPages.add(trimmed)
                        if (trimmed.isNotEmpty()) {
                            totalChars += trimmed.length + 16
                            if (totalChars > budget * 2) break
                        }
                    }
                    val rawCharCount = ocrPages.sumOf { it.length }
                    val hasMorePages = processedPages < renderer.pageCount
                    if (rawCharCount >= MIN_PDF_TEXT) {
                        val (ocrText, cut) = assembleOcrPdfText(ocrPages, budget)
                        if (ocrText.isNotEmpty()) {
                            return listOf(
                                AttachmentEntity(
                                    kind = AttachmentEntity.KIND_DOCUMENT,
                                    name = name,
                                    text = ocrText,
                                    truncated = cut || hasMorePages,
                                ),
                            )
                        }
                    }
                }
                // Diagram/photo PDF or OCR unavailable: let Nano read the first pages as images.
                val pages = minOf(renderer.pageCount, PDF_IMAGE_PAGES)
                val created = mutableListOf<AttachmentEntity>()
                try {
                    for (i in 0 until pages) {
                        currentCoroutineContext().ensureActive()
                        val entity = renderer.openPage(i).use { page ->
                            val longSide = maxOf(page.width, page.height, 1)
                            val scale = minOf(2f, MAX_IMAGE_SIDE.toFloat() / longSide)
                            val w = (page.width * scale).toInt().coerceAtLeast(1)
                            val h = (page.height * scale).toInt().coerceAtLeast(1)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            try {
                                bmp.eraseColor(android.graphics.Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                AttachmentEntity(
                                    kind = AttachmentEntity.KIND_IMAGE,
                                    name = "$name p${i + 1}",
                                    path = saveJpeg(bmp),
                                    truncated = renderer.pageCount > pages && i == pages - 1,
                                )
                            } finally {
                                bmp.recycle()
                            }
                        }
                        created += entity
                    }
                    return created
                } catch (t: Throwable) {
                    created.mapNotNull { it.path }.forEach { runCatching { File(resolvePath(context, it)).delete() } }
                    throw t
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsupportedAttachment) {
            throw e
        } catch (e: Exception) {
            throw UnsupportedAttachment("Couldn't read $name.")
        } finally {
            runCatching { pfd.close() }
        }
    }

    private fun displayName(uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: "attachment"

    companion object {
        const val MAX_IMAGE_SIDE = 1024
        private const val MIN_PDF_TEXT = MIN_OCR_PDF_TEXT
        private const val PDF_IMAGE_PAGES = 2

        fun attachmentsDir(context: Context): File = File(context.filesDir, "attachments")

        fun resolvePath(context: Context, storedPath: String): String =
            if (File(storedPath).isAbsolute) storedPath else File(attachmentsDir(context), storedPath).absolutePath

        internal fun pruneOrphanFiles(
            attachmentsDir: File,
            cameraDir: File?,
            referencedPaths: Set<String>,
            nowMs: Long = System.currentTimeMillis(),
            minAgeMs: Long = 60_000L,
            cameraMaxAgeMs: Long = 3_600_000L,
        ) {
            val referencedNames = referencedPaths.map { File(it).name }.toSet()
            if (attachmentsDir.exists()) {
                attachmentsDir.listFiles()?.forEach { file ->
                    if (file.isFile && file.name !in referencedNames && nowMs - file.lastModified() >= minAgeMs) {
                        runCatching { file.delete() }
                    }
                }
            }
            if (cameraDir != null && cameraDir.exists()) {
                cameraDir.listFiles()?.forEach { file ->
                    if (file.isFile && nowMs - file.lastModified() >= cameraMaxAgeMs) {
                        runCatching { file.delete() }
                    }
                }
            }
        }

        internal fun readBoundedBytes(input: InputStream, maxBytes: Int): Pair<ByteArray, Boolean> {
            if (maxBytes <= 0) {
                return ByteArray(0) to (input.read() != -1)
            }
            val out = ByteArrayOutputStream(minOf(8192, maxBytes))
            val buf = ByteArray(minOf(8192, maxBytes.coerceAtLeast(1)))
            var remaining = maxBytes
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) return out.toByteArray() to false
                if (n > 0) {
                    out.write(buf, 0, n)
                    remaining -= n
                }
            }
            val hasMore = input.read() != -1
            return out.toByteArray() to hasMore
        }
    }
}
