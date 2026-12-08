package dev.nanochat.ui.common

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult

private const val DOCUMENT_SCAN_PAGE_LIMIT = 12

internal fun defaultDocumentScannerOptions(): GmsDocumentScannerOptions =
    GmsDocumentScannerOptions.Builder()
        .setGalleryImportAllowed(true)
        .setPageLimit(DOCUMENT_SCAN_PAGE_LIMIT)
        .setResultFormats(
            GmsDocumentScannerOptions.RESULT_FORMAT_PDF,
            GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
        )
        .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
        .build()

/** Extracts scanned PDF or JPEG page URIs from an ML Kit Document Scanner activity result. */
fun extractScannedUris(resultCode: Int, data: Intent?): List<Uri> {
    if (resultCode != Activity.RESULT_OK || data == null) return emptyList()
    val result = runCatching { GmsDocumentScanningResult.fromActivityResultIntent(data) }.getOrNull()
        ?: return emptyList()
    result.pdf?.uri?.let { return listOf(it) }
    return result.pages?.mapNotNull { it.imageUri }.orEmpty()
}

/** Requests a Document Scanner intent sender from Google Play services and forwards it for launch. */
fun startDocumentScan(
    activity: Activity,
    onIntentSender: (IntentSenderRequest) -> Unit,
    onError: (String) -> Unit,
) {
    runCatching {
        val scanner = GmsDocumentScanning.getClient(defaultDocumentScannerOptions())
        scanner.getStartScanIntent(activity)
            .addOnSuccessListener { intentSender ->
                onIntentSender(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e ->
                onError(e.message?.takeIf { it.isNotBlank() } ?: "Document scanner isn't available on this device.")
            }
    }.onFailure { e ->
        onError(e.message?.takeIf { it.isNotBlank() } ?: "Document scanner isn't available on this device.")
    }
}

/** Remembers a click launcher that starts ML Kit Document Scanner and emits scanned URIs. */
@Composable
fun rememberDocumentScanLauncher(
    onSuppressBiometricLock: () -> Unit,
    onScanned: (List<Uri>) -> Unit,
    onError: (String) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val latestSuppress by rememberUpdatedState(onSuppressBiometricLock)
    val latestOnScanned by rememberUpdatedState(onScanned)
    val latestOnError by rememberUpdatedState(onError)
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val uris = extractScannedUris(result.resultCode, result.data)
        if (uris.isNotEmpty()) {
            latestOnScanned(uris)
        }
    }
    return remember(context, launcher) {
        {
            val activity = context.findHostActivity()
            if (activity == null) {
                latestOnError("Couldn't open document scanner.")
            } else {
                startDocumentScan(
                    activity = activity,
                    onIntentSender = { request ->
                        latestSuppress()
                        launcher.launch(request)
                    },
                    onError = latestOnError,
                )
            }
        }
    }
}

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}
