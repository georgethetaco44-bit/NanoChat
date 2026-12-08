package dev.nanochat.data

import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.nanochat.ai.PromptFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.Closeable
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val MIN_OCR_PDF_TEXT = 40
internal const val MAX_OCR_PDF_PAGES = 12
internal const val OCR_RENDER_MAX_SIDE = 1600

/** Recognizes printed/scanned text inside a rendered bitmap. */
fun interface BitmapTextRecognizer {
    suspend fun recognize(bitmap: Bitmap): String?
}

/** ML Kit Latin on-device text recognizer for scanned PDF page bitmaps. */
class MlKitBitmapTextRecognizer : BitmapTextRecognizer, Closeable {
    private val recognizerLazy = lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val recognizer: TextRecognizer by recognizerLazy

    override suspend fun recognize(bitmap: Bitmap): String? {
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image).awaitOcr().text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "ML Kit OCR failed", e)
            null
        }
    }

    override fun close() {
        if (recognizerLazy.isInitialized()) {
            runCatching { recognizer.close() }
        }
    }

    private companion object {
        const val TAG = "MlKitBitmapTextRecognizer"
    }
}

private suspend fun <T> Task<T>.awaitOcr(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { e ->
        if (cont.isActive) cont.resumeWithException(e)
    }
    addOnCanceledListener {
        cont.cancel()
    }
}

/**
 * Formats per-page OCR output into clean document text, skipping blank pages, prefixing
 * `[Page N]` headers when multiple non-blank pages exist, and clamping to [maxBudget].
 */
fun assembleOcrPdfText(pageTexts: List<String>, maxBudget: Int): Pair<String, Boolean> {
    val nonBlankPages = pageTexts.mapIndexedNotNull { index, raw ->
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) null else (index + 1) to trimmed
    }
    if (nonBlankPages.isEmpty()) return "" to false

    val combined = if (nonBlankPages.size == 1) {
        nonBlankPages[0].second
    } else {
        nonBlankPages.joinToString("\n\n") { (pageNumber, text) ->
            "[Page $pageNumber]\n$text"
        }
    }
    if (maxBudget <= 0) return "" to combined.isNotEmpty()
    return PromptFormat.clamp(combined, maxBudget)
}

internal fun meetsOcrTextThreshold(text: String, minChars: Int = MIN_OCR_PDF_TEXT): Boolean =
    text.trim().length >= minChars
