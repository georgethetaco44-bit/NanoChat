package dev.nanochat.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.google.mlkit.genai.common.FunctionCall
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Content
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.FunctionCallPart
import com.google.mlkit.genai.prompt.FunctionResponsePart
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.PromptPrefix
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.content
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import dev.nanochat.ai.search.SearchTool
import dev.nanochat.ai.search.WebSearch
import dev.nanochat.ai.tools.ToolOutput
import dev.nanochat.ai.tools.ToolRegistry
import dev.nanochat.ai.tools.WebSearchTool
import dev.nanochat.ai.tools.stringArg
import dev.nanochat.ai.tools.toFunctionArgValues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.util.Collections

/** Result of a single non-looping model generation turn. */
data class SingleTurnResult(
    val text: String,
    val thoughts: String,
    val functionCalls: List<FunctionCall>,
)

/**
 * Wraps ML Kit's Prompt API (Gemini Nano via AICore).
 * Keeps one client per [NanoMode]; prefers the PREVIEW channel and falls back to STABLE.
 */
class NanoEngine {
    private val activeModels = Collections.synchronizedSet(LinkedHashSet<GenerativeModel>())

    private val pool = ClientPool(
        createModel = { mode, channel ->
            create(mode, channel).also { activeModels.add(it) }
        },
        isPreviewAvailable = { model ->
            val available = model.checkStatus() != FeatureStatus.UNAVAILABLE
            if (!available) Log.i(TAG, "PREVIEW unavailable, falling back to STABLE")
            available
        },
        closeModel = { model ->
            activeModels.remove(model)
            model.close()
        },
    )

    private fun create(mode: NanoMode, channel: Channel): GenerativeModel =
        Generation.getClient(generationConfig {
            modelConfig = modelConfig {
                releaseStage = if (channel == Channel.PREVIEW) ModelReleaseStage.PREVIEW else ModelReleaseStage.STABLE
                preference = if (mode == NanoMode.FAST) ModelPreference.FAST else ModelPreference.FULL
            }
        })

    private suspend fun fetchInfo(c: ClientPool.Entry<GenerativeModel>, refresh: Boolean): ModelInfo {
        c.info?.takeIf { !refresh && it.isReady }?.let { return it }
        val status = runCatching { c.model.checkStatus() }.getOrDefault(FeatureStatus.UNAVAILABLE)
        val info = if (status == FeatureStatus.AVAILABLE) {
            val features = runCatching { c.model.getAvailableFeatures() }.getOrNull()
            ModelInfo(
                mode = c.mode,
                channel = c.channel,
                status = status,
                baseModelName = runCatching { c.model.getBaseModelName() }.getOrNull(),
                thinkingAvailable = features?.contains(Feature.THINKING_MODE),
                systemPromptAvailable = features?.contains(Feature.SYSTEM_PROMPT),
                tokenLimit = runCatching { c.model.getTokenLimit() }.getOrNull(),
                functionCallingAvailable = features?.contains(Feature.FUNCTION_CALLING),
                prefixCachingAvailable = features?.contains(Feature.PREFIX_CACHING),
            )
        } else {
            ModelInfo(c.mode, c.channel, status)
        }
        c.info = info
        return info
    }

    /** Current status and capabilities for [mode]. Pass [refresh] after a download. */
    suspend fun info(mode: NanoMode, preferPreview: Boolean, refresh: Boolean = false): ModelInfo =
        pool.withClient(mode, preferPreview, refreshPreviewProbe = refresh) { fetchInfo(it, refresh) }

    fun download(mode: NanoMode, preferPreview: Boolean): Flow<DownloadStatus> = flow {
        pool.withClient(mode, preferPreview) { c ->
            c.model.download().collect { emit(it) }
        }
    }

    suspend fun warmup(mode: NanoMode, preferPreview: Boolean) {
        pool.withClient(mode, preferPreview) { c ->
            runCatching { c.model.warmup() }
                .onFailure { Log.w(TAG, "warmup($mode) failed", it) }
        }
    }

    /**
     * Streams the reply so far to [history] (which must end with the user's latest turn).
     * With [tools] (or [search]), the model may invoke native functions across multiple rounds;
     * results are fed back and the answer streams after.
     */
    fun stream(
        history: List<Turn>,
        options: GenerationOptions,
        preferPreview: Boolean,
        search: WebSearch? = null,
        tools: ToolRegistry? = null,
    ): Flow<ChatSnapshot> = flow {
        pool.withClient(options.mode, preferPreview) { c ->
            val info = fetchInfo(c, refresh = false)
            if (!info.isReady) throw NanoException(NanoException.Kind.NOT_READY, "${options.mode.label} model isn't downloaded yet.")

            val requestedTools = tools ?: search?.let { ToolRegistry(listOf(WebSearchTool(it))) }
            val activeTools = requestedTools?.takeIf { !it.isEmpty && info.functionCallingAvailable != false }
            val baseSystem = options.systemPrompt?.takeIf { it.isNotBlank() }
            val system = when {
                info.systemPromptAvailable == false -> null
                activeTools != null -> PromptFormat.systemWithTools(baseSystem, activeTools.guidanceLines).ifBlank { null }
                else -> baseSystem
            }
            val declarations = activeTools?.declarations.orEmpty()
            val thinking = options.thinking && info.thinkingAvailable != false
            val limit = info.tokenLimit ?: DEFAULT_TOKEN_LIMIT
            val budget = minOf(
                options.mode.historyCap,
                (limit - (options.maxOutputTokens ?: OUTPUT_RESERVE)).coerceAtLeast(limit / 3),
            )

            val bitmaps = HashMap<String, Bitmap?>()
            val bitmap: suspend (String) -> Bitmap? = { path ->
                bitmaps.getOrPut(path) {
                    withContext(Dispatchers.IO) { BitmapFactory.decodeFile(path) }
                }
            }

            var effectiveSessionId = options.sessionId
            val canPrefixCacheBase = options.enablePrefixCaching &&
                options.mode == NanoMode.FULL &&
                info.prefixCachingAvailable == true &&
                !thinking &&
                !system.isNullOrBlank()

            var turns = trimTurnsForClient(
                c = c,
                budget = budget,
                current = history,
                toolTurns = emptyList(),
                toolChars = 0,
                options = options,
                sessionIdNow = effectiveSessionId,
                system = system,
                thinkingNow = thinking,
                toolsNow = declarations,
                usePrefixCache = canPrefixCacheBase,
                bitmap = bitmap,
            )
            if (turns.size < history.size) Log.d(TAG, "Trimmed history ${history.size} -> ${turns.size} turns")

            var usePrefixCache = canPrefixCacheBase && turns.none { it.images.isNotEmpty() }
            val toolTurns = mutableListOf<Content>()
            var toolChars = 0
            var sources = emptyList<WebSource>()
            var actionCards = emptyList<ActionCard>()
            var query: String? = null
            var priorThoughts = ""
            var toolRounds = 0
            var attempt = 0
            var turnCountCleared = false
            while (true) {
                val toolsNow = if (activeTools != null && toolRounds < MAX_TOOL_ROUNDS) declarations else emptyList()
                // FAST + thinking fails with COMPUTE_ERROR once a function response is in the prompt.
                val thinkingNow = thinking && !(toolRounds > 0 && options.mode == NanoMode.FAST)
                val usePrefixCacheNow = usePrefixCache &&
                    toolRounds == 0 &&
                    !thinkingNow &&
                    turns.none { it.images.isNotEmpty() }
                if (toolTurns.isNotEmpty() && attempt == 0) {
                    val trimmed = trimTurnsForClient(
                        c = c,
                        budget = budget,
                        current = turns,
                        toolTurns = toolTurns,
                        toolChars = toolChars,
                        options = options,
                        sessionIdNow = effectiveSessionId,
                        system = system,
                        thinkingNow = thinkingNow,
                        toolsNow = toolsNow,
                        usePrefixCache = usePrefixCacheNow,
                        bitmap = bitmap,
                    )
                    if (trimmed.size < turns.size) {
                        Log.d(TAG, "Re-trimmed history ${turns.size} -> ${trimmed.size} turns for tool results")
                        turns = trimmed
                    }
                }
                val request = buildRequest(turns, toolTurns, options, effectiveSessionId, system, thinkingNow, toolsNow, usePrefixCacheNow, bitmap)
                val acc = StreamAccumulator()
                val calls = mutableListOf<FunctionCall>()
                var emitted = false
                try {
                    c.model.generateContentStream(request).collect { chunk ->
                        val candidate = chunk.candidates.firstOrNull()
                        val chunkCalls = candidate?.functionCalls.orEmpty()
                        if (chunkCalls.isNotEmpty()) {
                            if (calls.isNotEmpty() && chunkCalls.size >= calls.size && chunkCalls.subList(0, calls.size) == calls) {
                                calls.clear()
                            }
                            calls.addAll(chunkCalls)
                        }
                        val isFinal = candidate?.finishReason != null
                        acc.add(
                            textPiece = candidate?.text.orEmpty(),
                            thoughtPiece = chunk.thoughtProcess.joinToString("") { it.text },
                            isFinal = isFinal,
                        )
                        val text = PromptFormat.visibleText(acc.currentText, isFinal)
                        if (text.isNotEmpty() || acc.currentThoughts.isNotEmpty()) {
                            emitted = true
                            emit(ChatSnapshot(text, priorThoughts + acc.currentThoughts, null, query, sources, actionCards))
                        }
                    }
                } catch (e: GenAiException) {
                    Log.w(TAG, "generate failed: code=${e.errorCode} aicore=${e.aiCoreErrorCode}", e)
                    val sid = effectiveSessionId
                    when {
                        !emitted && e.errorCode == GenAiException.ErrorCode.BUSY && attempt < MAX_RETRIES -> {
                            delay(e.retryDelay.toMillis().takeIf { it > 0 } ?: (500L shl attempt))
                        }
                        !emitted && e.errorCode == GenAiException.ErrorCode.MAX_TURNS_EXCEEDED && !turnCountCleared &&
                            sid != null -> {
                            turnCountCleared = true
                            Generation.clearSessionTurnCount(sid)
                        }
                        !emitted && usePrefixCacheNow &&
                            e.errorCode != GenAiException.ErrorCode.BUSY &&
                            e.errorCode != GenAiException.ErrorCode.MAX_TURNS_EXCEEDED -> {
                            Log.w(TAG, "Retrying without prefix caching after errorCode=${e.errorCode}")
                            usePrefixCache = false
                        }
                        !emitted && sid != null &&
                            e.errorCode != GenAiException.ErrorCode.BUSY &&
                            e.errorCode != GenAiException.ErrorCode.MAX_TURNS_EXCEEDED -> {
                            Log.w(TAG, "Retrying without sessionId after errorCode=${e.errorCode}")
                            effectiveSessionId = null
                        }
                        else -> throw NanoException.from(e)
                    }
                    attempt++
                    continue
                }

                if (calls.isEmpty()) {
                    if (!emitted && (sources.isNotEmpty() || actionCards.isNotEmpty() || toolRounds > 0)) {
                        emit(ChatSnapshot("", priorThoughts.trim(), null, query, sources, actionCards))
                    }
                    return@withClient
                }

                if (acc.currentThoughts.isNotEmpty()) priorThoughts += acc.currentThoughts + "\n\n"
                val modelParts = mutableListOf<FunctionCallPart>()
                val responseParts = mutableListOf<FunctionResponsePart>()
                for (fc in calls) {
                    val tool = activeTools?.find(fc.name)
                    if (tool?.declaration?.name == SearchTool.NAME) {
                        fc.arguments.stringArg("query")?.trim()?.takeIf { it.isNotEmpty() }?.let { query = it }
                    }
                    val activity = tool?.activityLabel(fc.arguments) ?: "Running ${fc.name}"
                    emit(ChatSnapshot("", priorThoughts.trim(), activity, query, sources, actionCards))

                    val responseMap: Map<String, Any> = if (tool == null) {
                        mapOf("error" to "Unknown tool '${fc.name}'.")
                    } else {
                        val output = tool.execute(fc.arguments)
                        if (!output.searchQuery.isNullOrBlank()) query = output.searchQuery
                        if (output.actionCards.isNotEmpty()) {
                            actionCards = actionCards + output.actionCards
                        }
                        val (updatedSources, adjustedResult) = mergeToolSources(sources, output)
                        sources = updatedSources
                        adjustedResult
                    }
                    modelParts += FunctionCallPart(fc)
                    responseParts += FunctionResponsePart(fc.id.orEmpty(), fc.name, responseMap)
                    toolChars += fc.name.length + fc.arguments.toString().length + responseMap.toString().length
                }
                toolTurns += content(Content.Role.MODEL) { modelParts.forEach { addPart(it) } }
                toolTurns += content(Content.Role.USER) { responseParts.forEach { addPart(it) } }
                toolRounds++
                attempt = 0
            }
        }
    }.flowOn(Dispatchers.Default)

    /**
     * Runs a single non-looping inference call and returns raw text, thoughts, and any function calls
     * emitted by the model without executing tools. Used by sequential agent roles.
     */
    suspend fun generateOnce(
        history: List<Turn>,
        options: GenerationOptions,
        preferPreview: Boolean,
        declarations: List<FunctionDeclaration> = emptyList(),
        guidanceLines: List<String> = emptyList(),
        toolRounds: List<ToolRoundExchange> = emptyList(),
        onChunk: suspend (text: String, thoughts: String) -> Unit = { _, _ -> },
    ): SingleTurnResult = withContext(Dispatchers.Default) {
        pool.withClient(options.mode, preferPreview) { c ->
            val info = fetchInfo(c, refresh = false)
            if (!info.isReady) throw NanoException(NanoException.Kind.NOT_READY, "${options.mode.label} model isn't downloaded yet.")

            val activeDeclarations = if (info.functionCallingAvailable != false) declarations else emptyList()
            val baseSystem = options.systemPrompt?.takeIf { it.isNotBlank() }
            val system = when {
                info.systemPromptAvailable == false -> null
                activeDeclarations.isNotEmpty() -> PromptFormat.systemWithTools(baseSystem, guidanceLines).ifBlank { null }
                else -> baseSystem
            }
            // FAST + thinking fails with COMPUTE_ERROR once a function response is in the prompt.
            val thinking = options.thinking &&
                info.thinkingAvailable != false &&
                !(toolRounds.isNotEmpty() && options.mode == NanoMode.FAST)
            val limit = info.tokenLimit ?: DEFAULT_TOKEN_LIMIT
            val budget = minOf(
                options.mode.historyCap,
                (limit - (options.maxOutputTokens ?: OUTPUT_RESERVE)).coerceAtLeast(limit / 3),
            )

            val bitmaps = HashMap<String, Bitmap?>()
            val bitmap: suspend (String) -> Bitmap? = { path ->
                bitmaps.getOrPut(path) {
                    withContext(Dispatchers.IO) { BitmapFactory.decodeFile(path) }
                }
            }

            val initialToolTurns = buildToolTurns(toolRounds)
            val toolChars = estimateToolExchangeChars(toolRounds)

            var effectiveSessionId = options.sessionId
            val canPrefixCacheBase = options.enablePrefixCaching &&
                options.mode == NanoMode.FULL &&
                info.prefixCachingAvailable == true &&
                !thinking &&
                !system.isNullOrBlank() &&
                initialToolTurns.isEmpty()
            val turns = trimTurnsForClient(
                c = c,
                budget = budget,
                current = history,
                toolTurns = initialToolTurns,
                toolChars = toolChars,
                options = options,
                sessionIdNow = effectiveSessionId,
                system = system,
                thinkingNow = thinking,
                toolsNow = activeDeclarations,
                usePrefixCache = canPrefixCacheBase,
                bitmap = bitmap,
            )

            var usePrefixCache = canPrefixCacheBase && turns.none { it.images.isNotEmpty() }
            var attempt = 0
            var turnCountCleared = false
            lateinit var result: SingleTurnResult
            while (true) {
                val usePrefixCacheNow = usePrefixCache && initialToolTurns.isEmpty() && !thinking && turns.none { it.images.isNotEmpty() }
                val request = buildRequest(turns, initialToolTurns, options, effectiveSessionId, system, thinking, activeDeclarations, usePrefixCacheNow, bitmap)
                val acc = StreamAccumulator()
                val calls = mutableListOf<FunctionCall>()
                var latestText = ""
                var emitted = false
                try {
                    c.model.generateContentStream(request).collect { chunk ->
                        val candidate = chunk.candidates.firstOrNull()
                        val chunkCalls = candidate?.functionCalls.orEmpty()
                        if (chunkCalls.isNotEmpty()) {
                            if (calls.isNotEmpty() && chunkCalls.size >= calls.size && chunkCalls.subList(0, calls.size) == calls) {
                                calls.clear()
                            }
                            calls.addAll(chunkCalls)
                        }
                        val isFinal = candidate?.finishReason != null
                        acc.add(
                            textPiece = candidate?.text.orEmpty(),
                            thoughtPiece = chunk.thoughtProcess.joinToString("") { it.text },
                            isFinal = isFinal,
                        )
                        val visible = PromptFormat.visibleText(acc.currentText, isFinal)
                        if (visible.isNotEmpty()) latestText = visible
                        if (visible.isNotEmpty() || acc.currentThoughts.isNotEmpty()) {
                            emitted = true
                            onChunk(visible, acc.currentThoughts)
                        }
                    }
                    val finalText = PromptFormat.visibleText(acc.currentText, isFinal = true).ifEmpty { latestText }
                    result = SingleTurnResult(
                        text = finalText,
                        thoughts = acc.currentThoughts.trim(),
                        functionCalls = calls.toList(),
                    )
                    break
                } catch (e: GenAiException) {
                    Log.w(TAG, "generateOnce failed: code=${e.errorCode} aicore=${e.aiCoreErrorCode}", e)
                    val sid = effectiveSessionId
                    when {
                        !emitted && e.errorCode == GenAiException.ErrorCode.BUSY && attempt < MAX_RETRIES -> {
                            delay(e.retryDelay.toMillis().takeIf { it > 0 } ?: (500L shl attempt))
                        }
                        !emitted && e.errorCode == GenAiException.ErrorCode.MAX_TURNS_EXCEEDED && !turnCountCleared && sid != null -> {
                            turnCountCleared = true
                            Generation.clearSessionTurnCount(sid)
                        }
                        !emitted && usePrefixCacheNow &&
                            e.errorCode != GenAiException.ErrorCode.BUSY &&
                            e.errorCode != GenAiException.ErrorCode.MAX_TURNS_EXCEEDED -> {
                            Log.w(TAG, "Retrying generateOnce without prefix caching after errorCode=${e.errorCode}")
                            usePrefixCache = false
                        }
                        !emitted && sid != null &&
                            e.errorCode != GenAiException.ErrorCode.BUSY &&
                            e.errorCode != GenAiException.ErrorCode.MAX_TURNS_EXCEEDED -> {
                            effectiveSessionId = null
                        }
                        else -> throw NanoException.from(e)
                    }
                    attempt++
                }
            }
            result
        }
    }

    /** Clears implicit prefix/KV caches on active ML Kit clients without creating new clients. */
    suspend fun clearCaches() {
        val models = synchronized(activeModels) { activeModels.toList() }
        for (model in models) {
            try {
                model.clearImplicitCaches()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "clearImplicitCaches failed", t)
            }
        }
    }

    /** Frees the client(s) not currently in use. */
    suspend fun release(keep: NanoMode?) = pool.release(keep)

    private suspend fun trimTurnsForClient(
        c: ClientPool.Entry<GenerativeModel>,
        budget: Int,
        current: List<Turn>,
        toolTurns: List<Content>,
        toolChars: Int,
        options: GenerationOptions,
        sessionIdNow: String?,
        system: String?,
        thinkingNow: Boolean,
        toolsNow: List<FunctionDeclaration>,
        usePrefixCache: Boolean,
        bitmap: suspend (String) -> Bitmap?,
    ): List<Turn> = HistoryTrimmer.trim(current, budget) { t ->
        runCatching {
            c.model.countTokens(
                buildRequest(t, toolTurns, options, sessionIdNow, system, thinkingNow, toolsNow, usePrefixCache, bitmap),
            ).totalTokens
        }.getOrElse {
            val turnChars = t.sumOf { it.text.length + it.images.size * IMAGE_TOKENS * PromptFormat.CHARS_PER_TOKEN }
            val systemChars = system?.length ?: 0
            ((turnChars + toolChars + systemChars) / PromptFormat.CHARS_PER_TOKEN).toInt()
        }
    }

    private suspend fun buildRequest(
        turns: List<Turn>,
        toolTurns: List<Content>,
        options: GenerationOptions,
        effectiveSessionId: String?,
        system: String?,
        thinking: Boolean,
        tools: List<FunctionDeclaration>,
        usePrefixCache: Boolean = false,
        bitmap: suspend (String) -> Bitmap?,
    ): GenerateContentRequest {
        var hasImages = false
        val contents = turns.map { t ->
            val decoded = t.images.mapNotNull { bitmap(it) }
            if (decoded.isNotEmpty()) hasImages = true
            content(if (t.role == Role.USER) Content.Role.USER else Content.Role.MODEL) {
                decoded.forEach { image(it) }
                text(t.text)
            }
        } + toolTurns
        return GenerateContentRequest.Builder(contents).apply {
            system?.let { systemInstruction = SystemInstruction(it) }
            enableThinking = thinking
            options.temperature?.let { temperature = it }
            options.maxOutputTokens?.let { maxOutputTokens = it }
            effectiveSessionId?.let { sessionId = it }
            if (tools.isNotEmpty()) setTools(tools)
            if (usePrefixCache && !thinking && !system.isNullOrBlank() && !hasImages && turns.none { it.images.isNotEmpty() }) {
                promptPrefix = PromptPrefix(true, tools.isNotEmpty())
            }
        }.build()
    }

    companion object {
        private const val TAG = "NanoEngine"
        private const val DEFAULT_TOKEN_LIMIT = 4000
        private const val OUTPUT_RESERVE = 1024
        private const val MAX_RETRIES = 3
        private const val MAX_TOOL_ROUNDS = 4
        private val TITLE_INDEX_PREFIX = Regex("^\\[\\d+]\\s*")

        private fun buildToolTurns(toolRounds: List<ToolRoundExchange>): List<Content> {
            if (toolRounds.isEmpty()) return emptyList()
            val out = ArrayList<Content>(toolRounds.size * 2)
            for (round in toolRounds) {
                if (round.calls.isNotEmpty()) {
                    out += content(Content.Role.MODEL) {
                        for (call in round.calls) {
                            addPart(
                                FunctionCallPart(
                                    FunctionCall(
                                        call.name,
                                        toFunctionArgValues(call.args),
                                        call.id,
                                    ),
                                ),
                            )
                        }
                    }
                }
                if (round.responses.isNotEmpty()) {
                    out += content(Content.Role.USER) {
                        for (resp in round.responses) {
                            addPart(FunctionResponsePart(resp.id, resp.name, resp.response))
                        }
                    }
                }
            }
            return out
        }

        private fun estimateToolExchangeChars(toolRounds: List<ToolRoundExchange>): Int =
            toolRounds.sumOf { round ->
                round.calls.sumOf { it.name.length + it.args.toString().length } +
                    round.responses.sumOf { it.name.length + it.response.toString().length }
            }

        internal fun mergeToolSources(
            existingSources: List<WebSource>,
            output: ToolOutput,
        ): Pair<List<WebSource>, Map<String, Any>> {
            if (output.sources.isEmpty()) return existingSources to output.result
            val merged = existingSources.toMutableList()
            val urlToNumber = HashMap<String, Int>(merged.size + output.sources.size)
            merged.forEachIndexed { index, src ->
                urlToNumber.putIfAbsent(src.url, index + 1)
            }
            for (src in output.sources) {
                if (src.url !in urlToNumber) {
                    merged += src
                    urlToNumber[src.url] = merged.size
                }
            }
            val rawResults = output.result["results"] as? List<*> ?: return merged to output.result
            val renumberedResults = rawResults.map { item ->
                val map = item as? Map<*, *> ?: return@map item
                val url = map["url"] as? String ?: return@map item
                val num = urlToNumber[url] ?: return@map item
                val title = map["title"] as? String ?: return@map item
                val cleanTitle = TITLE_INDEX_PREFIX.replaceFirst(title, "")
                map.toMutableMap().apply { put("title", "[$num] $cleanTitle") }
            }
            val updatedResult = output.result.toMutableMap().apply { put("results", renumberedResults) }
            return merged to updatedResult
        }
    }
}
