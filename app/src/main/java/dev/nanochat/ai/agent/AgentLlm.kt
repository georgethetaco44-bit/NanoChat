package dev.nanochat.ai.agent

import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import dev.nanochat.ai.GenerationOptions
import dev.nanochat.ai.NanoEngine
import dev.nanochat.ai.NanoMode
import dev.nanochat.ai.Turn
import dev.nanochat.ai.tools.toPlainMap

data class AgentToolCall(
    val name: String,
    val args: Map<String, Any?>,
)

data class AgentLlmRequest(
    val role: AgentRole,
    val mode: NanoMode,
    val thinking: Boolean,
    val systemPrompt: String,
    val history: List<Turn>,
    val temperature: Float,
    val maxOutputTokens: Int? = null,
    val declarations: List<FunctionDeclaration> = emptyList(),
    val guidanceLines: List<String> = emptyList(),
)

data class AgentLlmResponse(
    val text: String = "",
    val thoughts: String = "",
    val toolCalls: List<AgentToolCall> = emptyList(),
)

/** Abstraction over single-shot sequential model inference for testability. */
interface AgentLlm {
    suspend fun generate(
        request: AgentLlmRequest,
        onChunk: suspend (text: String, thoughts: String) -> Unit = { _, _ -> },
    ): AgentLlmResponse
}

/** Adapter executing sequential single-shot calls through [NanoEngine.generateOnce]. */
class NanoAgentLlm(
    private val engine: NanoEngine,
    private val preferPreview: Boolean,
) : AgentLlm {
    override suspend fun generate(
        request: AgentLlmRequest,
        onChunk: suspend (text: String, thoughts: String) -> Unit,
    ): AgentLlmResponse {
        val result = engine.generateOnce(
            history = request.history,
            options = GenerationOptions(
                mode = request.mode,
                thinking = request.thinking,
                systemPrompt = request.systemPrompt,
                temperature = request.temperature,
                maxOutputTokens = request.maxOutputTokens,
                sessionId = null,
            ),
            preferPreview = preferPreview,
            declarations = request.declarations,
            guidanceLines = request.guidanceLines,
            onChunk = onChunk,
        )
        return AgentLlmResponse(
            text = result.text,
            thoughts = result.thoughts,
            toolCalls = result.functionCalls.map { fc ->
                AgentToolCall(name = fc.name, args = fc.arguments.toPlainMap())
            },
        )
    }
}
