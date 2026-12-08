package dev.nanochat.ui.common

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import dev.nanochat.ai.VoiceEvent
import dev.nanochat.ai.VoiceInput
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun join(base: String, add: String) =
    if (base.isBlank()) add else if (add.isBlank()) base else base.trimEnd() + " " + add

/**
 * Dictation button. While listening, partial results appear live after the text already in the
 * field ([text]); tapping again stops. [autoStart] begins listening as soon as it appears.
 */
@Composable
fun MicButton(
    voice: VoiceInput,
    text: String,
    onText: (String) -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    autoStart: Boolean = false,
    autoStartTrigger: Int = 0,
    localeTag: String = "",
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var listening by remember { mutableStateOf(false) }
    var level by remember { mutableIntStateOf(0) }
    var job by remember { mutableStateOf<Job?>(null) }
    var stopJob by remember { mutableStateOf<Job?>(null) }
    val currentText by rememberUpdatedState(text)
    val onTextNow by rememberUpdatedState(onText)
    val onErrorNow by rememberUpdatedState(onError)
    val currentLocaleTag by rememberUpdatedState(localeTag)

    fun start() {
        if (job?.isActive == true) return
        stopJob?.cancel()
        stopJob = null
        var base = currentText
        var lastEmitted: String? = null
        listening = true
        val started = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                voice.listen(currentLocaleTag).collect { ev ->
                    when (ev) {
                        is VoiceEvent.Partial -> {
                            if (lastEmitted != null && currentText != lastEmitted) {
                                base = currentText
                            }
                            val next = join(base, ev.text)
                            lastEmitted = next
                            onTextNow(next)
                        }
                        is VoiceEvent.Final -> {
                            if (lastEmitted != null && currentText != lastEmitted) {
                                base = currentText
                            }
                            val next = join(base, ev.text)
                            base = next
                            lastEmitted = next
                            onTextNow(next)
                        }
                        is VoiceEvent.Level -> level = ev.level
                        is VoiceEvent.Error -> onErrorNow(ev.message)
                        else -> Unit
                    }
                }
            } finally {
                if (job === self) {
                    listening = false
                    level = 0
                    job = null
                    stopJob?.cancel()
                    stopJob = null
                }
            }
        }
        job = started
        started.start()
    }

    fun stop() {
        val target = job ?: return
        if (stopJob?.isActive == true) return
        stopJob = scope.launch {
            voice.stop()
            // The recognizer normally ends the flow after a final result; don't hang if it doesn't.
            delay(4000)
            target.cancel()
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start() else onErrorNow("Allow microphone access to dictate.")
    }
    val click = {
        when {
            listening -> stop()
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> start()
            else -> permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    LaunchedEffect(autoStart, autoStartTrigger) {
        if (autoStart && !listening) click()
    }
    DisposableEffect(Unit) { onDispose { stopJob?.cancel(); job?.cancel() } }

    val pulse by animateFloatAsState(if (listening) 1f + (level.coerceIn(0, 100) / 100f) * 0.35f else 1f, label = "mic")
    IconButton(
        onClick = click,
        enabled = enabled || listening,
        modifier = modifier.scale(pulse),
        colors = if (listening) IconButtonDefaults.filledIconButtonColors() else IconButtonDefaults.iconButtonColors(),
    ) {
        Icon(if (listening) Icons.Outlined.Stop else Icons.Outlined.Mic, if (listening) "Stop dictation" else "Dictate")
    }
}
