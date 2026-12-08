package dev.nanochat.ui.common

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import dev.nanochat.ai.ModelInfo
import dev.nanochat.ai.NanoEngine
import dev.nanochat.ai.NanoMode
import dev.nanochat.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface ModelUi {
    data object Checking : ModelUi
    data class Ready(val info: ModelInfo) : ModelUi
    data class NeedsDownload(val info: ModelInfo) : ModelUi
    data class Downloading(val mode: NanoMode, val bytes: Long, val total: Long) : ModelUi
    data class Unavailable(val info: ModelInfo) : ModelUi
    data class Failed(val mode: NanoMode, val message: String) : ModelUi
}

/** Tracks the status of the currently selected mode and drives downloads. */
class ModelStatusController(
    private val engine: NanoEngine,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<ModelUi>(ModelUi.Checking)
    val state: StateFlow<ModelUi> = _state.asStateFlow()
    private var job: Job? = null

    fun check(mode: NanoMode, refresh: Boolean = false) {
        job?.cancel()
        job = scope.launch {
            _state.value = ModelUi.Checking
            val preview = settings.current().preferPreview
            val info = engine.info(mode, preview, refresh)
            _state.value = when (info.status) {
                FeatureStatus.AVAILABLE -> ModelUi.Ready(info)
                FeatureStatus.DOWNLOADABLE -> ModelUi.NeedsDownload(info)
                FeatureStatus.DOWNLOADING -> ModelUi.Downloading(mode, 0, 0)
                else -> ModelUi.Unavailable(info)
            }
            when (info.status) {
                FeatureStatus.AVAILABLE -> engine.warmup(mode, preview)
                // Already downloading in the background: attach to it to show progress.
                FeatureStatus.DOWNLOADING -> runDownload(mode, preview)
            }
        }
    }

    fun download(mode: NanoMode) {
        job?.cancel()
        job = scope.launch { runDownload(mode, settings.current().preferPreview) }
    }

    private suspend fun runDownload(mode: NanoMode, preview: Boolean) {
        var total = 0L
        try {
            engine.download(mode, preview).collect { s ->
                when (s) {
                    is DownloadStatus.DownloadStarted -> {
                        total = s.bytesToDownload
                        _state.value = ModelUi.Downloading(mode, 0, total)
                    }
                    is DownloadStatus.DownloadProgress ->
                        _state.value = ModelUi.Downloading(mode, s.totalBytesDownloaded, total)
                    is DownloadStatus.DownloadCompleted -> Unit
                    is DownloadStatus.DownloadFailed ->
                        _state.value = ModelUi.Failed(mode, s.e.message ?: "Download failed")
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            _state.value = ModelUi.Failed(mode, e.message ?: "Download failed")
            return
        }
        if (_state.value !is ModelUi.Failed) {
            val info = engine.info(mode, preview, refresh = true)
            _state.value = if (info.isReady) ModelUi.Ready(info) else ModelUi.Unavailable(info)
        }
    }
}
