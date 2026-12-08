package dev.nanochat.ui.voice

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.nanochat.ai.IncrementalSentenceBuffer
import dev.nanochat.ai.SpeechLocales
import dev.nanochat.ai.VoiceEvent
import dev.nanochat.ai.VoiceInput
import dev.nanochat.ai.VoiceOutput
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private enum class HandsFreePhase {
    NEEDS_PERMISSION,
    LISTENING,
    GENERATING,
    SPEAKING,
    PAUSED,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HandsFreeVoiceSheet(
    voiceInput: VoiceInput,
    voiceOutput: VoiceOutput,
    generating: Boolean,
    liveText: String?,
    lastReplyText: String?,
    lastReplyError: String?,
    modeLabel: String,
    localeTag: String,
    ttsRate: Float,
    ttsVoiceName: String,
    onLocaleChange: (String) -> Unit,
    onSendPrompt: (String) -> Unit,
    onStopGeneration: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var phase by remember {
        mutableStateOf(
            if (!hasPermission) {
                HandsFreePhase.NEEDS_PERMISSION
            } else if (generating) {
                HandsFreePhase.GENERATING
            } else {
                HandsFreePhase.LISTENING
            },
        )
    }
    var turnId by remember { mutableIntStateOf(0) }
    var micLevel by remember { mutableIntStateOf(0) }
    var partialTranscript by remember { mutableStateOf("") }
    var lastPrompt by remember { mutableStateOf("") }
    var preTurnReplyText by remember { mutableStateOf(lastReplyText) }
    var preparingMessage by remember { mutableStateOf<String?>(null) }
    var voiceError by remember { mutableStateOf<String?>(null) }
    var localeMenuOpen by remember { mutableStateOf(false) }

    val sentenceBuffer = remember { IncrementalSentenceBuffer() }

    val currentGenerating by rememberUpdatedState(generating)
    val currentLiveText by rememberUpdatedState(liveText)
    val currentLastReplyText by rememberUpdatedState(lastReplyText)
    val currentLastReplyError by rememberUpdatedState(lastReplyError)
    val currentTtsRate by rememberUpdatedState(ttsRate)
    val currentTtsVoiceName by rememberUpdatedState(ttsVoiceName)
    val onSendPromptNow by rememberUpdatedState(onSendPrompt)
    val onStopGenerationNow by rememberUpdatedState(onStopGeneration)

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPermission = granted
        if (granted) {
            voiceError = null
            phase = if (currentGenerating) HandsFreePhase.GENERATING else HandsFreePhase.LISTENING
        } else {
            voiceError = "Allow microphone access to use hands-free voice chat."
            phase = HandsFreePhase.NEEDS_PERMISSION
        }
    }

    LaunchedEffect(Unit) {
        if (!hasPermission) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            voiceOutput.stop()
        }
    }

    // Listening loop: collects microphone events, submits non-blank Final text, avoids overlap with TTS.
    LaunchedEffect(phase, localeTag, hasPermission) {
        if (!hasPermission || phase != HandsFreePhase.LISTENING) return@LaunchedEffect
        voiceOutput.awaitIdle()
        while (phase == HandsFreePhase.LISTENING) {
            partialTranscript = ""
            micLevel = 0
            preparingMessage = null
            var submitted = false
            var hadError = false
            var listenJob: Job? = null

            listenJob = launch {
                voiceInput.listen(localeTag).collect { ev ->
                    when (ev) {
                        is VoiceEvent.Preparing -> preparingMessage = ev.message
                        VoiceEvent.Listening -> preparingMessage = null
                        is VoiceEvent.Partial -> partialTranscript = ev.text
                        is VoiceEvent.Level -> micLevel = ev.level
                        is VoiceEvent.Error -> {
                            hadError = true
                            preparingMessage = null
                            voiceError = ev.message
                            phase = HandsFreePhase.PAUSED
                            listenJob?.cancel()
                        }
                        is VoiceEvent.Final -> {
                            if (!submitted && ev.text.isNotBlank()) {
                                submitted = true
                                val prompt = ev.text.trim()
                                lastPrompt = prompt
                                partialTranscript = prompt
                                preTurnReplyText = currentLastReplyText
                                voiceError = null
                                turnId += 1
                                onSendPromptNow(prompt)
                                phase = HandsFreePhase.GENERATING
                                listenJob?.cancel()
                            }
                        }
                    }
                }
            }
            listenJob.join()

            micLevel = 0
            preparingMessage = null
            if (submitted || hadError || phase != HandsFreePhase.LISTENING) break
            delay(300)
        }
    }

    // Generation loop: streams completed sentences to TTS as Nano replies, then flushes the tail.
    LaunchedEffect(phase, turnId) {
        if (phase != HandsFreePhase.GENERATING) return@LaunchedEffect
        val activeTurnId = turnId
        sentenceBuffer.reset()
        var streamedText = ""

        if (!currentGenerating) {
            withTimeoutOrNull(1_500) {
                snapshotFlow {
                    currentGenerating ||
                        !currentLastReplyError.isNullOrBlank() ||
                        (!currentLastReplyText.isNullOrBlank() && currentLastReplyText != preTurnReplyText)
                }.first { it }
            }
        }

        if (!currentGenerating &&
            currentLastReplyError.isNullOrBlank() &&
            (currentLastReplyText.isNullOrBlank() || currentLastReplyText == preTurnReplyText)
        ) {
            voiceError = "Model isn't ready to respond right now."
            phase = HandsFreePhase.PAUSED
            return@LaunchedEffect
        }

        val streamJob = launch {
            snapshotFlow { currentLiveText }
                .collect { live ->
                    if (!live.isNullOrBlank()) {
                        streamedText = live
                        val readySentences = sentenceBuffer.pushFullText(live)
                        for (sentence in readySentences) {
                            voiceOutput.enqueueSentence(
                                sentence = sentence,
                                messageId = activeTurnId.toLong(),
                                rate = currentTtsRate,
                                voiceName = currentTtsVoiceName,
                            )
                        }
                    }
                }
        }

        snapshotFlow { currentGenerating }.first { !it }
        streamJob.cancel()

        val settled = withTimeoutOrNull(450) {
            snapshotFlow { currentLastReplyText to currentLastReplyError }
                .first { (txt, err) ->
                    !err.isNullOrBlank() || (!txt.isNullOrBlank() && txt != preTurnReplyText)
                }
        }

        val replyError = settled?.second ?: currentLastReplyError
        if (!replyError.isNullOrBlank()) {
            voiceOutput.stop()
            voiceError = replyError
            phase = HandsFreePhase.PAUSED
            return@LaunchedEffect
        }

        val finalReply = (settled?.first ?: currentLastReplyText)
            ?.takeIf { it.isNotBlank() && (it != preTurnReplyText || streamedText.isBlank()) }
            ?: streamedText

        val remaining = sentenceBuffer.flushRemaining(finalReply)
        if (!remaining.isNullOrBlank()) {
            voiceOutput.enqueueSentence(
                sentence = remaining,
                messageId = activeTurnId.toLong(),
                rate = currentTtsRate,
                voiceName = currentTtsVoiceName,
            )
        }
        phase = HandsFreePhase.SPEAKING
    }

    // Speaking completion loop: waits until TTS finishes, pauses 350ms, then resumes listening.
    LaunchedEffect(phase, turnId) {
        if (phase != HandsFreePhase.SPEAKING) return@LaunchedEffect
        voiceOutput.awaitIdle()
        delay(350)
        if (phase == HandsFreePhase.SPEAKING && currentLastReplyError == null) {
            phase = HandsFreePhase.LISTENING
        } else if (currentLastReplyError != null) {
            voiceError = currentLastReplyError
            phase = HandsFreePhase.PAUSED
        }
    }

    fun closeSheet() {
        voiceOutput.stop()
        scope.launch { voiceInput.stop() }
        onDismiss()
    }

    fun handleOrbClick() {
        when (phase) {
            HandsFreePhase.NEEDS_PERMISSION -> {
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            HandsFreePhase.LISTENING -> {
                scope.launch { voiceInput.stop() }
            }
            HandsFreePhase.GENERATING -> {
                voiceOutput.stop()
                onStopGenerationNow()
                phase = HandsFreePhase.PAUSED
            }
            HandsFreePhase.SPEAKING -> {
                voiceOutput.stop()
                voiceError = null
                phase = HandsFreePhase.LISTENING
            }
            HandsFreePhase.PAUSED -> {
                voiceError = null
                if (!hasPermission) {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    phase = HandsFreePhase.LISTENING
                }
            }
        }
    }

    fun togglePause() {
        when (phase) {
            HandsFreePhase.PAUSED -> {
                voiceError = null
                if (!hasPermission) {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    phase = HandsFreePhase.LISTENING
                }
            }
            HandsFreePhase.GENERATING -> {
                voiceOutput.stop()
                onStopGenerationNow()
                phase = HandsFreePhase.PAUSED
            }
            HandsFreePhase.LISTENING, HandsFreePhase.SPEAKING -> {
                voiceOutput.stop()
                scope.launch { voiceInput.stop() }
                phase = HandsFreePhase.PAUSED
            }
            HandsFreePhase.NEEDS_PERMISSION -> {
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    val activeError = voiceError ?: lastReplyError?.takeIf { phase == HandsFreePhase.PAUSED }
    val pulseTransition = rememberInfiniteTransition(label = "handsfree_pulse")
    val idleBreath by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.09f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breath",
    )
    val micScale by animateFloatAsState(
        targetValue = if (phase == HandsFreePhase.LISTENING) {
            1f + (micLevel.coerceIn(0, 100) / 100f) * 0.28f
        } else {
            1f
        },
        label = "mic_scale",
    )
    val orbScale = when (phase) {
        HandsFreePhase.LISTENING -> micScale
        HandsFreePhase.GENERATING, HandsFreePhase.SPEAKING -> idleBreath
        HandsFreePhase.NEEDS_PERMISSION, HandsFreePhase.PAUSED -> 1f
    }

    val orbContainerColor by animateColorAsState(
        targetValue = when {
            activeError != null -> MaterialTheme.colorScheme.errorContainer
            phase == HandsFreePhase.LISTENING -> MaterialTheme.colorScheme.primaryContainer
            phase == HandsFreePhase.GENERATING -> MaterialTheme.colorScheme.secondaryContainer
            phase == HandsFreePhase.SPEAKING -> MaterialTheme.colorScheme.tertiaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHighest
        },
        label = "orb_bg",
    )
    val orbContentColor by animateColorAsState(
        targetValue = when {
            activeError != null -> MaterialTheme.colorScheme.onErrorContainer
            phase == HandsFreePhase.LISTENING -> MaterialTheme.colorScheme.onPrimaryContainer
            phase == HandsFreePhase.GENERATING -> MaterialTheme.colorScheme.onSecondaryContainer
            phase == HandsFreePhase.SPEAKING -> MaterialTheme.colorScheme.onTertiaryContainer
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        label = "orb_fg",
    )

    ModalBottomSheet(
        onDismissRequest = { closeSheet() },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Hands-free voice",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Text(
                            text = modeLabel,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
                IconButton(onClick = { closeSheet() }) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close hands-free mode")
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.Start,
            ) {
                Box {
                    FilterChip(
                        selected = localeTag.isNotBlank(),
                        onClick = { localeMenuOpen = true },
                        label = {
                            Text(
                                text = SpeechLocales.displayLabel(localeTag),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.Language,
                                contentDescription = null,
                                modifier = Modifier.size(FilterChipDefaults.IconSize),
                            )
                        },
                    )
                    DropdownMenu(
                        expanded = localeMenuOpen,
                        onDismissRequest = { localeMenuOpen = false },
                    ) {
                        SpeechLocales.options.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label) },
                                leadingIcon = if (option.tag.equals(localeTag, ignoreCase = true)) {
                                    { Icon(Icons.Outlined.Check, contentDescription = null) }
                                } else {
                                    null
                                },
                                onClick = {
                                    localeMenuOpen = false
                                    onLocaleChange(option.tag)
                                },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(144.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = orbContainerColor.copy(alpha = 0.35f),
                    modifier = Modifier
                        .size(128.dp)
                        .scale(orbScale),
                ) {}
                Surface(
                    onClick = { handleOrbClick() },
                    shape = CircleShape,
                    color = orbContainerColor,
                    contentColor = orbContentColor,
                    tonalElevation = 4.dp,
                    modifier = Modifier
                        .size(104.dp)
                        .scale(if (phase == HandsFreePhase.LISTENING) 1f + (orbScale - 1f) * 0.45f else 1f),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = when (phase) {
                                HandsFreePhase.NEEDS_PERMISSION -> Icons.Outlined.MicOff
                                HandsFreePhase.LISTENING -> Icons.Outlined.Mic
                                HandsFreePhase.GENERATING -> Icons.Outlined.Psychology
                                HandsFreePhase.SPEAKING -> Icons.Outlined.VolumeUp
                                HandsFreePhase.PAUSED -> Icons.Outlined.GraphicEq
                            },
                            contentDescription = when (phase) {
                                HandsFreePhase.NEEDS_PERMISSION -> "Grant microphone permission"
                                HandsFreePhase.LISTENING -> "Finish listening"
                                HandsFreePhase.GENERATING -> "Stop generating"
                                HandsFreePhase.SPEAKING -> "Interrupt speech and listen"
                                HandsFreePhase.PAUSED -> "Resume listening"
                            },
                            modifier = Modifier.size(40.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            Text(
                text = preparingMessage ?: when (phase) {
                    HandsFreePhase.NEEDS_PERMISSION -> "Microphone permission required"
                    HandsFreePhase.LISTENING -> "Listening…"
                    HandsFreePhase.GENERATING -> "Thinking…"
                    HandsFreePhase.SPEAKING -> "Speaking…"
                    HandsFreePhase.PAUSED -> if (activeError != null) "Attention needed" else "Paused"
                },
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )

            Text(
                text = when (phase) {
                    HandsFreePhase.NEEDS_PERMISSION -> "Tap the mic orb to allow audio recording"
                    HandsFreePhase.LISTENING -> "Speak naturally · tap orb to send early"
                    HandsFreePhase.GENERATING -> "Tap orb to stop generating"
                    HandsFreePhase.SPEAKING -> "Tap orb to interrupt and reply"
                    HandsFreePhase.PAUSED -> "Tap orb or Resume to continue"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )

            Spacer(Modifier.height(16.dp))

            val transcriptDisplay = when {
                activeError != null -> activeError
                phase == HandsFreePhase.LISTENING && partialTranscript.isNotBlank() -> partialTranscript
                phase == HandsFreePhase.GENERATING -> liveText?.takeIf { it.isNotBlank() } ?: lastPrompt
                phase == HandsFreePhase.SPEAKING -> liveText?.takeIf { it.isNotBlank() }
                    ?: lastReplyText?.takeIf { it.isNotBlank() }
                    ?: lastPrompt
                lastPrompt.isNotBlank() -> lastPrompt
                else -> "Start speaking whenever you're ready."
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (activeError != null) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
                contentColor = if (activeError != null) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = transcriptDisplay,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                )
            }

            Spacer(Modifier.height(20.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FilledTonalButton(
                    onClick = { togglePause() },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = when (phase) {
                            HandsFreePhase.NEEDS_PERMISSION -> Icons.Outlined.Mic
                            HandsFreePhase.PAUSED -> Icons.Outlined.PlayArrow
                            HandsFreePhase.GENERATING -> Icons.Outlined.Stop
                            HandsFreePhase.LISTENING, HandsFreePhase.SPEAKING -> Icons.Outlined.Pause
                        },
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = when (phase) {
                            HandsFreePhase.NEEDS_PERMISSION -> "Allow mic"
                            HandsFreePhase.PAUSED -> "Resume"
                            HandsFreePhase.GENERATING -> "Stop"
                            HandsFreePhase.LISTENING, HandsFreePhase.SPEAKING -> "Pause"
                        },
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }

                OutlinedButton(
                    onClick = { closeSheet() },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Close")
                }
            }
        }
    }
}
