package dev.nanochat.code.agent

import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import dev.nanochat.ai.GenerationOptions
import dev.nanochat.ai.NanoEngine
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.ToolCallRecord
import dev.nanochat.ai.ToolRoundExchange
import dev.nanochat.ai.Turn
import dev.nanochat.ai.tools.toPlainMap

data class CodeLlmRequest(
    val mode: NanoMode,
    val thinking: Boolean,
    val systemPrompt: String,
    val history: List<Turn>,
    val temperature: Float? = 0.2f,
    val maxOutputTokens: Int? = null,
    val declarations: List<FunctionDeclaration> = emptyList(),
    val guidanceLines: List<String> = emptyList(),
    val toolRounds: List<ToolRoundExchange> = emptyList(),
    val enablePrefixCaching: Boolean = false,
)

data class CodeLlmResponse(
    val text: String = "",
    val thoughts: String = "",
    val toolCalls: List<ToolCallRecord> = emptyList(),
)

/** Testable sequential LLM interface used by [CodeAgentRunner] and [CodeSubagentRunner]. */
interface CodeLlm {
    suspend fun isModeReady(mode: NanoMode): Boolean

    suspend fun generate(
        request: CodeLlmRequest,
        onChunk: suspend (text: String, thoughts: String) -> Unit = { _, _ -> },
    ): CodeLlmResponse
}

/** Sequential AICore-backed [CodeLlm] using [NanoEngine.generateOnce]. */
class NanoCodeLlm(
    private val engine: NanoEngine,
    private val preferPreview: Boolean,
) : CodeLlm {
    override suspend fun isModeReady(mode: NanoMode): Boolean =
        runCatching { engine.info(mode, preferPreview).isReady }.getOrDefault(false)

    override suspend fun generate(
        request: CodeLlmRequest,
        onChunk: suspend (text: String, thoughts: String) -> Unit,
    ): CodeLlmResponse {
        val result = engine.generateOnce(
            history = request.history,
            options = GenerationOptions(
                mode = request.mode,
                thinking = request.thinking,
                systemPrompt = request.systemPrompt,
                temperature = request.temperature,
                maxOutputTokens = request.maxOutputTokens,
                sessionId = null,
                enablePrefixCaching = request.enablePrefixCaching,
            ),
            preferPreview = preferPreview,
            declarations = request.declarations,
            guidanceLines = request.guidanceLines,
            toolRounds = request.toolRounds,
            onChunk = onChunk,
        )
        return CodeLlmResponse(
            text = result.text,
            thoughts = result.thoughts,
            toolCalls = result.functionCalls.mapIndexed { idx, fc ->
                ToolCallRecord(
                    id = fc.id?.takeIf { it.isNotBlank() } ?: "call_${request.toolRounds.size}_$idx",
                    name = fc.name,
                    args = fc.arguments.toPlainMap(),
                )
            },
        )
    }
}
